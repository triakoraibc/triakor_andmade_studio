ALTER TABLE durable_queue_outbox
    ADD COLUMN IF NOT EXISTS claim_id UUID,
    ADD COLUMN IF NOT EXISTS claim_until TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS available_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN IF NOT EXISTS published_at TIMESTAMPTZ;

DROP INDEX IF EXISTS idx_outbox_pending;
CREATE INDEX idx_outbox_pending
    ON durable_queue_outbox(published, dead_lettered, available_at, created_at);
