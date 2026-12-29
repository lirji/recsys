-- 安装者在明确配置本范围的三个无继承、非管理角色后执行。限专用模拟数据库，不创建角色或修改外部库。
DO $$
DECLARE
    p simulation_v1.access_policy%ROWTYPE;
    role_name name;
BEGIN
    FOR p IN SELECT * FROM simulation_v1.access_policy LOOP
        FOREACH role_name IN ARRAY ARRAY[p.controller,p.runner,p.publisher] LOOP
            IF NOT EXISTS(SELECT 1 FROM pg_roles r WHERE rolname=role_name AND r.rolcanlogin
                    AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolbypassrls)
                    AND NOT EXISTS(SELECT 1 FROM pg_auth_members x WHERE member=r.oid))
               OR role_name=current_user OR (SELECT count(*) FROM simulation_v1.access_policy a
                      WHERE role_name IN (a.controller,a.runner,a.publisher))<>1
            THEN RAISE EXCEPTION 'role must have one specific duty'; END IF;
            EXECUTE format('GRANT USAGE ON SCHEMA simulation_v1 TO %I',role_name);
            EXECUTE format('GRANT SELECT ON simulation_v1.access_policy,simulation_v1.source TO %I',role_name);
        END LOOP;
        EXECUTE format('GRANT INSERT(scope,snapshot_id,advertiser_id,manifest,manifest_sha,payload_sha,expires_ms)
                        ON simulation_v1.source TO %I',p.publisher);
        EXECUTE format('GRANT INSERT ON simulation_v1.trajectory TO %I',p.publisher);
        EXECUTE format('GRANT SELECT,INSERT ON simulation_v1.command TO %I',p.controller);
        EXECUTE format('GRANT SELECT,INSERT(scope,advertiser_id,run_id,snapshot_id,payload_sha,frozen,frozen_sha),
                        UPDATE(state,fence,lease_until,updated_ms,reason) ON simulation_v1.run TO %I',p.controller);
        EXECUTE format('GRANT SELECT ON simulation_v1.trajectory TO %I',p.runner);
        EXECUTE format('GRANT SELECT,UPDATE(state,fence,lease_until,updated_ms,reason,attempt,result,result_sha)
                        ON simulation_v1.run TO %I',p.runner);
    END LOOP;
END $$;
