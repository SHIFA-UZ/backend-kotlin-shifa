-- D12: an online consultation payment belongs to the practice clinic of the appointment's doctor.
-- New payments get it from the application (ClinicVisits.clinicIdOf at checkout); this file adds the column and
-- backfills old rows. Every statement can run again without effect.
ALTER TABLE payments
    ADD COLUMN IF NOT EXISTS clinic_id BIGINT REFERENCES clinics(id) ON DELETE SET NULL;

-- Careful backfill. t = the visit's created_at (statement 2: the payment's). A payment gets the doctor's
-- present clinic when the doctor has a practice clinic AND
--   (b)  the doctor has no membership row of any OTHER clinic, active or not, that began at or before t, OR
--   (a') the doctor's row of the present clinic began at or before t AND no row of another clinic began
--        after that row and at or before t.
-- (a') is part (a) of the shared rule made safe for old rows: a doctor who comes back to a clinic gets the
-- old membership row again, so a later row of another clinic means "was away, or is back", and the rows
-- cannot say which. Every other old payment keeps NULL and is shown to no clinic.
-- 1) through the appointment's doctor
UPDATE payments p
   SET clinic_id = dp.clinic_id
  FROM appointments a
  JOIN doctor_profiles dp ON dp.id = a.doctor_id
 WHERE p.kind = 'CONSULTATION'
   AND p.clinic_id IS NULL
   AND p.appointment_id = a.id
   AND dp.clinic_id IS NOT NULL
   AND (
        NOT EXISTS (SELECT 1 FROM clinic_memberships o
                     WHERE o.user_id = dp.user_id
                       AND o.clinic_id <> dp.clinic_id
                       AND o.created_at <= a.created_at)
        OR EXISTS (SELECT 1 FROM clinic_memberships m
                    WHERE m.user_id = dp.user_id
                      AND m.clinic_id = dp.clinic_id
                      AND m.created_at <= a.created_at
                      AND NOT EXISTS (SELECT 1 FROM clinic_memberships o2
                                       WHERE o2.user_id = dp.user_id
                                         AND o2.clinic_id <> dp.clinic_id
                                         AND o2.created_at > m.created_at
                                         AND o2.created_at <= a.created_at))
       );

-- 2) the appointment is gone (link set to NULL): through the payee doctor. The payment's own creation
--    time stands in for the visit's.
UPDATE payments p
   SET clinic_id = dp.clinic_id
  FROM doctor_profiles dp
 WHERE p.kind = 'CONSULTATION'
   AND p.clinic_id IS NULL
   AND p.appointment_id IS NULL
   AND p.payee_doctor_id = dp.id
   AND dp.clinic_id IS NOT NULL
   AND (
        NOT EXISTS (SELECT 1 FROM clinic_memberships o
                     WHERE o.user_id = dp.user_id
                       AND o.clinic_id <> dp.clinic_id
                       AND o.created_at <= p.created_at)
        OR EXISTS (SELECT 1 FROM clinic_memberships m
                    WHERE m.user_id = dp.user_id
                      AND m.clinic_id = dp.clinic_id
                      AND m.created_at <= p.created_at
                      AND NOT EXISTS (SELECT 1 FROM clinic_memberships o2
                                       WHERE o2.user_id = dp.user_id
                                         AND o2.clinic_id <> dp.clinic_id
                                         AND o2.created_at > m.created_at
                                         AND o2.created_at <= p.created_at))
       );

CREATE INDEX IF NOT EXISTS idx_payments_clinic_paid
    ON payments (clinic_id, paid_at DESC)
    WHERE clinic_id IS NOT NULL AND kind = 'CONSULTATION' AND status = 'PAID';
