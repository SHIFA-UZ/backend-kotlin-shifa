-- Several doctor-side requests load an appointment, work for a while and save every column (no version
-- column, no dynamic update). A payment confirmed in between would be overwritten with the old
-- 'PAY_IN_CLINIC', and a refund recorded in between with the old 'PAID'.
-- Rule 1: REFUNDED is final. Whatever an update says, a refunded visit stays REFUNDED.
-- Rule 2: a PAID visit never falls back to PAY_IN_CLINIC (PAY_IN_CLINIC is only set when a visit is created).
-- The database keeps the old value silently; every other change passes (PAID -> REFUNDED, PENDING -> PAID, ...).
CREATE OR REPLACE FUNCTION appointments_keep_paid() RETURNS trigger AS $$
BEGIN
    IF OLD.payment_status = 'REFUNDED' THEN
        NEW.payment_status := 'REFUNDED';
    ELSIF OLD.payment_status = 'PAID' AND NEW.payment_status = 'PAY_IN_CLINIC' THEN
        NEW.payment_status := 'PAID';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_appointments_keep_paid ON appointments;
CREATE TRIGGER trg_appointments_keep_paid
    BEFORE UPDATE OF payment_status ON appointments
    FOR EACH ROW
    EXECUTE FUNCTION appointments_keep_paid();
