-- Refunds against a payment line: an online consultation payment or a clinic settlement row.
-- The old empty table "refunds" (V58) is left as it is.
-- No IF NOT EXISTS on purpose: this file runs once, in one transaction; a second run by hand stops at its first
-- statement and changes nothing.
CREATE TABLE payment_refunds (
    id                  BIGSERIAL PRIMARY KEY,
    online_payment_id   BIGINT REFERENCES payments(id) ON DELETE CASCADE,
    ledger_payment_id   BIGINT REFERENCES treatment_plan_payments(id) ON DELETE CASCADE,
    clinic_id           BIGINT REFERENCES clinics(id) ON DELETE SET NULL,
    amount_minor        BIGINT NOT NULL,
    currency            VARCHAR(3) NOT NULL,
    route               VARCHAR(16) NOT NULL DEFAULT 'CLINIC',
    status              VARCHAR(16) NOT NULL DEFAULT 'REFUNDED',
    reason_code         VARCHAR(32),
    note                TEXT,
    refunded_by_user_id BIGINT NOT NULL REFERENCES users(id),
    idempotency_key     VARCHAR(128) NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT payment_refunds_one_parent CHECK (num_nonnulls(online_payment_id, ledger_payment_id) = 1),
    CONSTRAINT payment_refunds_amount_positive CHECK (amount_minor > 0),
    CONSTRAINT payment_refunds_route CHECK (route IN ('CLINIC', 'CARD')),
    CONSTRAINT payment_refunds_status CHECK (status IN ('REQUESTED', 'IN_TRANSIT', 'REFUNDED', 'FAILED')),
    CONSTRAINT payment_refunds_reason CHECK (
        reason_code IS NULL
        OR reason_code IN ('VISIT_CANCELLED', 'SERVICE_NOT_PROVIDED', 'OVERCHARGE', 'PATIENT_COMPLAINT', 'OTHER')
    )
);

CREATE UNIQUE INDEX ux_payment_refunds_actor_key ON payment_refunds (refunded_by_user_id, idempotency_key);
CREATE INDEX idx_payment_refunds_online ON payment_refunds (online_payment_id) WHERE online_payment_id IS NOT NULL;
CREATE INDEX idx_payment_refunds_ledger ON payment_refunds (ledger_payment_id) WHERE ledger_payment_id IS NOT NULL;

-- The cap: refunds that are not FAILED can never add up to more than the amount paid.
-- The parent row is locked, so two concurrent refunds of one payment run one after the other.
-- It holds at READ COMMITTED only (each statement sees rows committed before it starts): a refund write sets no
-- isolation level. It sees INSERT only: a refund row is never updated in this version.
CREATE FUNCTION payment_refunds_enforce_cap() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    paid_amount   BIGINT;
    paid_currency VARCHAR(3);
    already       BIGINT;
BEGIN
    IF NEW.online_payment_id IS NOT NULL THEN
        SELECT amount_minor, currency INTO paid_amount, paid_currency
          FROM payments
         WHERE id = NEW.online_payment_id AND status = 'PAID' AND kind = 'CONSULTATION'
           FOR UPDATE;
    ELSE
        SELECT amount_minor, currency INTO paid_amount, paid_currency
          FROM treatment_plan_payments
         WHERE id = NEW.ledger_payment_id AND online_payment_id IS NULL AND kind = 'APPOINTMENT_SETTLEMENT'
           FOR UPDATE;
    END IF;

    IF paid_amount IS NULL THEN
        RAISE EXCEPTION 'payment_refunds_parent: no refundable payment (a paid consultation payment or a clinic settlement)'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.currency <> paid_currency THEN
        RAISE EXCEPTION 'payment_refunds_currency: the refund currency differs from the payment' USING ERRCODE = '23514';
    END IF;
    -- A row inserted as FAILED holds no money. It is not counted below, so it is not capped either.
    IF NEW.status = 'FAILED' THEN
        RETURN NEW;
    END IF;

    SELECT COALESCE(SUM(amount_minor), 0) INTO already
      FROM payment_refunds
     WHERE status <> 'FAILED'
       AND ((NEW.online_payment_id IS NOT NULL AND online_payment_id = NEW.online_payment_id)
         OR (NEW.ledger_payment_id IS NOT NULL AND ledger_payment_id = NEW.ledger_payment_id));

    -- Compared as a remainder so a huge amount cannot overflow BIGINT before the check.
    IF NEW.amount_minor > paid_amount - already THEN
        RAISE EXCEPTION 'payment_refunds_cap: refunds would exceed the amount paid' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER trg_payment_refunds_cap
    BEFORE INSERT ON payment_refunds
    FOR EACH ROW EXECUTE FUNCTION payment_refunds_enforce_cap();

-- Clinic History reads settlement rows by time. Their clinic is treatment_plans.clinic_id (through plan_id);
-- the ledger row has no clinic column.
CREATE INDEX idx_tpp_settlement_recorded
    ON treatment_plan_payments (recorded_at DESC)
    WHERE kind = 'APPOINTMENT_SETTLEMENT';
