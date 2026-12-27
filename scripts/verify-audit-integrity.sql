-- Verifies audit_logs immutability for P0 certification (BLK-003).
-- Run as the RUNTIME APP ROLE (the role platform-api connects as, e.g. the
-- ${app-db-role} from V4__runtime_database_role_and_audit.sql), against a
-- database that has at least one tenant and one audit_logs row, e.g.:
--
--   docker exec -i humancraft-studio-postgres-1 \
--     psql -U <app_db_role> -d humancraft -f - < scripts/verify-audit-integrity.sql
--
-- Expected result: every check below prints PASS. Any FAIL means the
-- immutability guarantees V1/V4 are supposed to provide are not actually
-- enforced for the role the application runs as, which is a real P0 blocker,
-- not just a documentation gap.

\set ON_ERROR_STOP off

DO $$
DECLARE
    sample_id UUID;
    sample_tenant UUID;
    row_count_before BIGINT;
    row_count_after BIGINT;
BEGIN
    SELECT id, tenant_id INTO sample_id, sample_tenant
    FROM audit_logs
    ORDER BY created_at ASC
    LIMIT 1;

    IF sample_id IS NULL THEN
        RAISE NOTICE 'SKIP: no audit_logs rows exist yet to test against; run after some API activity.';
        RETURN;
    END IF;

    PERFORM set_config('app.tenant_id', sample_tenant::text, true);
    SELECT count(*) INTO row_count_before FROM audit_logs;

    BEGIN
        UPDATE audit_logs SET action = 'TAMPERED' WHERE id = sample_id;
        RAISE NOTICE 'FAIL: UPDATE on audit_logs succeeded — immutability is NOT enforced for this role.';
    EXCEPTION
        WHEN insufficient_privilege THEN
            RAISE NOTICE 'PASS: UPDATE rejected by privilege (role has no UPDATE grant on audit_logs).';
        WHEN OTHERS THEN
            RAISE NOTICE 'PASS: UPDATE rejected by trigger (%).', SQLERRM;
    END;

    BEGIN
        DELETE FROM audit_logs WHERE id = sample_id;
        RAISE NOTICE 'FAIL: DELETE on audit_logs succeeded — immutability is NOT enforced for this role.';
    EXCEPTION
        WHEN insufficient_privilege THEN
            RAISE NOTICE 'PASS: DELETE rejected by privilege (role has no DELETE grant on audit_logs).';
        WHEN OTHERS THEN
            RAISE NOTICE 'PASS: DELETE rejected by trigger (%).', SQLERRM;
    END;

    SELECT count(*) INTO row_count_after FROM audit_logs;
    IF row_count_after <> row_count_before THEN
        RAISE NOTICE 'FAIL: audit_logs row count changed (% -> %) despite rejected statements.',
            row_count_before, row_count_after;
    ELSE
        RAISE NOTICE 'PASS: row count unchanged (%).', row_count_before;
    END IF;
END;
$$;

-- Cross-tenant isolation check: a session with no app.tenant_id set, or set
-- to a different tenant, must see zero rows for the sample tenant's audit log.
DO $$
DECLARE
    other_tenant UUID := gen_random_uuid();
    leaked_count BIGINT;
BEGIN
    PERFORM set_config('app.tenant_id', other_tenant::text, true);
    SELECT count(*) INTO leaked_count FROM audit_logs;
    IF leaked_count = 0 THEN
        RAISE NOTICE 'PASS: switching app.tenant_id to an unrelated tenant returns 0 audit_logs rows (RLS isolation holds).';
    ELSE
        RAISE NOTICE 'FAIL: % audit_logs rows visible under an unrelated tenant_id — RLS isolation is broken.', leaked_count;
    END IF;
END;
$$;
