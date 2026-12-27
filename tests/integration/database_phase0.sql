\set ON_ERROR_STOP on

BEGIN;
INSERT INTO tenants(id, name, status)
VALUES ('00000000-0000-4000-8000-000000000001', 'Tenant A', 'ACTIVE');

INSERT INTO tenants(id, name, status)
VALUES ('00000000-0000-4000-8000-000000000002', 'Tenant B', 'ACTIVE');

INSERT INTO health_check(id, tenant_id)
VALUES ('10000000-0000-4000-8000-000000000001',
        '00000000-0000-4000-8000-000000000001');

INSERT INTO audit_logs(id, tenant_id, actor, action, entity_type)
VALUES ('20000000-0000-4000-8000-000000000001',
        '00000000-0000-4000-8000-000000000001',
        'phase0-test',
        'CREATE',
        'health_check');

SELECT set_config('app.tenant_id',
                  '00000000-0000-4000-8000-000000000001',
                  true);

DO $$
BEGIN
    IF (SELECT count(*) FROM audit_logs) <> 1 THEN
        RAISE EXCEPTION 'tenant isolation test failed';
    END IF;
END;
$$;

INSERT INTO health_check(tenant_id)
VALUES ('00000000-0000-4000-8000-000000000002');

ROLLBACK;

BEGIN;

DO $$
BEGIN
    BEGIN
        INSERT INTO tenants(name, status)
        VALUES ('Invalid Tenant', 'INVALID');
        RAISE EXCEPTION 'status constraint test failed';
    EXCEPTION WHEN check_violation THEN
        NULL;
    END;

    BEGIN
        INSERT INTO health_check(tenant_id)
        VALUES ('40000000-0000-4000-8000-000000000001');
        RAISE EXCEPTION 'foreign key constraint test failed';
    EXCEPTION WHEN foreign_key_violation THEN
        NULL;
    END;
END;
$$;

INSERT INTO tenants(id, name)
VALUES ('50000000-0000-4000-8000-000000000001', 'Immutable Test');

INSERT INTO audit_logs(id, tenant_id, actor, action, entity_type)
VALUES ('60000000-0000-4000-8000-000000000001',
        '50000000-0000-4000-8000-000000000001',
        'phase0-test',
        'CREATE',
        'tenant');

DO $$
BEGIN
    BEGIN
        UPDATE audit_logs
        SET action = 'MODIFIED'
        WHERE id = '60000000-0000-4000-8000-000000000001';
        RAISE EXCEPTION 'audit immutability test failed';
    EXCEPTION WHEN raise_exception THEN
        IF SQLERRM <> 'audit_log records are immutable' THEN
            RAISE;
        END IF;
    END;
END;
$$;

SELECT count(*) AS tenant_count FROM tenants;
ROLLBACK;
