-- BE-R7: the patient's "refund issued" notification (type PAYMENT_REFUND_ISSUED). Expand-only: nullable columns and
-- one partial unique index. The notifications feature never reads payment tables: what the inbox item says about the
-- refund is copied onto the row when it is written.
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS payment_ref VARCHAR(32);
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS payment_refund_id BIGINT REFERENCES payment_refunds(id) ON DELETE SET NULL;

-- Decision 7d "Data": what the inbox item says about the refund, stored when the notification is written.
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS refund_amount_minor BIGINT;
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS refund_currency VARCHAR(3);
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS refund_route VARCHAR(16);
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS refund_provider_name VARCHAR(64);
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS refund_payee_name VARCHAR(255);
ALTER TABLE notifications ADD COLUMN IF NOT EXISTS refund_reason_code VARCHAR(32);

-- One "refund issued" notification per refund row, whatever retries happen.
CREATE UNIQUE INDEX IF NOT EXISTS ux_notifications_refund_issued
    ON notifications (payment_refund_id)
    WHERE payment_refund_id IS NOT NULL AND type = 'PAYMENT_REFUND_ISSUED';
