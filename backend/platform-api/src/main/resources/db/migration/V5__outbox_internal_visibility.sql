DROP POLICY IF EXISTS tenant_outbox_isolation ON durable_queue_outbox;
ALTER TABLE durable_queue_outbox NO FORCE ROW LEVEL SECURITY;
ALTER TABLE durable_queue_outbox DISABLE ROW LEVEL SECURITY;
