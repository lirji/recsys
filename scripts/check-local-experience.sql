-- 本机迁移验收。仅由可切换两个角色的迁移账号运行，合成政策始终不提交。
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path=public,pg_catalog;
SET LOCAL ROLE recsys_experience_approval;
INSERT INTO experience_policy(scope,version,approval_ref,build,state,can_read,valid_from,valid_until,
    delete_by,retention_minutes,rate,byte_limit,build_limit,actor_limit,routes,metrics,threshold_unit,min_events)
VALUES ('local_test','test','SYNTHETIC-ROLLBACK','test-only','ACTIVE',true,now()-interval '1 minute',
    now()+interval '1 minute',now()+interval '2 minutes',1,0.01,32768,20,5,'/recommend','LCP','EVENTS',2);
SET LOCAL ROLE recsys_experience_runtime;
DO $$BEGIN
 BEGIN
   UPDATE experience_policy SET state='PAUSED' WHERE scope='local_test' AND build='test-only';
   RAISE EXCEPTION '运行角色越权';
 EXCEPTION WHEN insufficient_privilege THEN NULL;
 END;
 PERFORM version FROM experience_policy WHERE scope='local_test' AND build='test-only' AND state='ACTIVE'
    AND now()>=valid_from AND now()<valid_until FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION '缺少有效合成政策'; END IF;
END$$;
INSERT INTO experience_minute VALUES
 ('local_test','test','test-only',0,'/recommend','LCP','test','ok','desktop',1,now()-interval '1 minute'),
 ('local_test','test','test-only',60000,'/recommend','LCP','test','ok','desktop',1,now()+interval '1 minute')
ON CONFLICT (scope,build,minute_ms,route_template,metric,value_bucket,result_class,device_class)
DO UPDATE SET samples=experience_minute.samples+EXCLUDED.samples,
 expires_at=LEAST(experience_minute.expires_at,EXCLUDED.expires_at);
DO $$BEGIN
 DELETE FROM experience_minute WHERE scope='local_test' AND build='test-only' AND expires_at<=now();
 IF NOT FOUND OR (SELECT count(*) FROM experience_minute WHERE scope='local_test' AND build='test-only')<>1
 THEN RAISE EXCEPTION '到期清理异常'; END IF;
END$$;
SET LOCAL ROLE recsys_experience_approval;
UPDATE experience_policy SET state='REVOKED' WHERE scope='local_test' AND build='test-only';
SET LOCAL ROLE recsys_experience_runtime;
DO $$BEGIN
 DELETE FROM experience_minute m USING experience_policy p
 WHERE (m.scope,m.build)=(p.scope,p.build) AND p.state='REVOKED' AND m.scope='local_test' AND m.build='test-only';
 IF NOT FOUND THEN RAISE EXCEPTION '撤销清理异常'; END IF;
END$$;
ROLLBACK;
