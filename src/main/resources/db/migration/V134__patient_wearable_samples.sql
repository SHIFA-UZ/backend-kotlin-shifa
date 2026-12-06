-- Manual sync of wearable samples from the patient app. One row per patient, type, window start, and source:
-- posting the same sample again updates it instead of inserting a second row.
CREATE TABLE IF NOT EXISTS patient_wearable_samples (
    id          BIGSERIAL PRIMARY KEY,
    patient_id  BIGINT NOT NULL REFERENCES patient_profiles(id) ON DELETE CASCADE,
    type        VARCHAR(32) NOT NULL,
    value       NUMERIC(14, 4) NOT NULL,
    unit        VARCHAR(32) NOT NULL,
    start_time  TIMESTAMPTZ NOT NULL,
    end_time    TIMESTAMPTZ NOT NULL,
    source      VARCHAR(32) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT patient_wearable_samples_identity UNIQUE (patient_id, type, start_time, source),
    CONSTRAINT patient_wearable_samples_type CHECK (type IN ('HEART_RATE', 'STEPS', 'SLEEP')),
    CONSTRAINT patient_wearable_samples_source CHECK (source IN ('apple_health', 'health_connect')),
    CONSTRAINT patient_wearable_samples_unit CHECK (char_length(unit) BETWEEN 1 AND 32),
    CONSTRAINT patient_wearable_samples_value CHECK (value >= 0),
    CONSTRAINT patient_wearable_samples_window CHECK (end_time >= start_time)
);
