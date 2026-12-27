DO $$
DECLARE
    app_password TEXT := '${app-db-password}';
BEGIN
    IF app_password IS NULL OR length(app_password) < 32 THEN
        RAISE EXCEPTION 'HUMANCRAFT_APP_DB_PASSWORD must contain at least 32 bytes';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '${app-db-role}') THEN
        EXECUTE format(
            'CREATE ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOBYPASSRLS',
            '${app-db-role}',
            app_password
        );
    ELSE
        EXECUTE format(
            'ALTER ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOBYPASSRLS',
            '${app-db-role}',
            app_password
        );
    END IF;
END;
$$;

GRANT USAGE ON SCHEMA public TO ${app-db-role};
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    tenants,
    assets,
    processing_jobs,
    processing_results,
    durable_queue_outbox,
    audit_logs,
    health_check
TO ${app-db-role};
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO ${app-db-role};

ALTER TABLE durable_queue_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE durable_queue_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS tenant_outbox_isolation ON durable_queue_outbox;
CREATE POLICY tenant_outbox_isolation ON durable_queue_outbox
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE UPDATE, DELETE ON TABLE audit_logs FROM ${app-db-role};
