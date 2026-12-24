-- A confirmed pay-in-clinic visit is one desk-ledger row (kind) plus one plan line (origin), both linked
-- to the appointment. NULL kind / origin = every row that existed before.
ALTER TABLE treatment_plan_payments
    ADD COLUMN IF NOT EXISTS kind VARCHAR(32),
    ADD COLUMN IF NOT EXISTS reference VARCHAR(64),
    ADD COLUMN IF NOT EXISTS service_id BIGINT,
    ADD COLUMN IF NOT EXISTS service_title VARCHAR(160),
    ADD COLUMN IF NOT EXISTS expected_amount_minor BIGINT;

ALTER TABLE treatment_plan_lines
    ADD COLUMN IF NOT EXISTS origin VARCHAR(32);

-- One settlement per appointment, whatever the application does.
CREATE UNIQUE INDEX IF NOT EXISTS ux_tpp_settlement_per_appointment
    ON treatment_plan_payments (linked_appointment_id)
    WHERE kind = 'APPOINTMENT_SETTLEMENT';

-- "Not collected" (D6): the visit leaves the approvals queue, no money is recorded, payment_status stays.
-- Insert-only. One row per appointment.
CREATE TABLE IF NOT EXISTS appointment_payment_not_collected (
    id BIGSERIAL PRIMARY KEY,
    appointment_id BIGINT NOT NULL REFERENCES appointments(id) ON DELETE CASCADE,
    clinic_id BIGINT NOT NULL REFERENCES clinics(id) ON DELETE CASCADE,
    reason VARCHAR(300) NOT NULL,
    expected_amount_minor BIGINT,
    currency VARCHAR(3),
    created_by_user_id BIGINT REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ux_apnc_appointment UNIQUE (appointment_id)
);
CREATE INDEX IF NOT EXISTS idx_apnc_clinic ON appointment_payment_not_collected (clinic_id);

-- One desk payment per instalment item, whatever the item row says (second review, finding 1): a stale save
-- can turn a paid item back to PENDING; a second collection then fails on this index.
ALTER TABLE treatment_plan_payments
    ADD COLUMN IF NOT EXISTS installment_item_id BIGINT REFERENCES installment_items(id) ON DELETE SET NULL;

-- Items already paid at the desk: link their payment, where the payment belongs to exactly one item.
UPDATE treatment_plan_payments p
SET installment_item_id = i.id
FROM installment_items i
WHERE i.payment_id = p.id
  AND p.online_payment_id IS NULL
  AND p.installment_item_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM installment_items o WHERE o.payment_id = p.id AND o.id <> i.id);

CREATE UNIQUE INDEX IF NOT EXISTS ux_tpp_installment_item
    ON treatment_plan_payments (installment_item_id)
    WHERE installment_item_id IS NOT NULL;

-- Receipt files of desk payments (D18). Insert-only: a new upload is a new row, the newest row is shown.
CREATE TABLE IF NOT EXISTS clinic_payment_receipts (
    id BIGSERIAL PRIMARY KEY,
    payment_id BIGINT NOT NULL REFERENCES treatment_plan_payments(id) ON DELETE CASCADE,
    file_path TEXT NOT NULL,
    content_type VARCHAR(100) NOT NULL,
    size_bytes BIGINT NOT NULL,
    uploaded_by_user_id BIGINT REFERENCES users(id) ON DELETE SET NULL,
    uploaded_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_cpr_payment ON clinic_payment_receipts (payment_id, id DESC);

-- The approvals queue reads pay-in-clinic visits of a clinic's doctors.
CREATE INDEX IF NOT EXISTS idx_appointments_pay_in_clinic
    ON appointments (doctor_id, start_at)
    WHERE payment_status = 'PAY_IN_CLINIC';
