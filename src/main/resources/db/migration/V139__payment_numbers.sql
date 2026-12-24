-- D5: one PAY-n number sequence shared by online payments (payments) and clinic desk payments
-- (treatment_plan_payments). Shown as #PAY-n in both apps.
-- Both tables are numbered by the database, so a row written by any code, old or new, gets its number.
CREATE SEQUENCE IF NOT EXISTS payment_number_seq AS BIGINT START WITH 1 INCREMENT BY 1;

ALTER TABLE payments ADD COLUMN IF NOT EXISTS payment_number BIGINT;
ALTER TABLE treatment_plan_payments ADD COLUMN IF NOT EXISTS payment_number BIGINT;

-- Backfill: only rows that have no number yet, both tables in one order by time, continuing after the
-- highest number already given out (0 on the first run). A row that has a number is never renumbered.
-- A desk-ledger row with online_payment_id is a copy of a payments row (the same money): no number of its own.
CREATE TEMP TABLE tmp_payment_numbers ON COMMIT DROP AS
WITH base AS (
    SELECT GREATEST(
        (SELECT COALESCE(MAX(payment_number), 0) FROM payments),
        (SELECT COALESCE(MAX(payment_number), 0) FROM treatment_plan_payments)
    ) AS n
)
SELECT r.src, r.id, base.n + row_number() OVER (ORDER BY r.at, r.src, r.id) AS n
FROM (
    SELECT 'O' AS src, id, COALESCE(paid_at, created_at) AS at
    FROM payments WHERE payment_number IS NULL
    UNION ALL
    SELECT 'D' AS src, id, recorded_at AS at
    FROM treatment_plan_payments WHERE online_payment_id IS NULL AND payment_number IS NULL
) r CROSS JOIN base;

UPDATE payments p
SET payment_number = t.n
FROM tmp_payment_numbers t
WHERE t.src = 'O' AND t.id = p.id AND p.payment_number IS NULL;

UPDATE treatment_plan_payments d
SET payment_number = t.n
FROM tmp_payment_numbers t
WHERE t.src = 'D' AND t.id = d.id AND d.payment_number IS NULL;

-- The sequence never moves back: above every number in both tables and above its own position.
SELECT setval('payment_number_seq',
    GREATEST(
        (SELECT COALESCE(MAX(payment_number), 0) FROM payments) + 1,
        (SELECT COALESCE(MAX(payment_number), 0) FROM treatment_plan_payments) + 1,
        (SELECT CASE WHEN is_called THEN last_value + 1 ELSE last_value END FROM payment_number_seq)
    ), false);

-- Online payments: the column default numbers every new row.
ALTER TABLE payments ALTER COLUMN payment_number SET DEFAULT nextval('payment_number_seq');

-- Desk payments: a trigger numbers every new row that is not a copy of an online payment. A column default
-- cannot do this (it would number the copies too). The application never sets the number.
CREATE OR REPLACE FUNCTION treatment_plan_payments_number() RETURNS trigger AS $$
BEGIN
    IF NEW.payment_number IS NULL AND NEW.online_payment_id IS NULL THEN
        NEW.payment_number := nextval('payment_number_seq');
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_tpp_payment_number ON treatment_plan_payments;
CREATE TRIGGER trg_tpp_payment_number
    BEFORE INSERT ON treatment_plan_payments
    FOR EACH ROW
    EXECUTE FUNCTION treatment_plan_payments_number();

CREATE UNIQUE INDEX IF NOT EXISTS ux_payments_payment_number
    ON payments (payment_number) WHERE payment_number IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS ux_tpp_payment_number
    ON treatment_plan_payments (payment_number) WHERE payment_number IS NOT NULL;
