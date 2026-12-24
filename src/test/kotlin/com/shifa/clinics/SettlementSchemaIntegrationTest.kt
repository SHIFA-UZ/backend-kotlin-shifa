package com.shifa.clinics

import com.shifa.ApplicationContextTest
import com.shifa.appointments.application.Appointments
import com.shifa.appointments.domain.Appointment
import com.shifa.clinics.application.ClinicFinanceAuditService
import com.shifa.clinics.application.ClinicWorkspaceService
import com.shifa.clinics.application.PaymentReceipts
import com.shifa.clinics.application.TreatmentPlanFinanceService
import com.shifa.clinics.domain.TreatmentPlan
import com.shifa.clinics.domain.TreatmentPlanLine
import com.shifa.clinics.domain.TreatmentPlanPayment
import com.shifa.payments.domain.Payment
import com.shifa.payments.domain.PaymentGatewayCode
import com.shifa.payments.domain.PaymentKind
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BE-W4 against PostgreSQL with the dev seed: V139 (payment numbers), V140 (settlement, instalment and receipt tables),
 * V141 (PAID and REFUNDED kept), the entity mappings, the receipts door and the plan lock. Same context as
 * [ApplicationContextTest]. Writes run in a rolled-back transaction; the two tests that need committed rows delete them
 * in `finally`. A statement the database refuses is the last of its transaction.
 */
