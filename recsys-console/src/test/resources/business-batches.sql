INSERT INTO business_deployment(scope) VALUES('lab');
INSERT INTO business_batch(scope,ref,kind,facts,cutoff) VALUES
('lab','approved-01','IMPORT','[{"id":"501","title":"第一集","category":"剧情"},{"id":"502","title":"第二集","category":"剧情"}]','2027-01-01Z'),
('lab','invalid','IMPORT','[{"id":"101","title":"重复","category":"剧情"},{"id":"0"}]','2027-01-01Z'),
('lab','interest-v1','PREVIEW','[{"id":"101","category":"科幻"},{"id":"102","category":"剧情"}]','2027-01-01Z'),
('lab','audit-01','AUDIT','[{"id":"ad-001","domain":"目录","actor":"operator","action":"审核","time":"2026-12-31T12:00:00Z","resourceId":"11","before":"1","version":"2","state":"SUCCEEDED"}]','2027-01-01Z');
INSERT INTO business_batch
SELECT 'lab','sample-v1','EVENTS',jsonb_agg(jsonb_build_object(
'id',i::text,'time',to_char(timestamp '2026-12-31 12:00:00'-i*interval '1 minute','YYYY-MM-DD"T"HH24:MI:SS"Z"'),
'userId',CASE WHEN i=1 THEN '23' ELSE '7' END,'itemId','101','request','r-'||i,
'scene','home','type',CASE WHEN i<=5 THEN '曝光' WHEN i<=7 THEN '点击' WHEN i=8 THEN '转化' ELSE '推荐' END,
'status',CASE WHEN i=7 THEN '重复' ELSE '有效' END,'exposure','exp-'||least(i,5),'click','click-1','recall','TAG') ORDER BY i),
'2027-01-01T00:00:00Z','2026-12-25T00:00:00Z' FROM generate_series(1,25) i;