@SpringBootTest(
    properties = [
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "logging.file.name=build/shifa-backend-test.log",
        "app.dev-seed=true",
        "app.dev-seed-admin-emails=seed.admin@shifa.dev, Seed.Admin2@shifa.dev",
    ],
)
@AutoConfigureMockMvc
class SettlementSchemaIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var tx: PlatformTransactionManager
    @Autowired lateinit var em: EntityManager
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var jwt: com.shifa.shared.security.JwtService
    @Autowired lateinit var principals: com.shifa.shared.security.PrincipalResolverService
    @Autowired lateinit var financeService: TreatmentPlanFinanceService
    @Autowired lateinit var workspace: ClinicWorkspaceService
    @Autowired lateinit var receipts: PaymentReceipts
    @Autowired lateinit var appointments: Appointments
    @Autowired lateinit var auditService: ClinicFinanceAuditService

    companion object {
        @JvmStatic
        @BeforeAll
        fun requirePostgres() = ApplicationContextTest.requirePostgres()
    }

    private fun userId(email: String) = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long::class.java, email)!!
    private fun clinicId(): Long = jdbc.queryForObject("SELECT id FROM clinics WHERE name = 'Shifa Dev Clinic' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun patientId(): Long =
        jdbc.queryForObject("SELECT id FROM patient_profiles WHERE full_name = 'Jasur Aliyev' ORDER BY id LIMIT 1", Long::class.java)!!
    private fun doctorId(): Long =
        jdbc.queryForObject("SELECT id FROM doctor_profiles WHERE user_id = ?", Long::class.java, userId("seed.doctor1@shifa.dev"))!!

    private fun <T> rolledBack(block: () -> T): T =
        TransactionTemplate(tx).execute { status -> block().also { status.setRollbackOnly() } }!!

    private fun newPlan(): Long = jdbc.queryForObject(
        "INSERT INTO treatment_plans (clinic_id, patient_id, status, title) VALUES (?, ?, 'ACTIVE', 'Settlement schema test') RETURNING id",
        Long::class.java, clinicId(), patientId(),
    )!!

    private fun cleanUp(planId: Long) {
        jdbc.update("DELETE FROM financial_records WHERE treatment_plan_id = ?", planId)
        jdbc.update("DELETE FROM treatment_plans WHERE id = ?", planId) // lines, payments and receipt rows cascade
    }

    /** A visit of seed doctor 1 at a free time far ahead, with this payment status. */
    private fun newVisit(paymentStatus: String): Long {
        val start = Instant.parse("2031-01-01T00:00:00Z").plusSeconds(60L * (1..500_000).random())
        return jdbc.queryForObject(
            """INSERT INTO appointments (doctor_id, patient_id, start_at, end_at, location, status, payment_status,
                   payment_amount_minor, payment_currency)
               VALUES (?, ?, ?, ?, 'Clinic', 'CONFIRMED', ?, 50000, 'UZS') RETURNING id""",
            Long::class.java, doctorId(), patientId(), java.sql.Timestamp.from(start), java.sql.Timestamp.from(start.plusSeconds(1800)), paymentStatus,
        )!!
    }

    private fun onlinePayment(withNumberNull: Boolean = false): Long = jdbc.queryForObject(
        if (withNumberNull) {
            """INSERT INTO payments (external_ref, gateway, kind, status, amount_minor, currency, created_at, updated_at, payment_number)
               VALUES (?, 'CLICK', 'CONSULTATION', 'PENDING', 1000, 'UZS', now(), now(), NULL) RETURNING id"""
        } else {
            """INSERT INTO payments (external_ref, gateway, kind, status, amount_minor, currency, created_at, updated_at)
               VALUES (?, 'CLICK', 'CONSULTATION', 'PENDING', 1000, 'UZS', now(), now()) RETURNING id"""
        },
        Long::class.java, "w4-${UUID.randomUUID()}",
    )!!

    private fun deskRow(planId: Long, extraColumns: String = "", extraValues: String = "", vararg args: Any?): Long = jdbc.queryForObject(
        "INSERT INTO treatment_plan_payments (plan_id, amount_minor, currency, method$extraColumns) VALUES (?, 1000, 'UZS', 'CASH'$extraValues) RETURNING id",
        Long::class.java, planId, *args,
    )!!

    private val issuedJtis = mutableListOf<String>()

    /** A signed token with a live session, as sign-in makes it (the filter checks the session by `jti`). */
    private fun token(email: String, role: String): String {
        val issued = jwt.generate(userId(email), email, role)
        issuedJtis += issued.jti
        jdbc.update(
            "INSERT INTO user_sessions (user_id, token_jti, expires_at) VALUES (?, ?, now() + interval '1 hour')",
            userId(email), issued.jti,
        )
        return issued.token
    }

    private fun number(table: String, id: Long): Long? =
        jdbc.queryForObject("SELECT payment_number FROM $table WHERE id = ?", Long::class.java, id)

    private fun paymentStatus(appointmentId: Long): String =
        jdbc.queryForObject("SELECT payment_status FROM appointments WHERE id = ?", String::class.java, appointmentId)!!

    @Test
    fun `payments get a number from the database`() {
        rolledBack {
            assertNotNull(number("payments", onlinePayment()))
            // Hibernate leaves the column out, so the column default numbers the row.
            val entity = Payment(
                externalRef = "w4-${UUID.randomUUID()}", gateway = PaymentGatewayCode.CLICK, kind = PaymentKind.CONSULTATION,
                amountMinor = 1000, currency = "UZS",
            )
            em.persist(entity)
            em.flush()
            assertNull(entity.paymentNumber) // not read back: no code needs it in the creating transaction
            assertNotNull(number("payments", entity.id))
        }
    }

    @Test
    fun `desk payments get a number from the database`() {
        rolledBack {
            val planId = newPlan()
            val saved = financeService.recordPaymentAndSync(planId, 1000, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, null, null)
            assertNotNull(saved.paymentNumber) // read back with the insert, no re-read
            em.flush()
            assertEquals(saved.paymentNumber, number("treatment_plan_payments", saved.id))

            assertNotNull(number("treatment_plan_payments", deskRow(planId))) // an old instance's insert
            assertNotNull(number("treatment_plan_payments", deskRow(planId, ", payment_number", ", NULL")))
            assertNull(number("treatment_plan_payments", deskRow(planId, ", online_payment_id", ", ?", onlinePayment())))
        }
    }

    @Test
    fun `a settlement line needs no catalogue item`() {
        rolledBack {
            val plan = em.find(TreatmentPlan::class.java, newPlan())
            val line = TreatmentPlanLine(
                plan = plan, catalogItem = null, title = "Consultation", unitPriceMinor = 50_000,
                status = TreatmentPlanLine.LineStatus.COMPLETED, origin = TreatmentPlanLine.ORIGIN_APPOINTMENT_SETTLEMENT,
            )
            em.persist(line)
            em.flush()
            val row = jdbc.queryForMap("SELECT catalog_item_id, origin FROM treatment_plan_lines WHERE id = ?", line.id)
            assertNull(row["catalog_item_id"])
            assertEquals("APPOINTMENT_SETTLEMENT", row["origin"])
        }
    }

    @Test
    fun `numbers are never given twice and never renumbered`() {
        rolledBack {
            val bare = onlinePayment(withNumberNull = true) // an explicit NULL is not replaced by the default
            assertNull(number("payments", bare))
            val numbered = """SELECT 'O' || id AS k, payment_number FROM payments WHERE payment_number IS NOT NULL
                              UNION ALL SELECT 'D' || id, payment_number FROM treatment_plan_payments WHERE payment_number IS NOT NULL"""
            val before = jdbc.queryForList(numbered).associate { it["k"] to it["payment_number"] }

            // V139's backfill, run a second time by hand.
            val v139 = javaClass.classLoader.getResource("db/migration/V139__payment_numbers.sql")!!.readText()
            jdbc.execute(v139.substring(v139.indexOf("CREATE TEMP TABLE"), v139.indexOf("-- Online payments:")))

            val after = jdbc.queryForList(numbered).associate { it["k"] to it["payment_number"] }
            assertEquals(before, after.filterKeys { it in before.keys })
            assertNotNull(number("payments", bare))
            val max = jdbc.queryForObject(
                "SELECT GREATEST((SELECT MAX(payment_number) FROM payments), (SELECT COALESCE(MAX(payment_number), 0) FROM treatment_plan_payments))",
                Long::class.java,
            )!!
            assertTrue(number("treatment_plan_payments", deskRow(newPlan()))!! > max)
            assertEquals(
                0L,
                jdbc.queryForObject(
                    "SELECT count(*) FROM payments p JOIN treatment_plan_payments d ON d.payment_number = p.payment_number",
                    Long::class.java,
                ),
            )
        }
    }

    @Test
    fun `one desk payment per instalment item`() {
        rolledBack {
            val planId = newPlan()
            val installmentPlanId = jdbc.queryForObject(
                """INSERT INTO installment_plans (treatment_plan_id, total_amount_minor, num_installments, start_date)
                   VALUES (?, 2000, 2, current_date) RETURNING id""",
                Long::class.java, planId,
            )
            val itemId = jdbc.queryForObject(
                "INSERT INTO installment_items (installment_plan_id, sequence_number, due_date, amount_minor) VALUES (?, 1, current_date, 1000) RETURNING id",
                Long::class.java, installmentPlanId,
            )
            deskRow(planId, ", installment_item_id", ", ?", itemId)
            deskRow(planId) // rows without an item are not limited
            deskRow(planId)
            assertThrows<DuplicateKeyException> { deskRow(planId, ", installment_item_id", ", ?", itemId) }
        }
    }

    @Test
    fun `one settlement per appointment`() {
        rolledBack {
            val planId = newPlan()
            val visit = newVisit("PAY_IN_CLINIC")
            deskRow(planId, ", linked_appointment_id, kind", ", ?, 'APPOINTMENT_SETTLEMENT'", visit)
            deskRow(planId, ", linked_appointment_id", ", ?", visit) // an ordinary linked payment is still allowed
            assertThrows<DuplicateKeyException> {
                deskRow(newPlan(), ", linked_appointment_id, kind", ", ?, 'APPOINTMENT_SETTLEMENT'", visit)
            }
        }
    }

    @Test
    fun `a paid visit cannot fall back to pay in clinic`() {
        rolledBack {
            val paid = newVisit("PAID")
            jdbc.update("UPDATE appointments SET payment_status = 'PAY_IN_CLINIC' WHERE id = ?", paid)
            assertEquals("PAID", paymentStatus(paid))
            jdbc.update("UPDATE appointments SET payment_status = 'REFUNDED' WHERE id = ?", paid)
            assertEquals("REFUNDED", paymentStatus(paid))

            val atDesk = newVisit("PAY_IN_CLINIC")
            jdbc.update("UPDATE appointments SET payment_status = 'PAID' WHERE id = ?", atDesk)
            assertEquals("PAID", paymentStatus(atDesk))

            val free = newVisit("NOT_REQUIRED")
            jdbc.update("UPDATE appointments SET payment_status = 'PAY_IN_CLINIC' WHERE id = ?", free)
            assertEquals("PAY_IN_CLINIC", paymentStatus(free))
        }
    }

    @Test
    fun `a refunded visit keeps refunded whatever an update says`() {
        rolledBack {
            val visit = newVisit("REFUNDED")
            for (value in listOf("PAID", "PAY_IN_CLINIC", "FAILED", "PENDING", "NOT_REQUIRED")) {
                jdbc.update("UPDATE appointments SET payment_status = ?, reason = ? WHERE id = ?", value, "to $value", visit)
                assertEquals("REFUNDED", paymentStatus(visit), value)
                assertEquals("to $value", jdbc.queryForObject("SELECT reason FROM appointments WHERE id = ?", String::class.java, visit))
            }
        }
    }

    @Test
    fun `a stale entity save cannot undo a refund`() {
        rolledBack {
            val id = newVisit("PAID")
            val stale = em.find(Appointment::class.java, id)
            assertNotNull(stale.createdAt) // the read-only mapping of appointments.created_at
            em.detach(stale)
            jdbc.update("UPDATE appointments SET payment_status = 'REFUNDED' WHERE id = ?", id)
            stale.reason = "stale save"
            appointments.save(stale)
            em.flush()
            assertEquals("REFUNDED", paymentStatus(id))
            assertEquals("stale save", jdbc.queryForObject("SELECT reason FROM appointments WHERE id = ?", String::class.java, id))
        }
    }

    @Test
    fun `my clinics carry the two finance flags`() {
        val owner = principals.getPrincipalForToken(userId("seed.doctor1@shifa.dev"), "DOCTOR")
        val ownerRow = workspace.listMyClinics(owner).single { it.clinicId == clinicId() }
        assertEquals("OWNER", ownerRow.membershipRole)
        assertTrue(ownerRow.canAccessFinances)
        assertTrue(ownerRow.canConfirmPayments)

        val staff = principals.getPrincipalForToken(userId("seed.staff@shifa.dev"), "CLINIC_STAFF")
        val staffRow = workspace.listMyClinics(staff).single { it.clinicId == clinicId() }
        assertEquals("STAFF", staffRow.membershipRole)
        assertFalse(staffRow.canAccessFinances)
        assertFalse(staffRow.canConfirmPayments)
    }

    @Test
    fun `the newest receipt row wins`() {
        rolledBack {
            val paymentId = deskRow(newPlan())
            val insert = "INSERT INTO clinic_payment_receipts (payment_id, file_path, content_type, size_bytes) VALUES (?, ?, ?, ?) RETURNING id"
            jdbc.queryForObject(insert, Long::class.java, paymentId, "clinic-receipts/1/receipt-a.pdf", "application/pdf", 10L)
            val newest = jdbc.queryForObject(insert, Long::class.java, paymentId, "clinic-receipts/1/receipt-b.png", "image/png", 20L)
            val info = receipts.latestFor(paymentId)!!
            assertEquals(newest, info.receiptId)
            assertEquals("receipt-PAY-${number("treatment_plan_payments", paymentId)}.png", info.fileName)
            assertEquals("image/png", info.contentType)
            assertEquals(20L, info.sizeBytes)
            assertEquals(setOf(paymentId), receipts.withReceipt(listOf(paymentId, deskRow(newPlan()))))
            assertEquals(emptySet<Long>(), receipts.withReceipt(emptyList()))
        }
    }

    @Test
    fun `a stored receipt is opened by the door and by no URL`() {
        val planId = newPlan()
        val bytes = "%PDF-1.4 receipt".toByteArray()
        val key = receipts.storeFile(clinicId(), bytes, "pdf", "application/pdf")
        try {
            assertTrue(key.startsWith("clinic-receipts/${clinicId()}/receipt-"))
            val paymentId = deskRow(planId)
            jdbc.update(
                "INSERT INTO clinic_payment_receipts (payment_id, file_path, content_type, size_bytes) VALUES (?, ?, 'application/pdf', ?)",
                paymentId, key, bytes.size.toLong(),
            )
            val (info, resource) = receipts.open(paymentId)!!
            assertArrayEquals(bytes, resource.inputStream.use { it.readAllBytes() })
            assertEquals(paymentId, info.paymentId)

            // No token, a clinic staff token, and the clinic owner's doctor token.
            val tokens = listOf(null, token("seed.staff@shifa.dev", "CLINIC_STAFF"), token("seed.doctor1@shifa.dev", "DOCTOR"))
            for (auth in tokens) {
                val request = get("/$key").apply { auth?.let { header("Authorization", "Bearer $it") } }
                val status = mockMvc.perform(request).andReturn().response.status
                assertTrue(status in setOf(401, 403, 404), "GET /<receipt key> answered $status")
            }
            assertEquals(404, mockMvc.perform(get("/$key").header("Authorization", "Bearer ${tokens[1]}")).andReturn().response.status)
        } finally {
            receipts.discardFile(key)
            cleanUp(planId)
            issuedJtis.forEach { jdbc.update("DELETE FROM user_sessions WHERE token_jti = ?", it) }
        }
        assertNull(receipts.open(-1L))
    }

    @Test
    fun `two payments on one plan wait for each other`() {
        val planId = newPlan()
        val onlineId = onlinePayment()
        val aHolds = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val aCommitted = pool.submit<Long> {
                TransactionTemplate(tx).execute {
                    financeService.recordPaymentAndSync(planId, 1000, "UZS", TreatmentPlanPayment.PaymentMethod.CASH, null, null)
                    aHolds.countDown()
                    Thread.sleep(1500)
                }
                System.nanoTime()
            }
            assertTrue(aHolds.await(30, TimeUnit.SECONDS))
            // The row-lock clause Hibernate emits for PESSIMISTIC_WRITE: FOR NO KEY UPDATE lets a key-share lock (what a
            // foreign-key insert takes) through, FOR UPDATE would not (BE-W4 "Lock order").
            val keyShare = runCatching {
                jdbc.queryForObject("SELECT id FROM treatment_plans WHERE id = ? FOR KEY SHARE NOWAIT", Long::class.java, planId)
            }
            assertTrue(keyShare.isSuccess, "the plan lock blocks a key-share lock: Hibernate emits FOR UPDATE, not FOR NO KEY UPDATE")
            val bFinished = pool.submit<Long> {
                TransactionTemplate(tx).execute {
                    financeService.recordPaymentAndSync(
                        planId, 1000, "UZS", TreatmentPlanPayment.PaymentMethod.CLICK, null, null, onlinePaymentId = onlineId,
                    )
                }
                System.nanoTime()
            }
            // B waits at the plan lock itself, before the mirror check reads anything; the statement is Hibernate's own.
            val waiting = """SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'
                             AND query ILIKE '%from treatment_plans%for no key update%'"""
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var seenWaiting = false
            while (!seenWaiting && System.nanoTime() < deadline) {
                seenWaiting = jdbc.queryForObject(waiting, Long::class.java)!! > 0
                if (!seenWaiting) Thread.sleep(20)
            }
            assertTrue(seenWaiting, "the second request did not wait on the plan lock statement")
            assertTrue(bFinished.get(60, TimeUnit.SECONDS) > aCommitted.get(60, TimeUnit.SECONDS))
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM treatment_plan_payments WHERE plan_id = ?", Long::class.java, planId))
            assertEquals(2000L, jdbc.queryForObject("SELECT paid_amount_minor FROM treatment_plans WHERE id = ?", Long::class.java, planId))
        } finally {
            pool.shutdownNow()
            cleanUp(planId)
            jdbc.update("DELETE FROM payments WHERE id = ?", onlineId)
        }
    }

    @Test
    fun `an audit row without an entity id keeps its JSON details`() {
        rolledBack {
            auditService.record(clinicId(), userId("seed.doctor1@shifa.dev"), "W4_TEST", "TEST", null, mapOf("amountMinor" to 5L, "note" to null))
            val row = jdbc.queryForMap("SELECT entity_id, details->>'amountMinor' AS amount FROM clinic_finance_audit_log WHERE action_type = 'W4_TEST'")
            assertNull(row["entity_id"])
            assertEquals("5", row["amount"])
        }
    }
}
