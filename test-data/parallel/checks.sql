-- 只在刚导入的临时数据库中执行。负例必须命中相应约束，不能靠其他异常“通过”。
SET plpgsql.check_asserts = on;
DO $$
DECLARE
    failed_key text;
BEGIN
    ASSERT (SELECT title='Dawn Letter (1995)' FROM item WHERE item_id=73000001), '冲突回滚';
    ASSERT (SELECT count(DISTINCT category)=16 FROM item), '类目覆盖';
    ASSERT (SELECT count(*)=24 FROM item LEFT JOIN item_embedding USING(item_id)
            WHERE embedding IS NULL AND popularity=0), '无向量长尾';
    ASSERT NOT EXISTS (
        SELECT FROM app_user u CROSS JOIN LATERAL jsonb_array_elements_text(profile->'categories') c(category)
        WHERE NOT EXISTS (SELECT FROM item i WHERE i.category=c.category)
    ), '兴趣类目不存在';
    ASSERT NOT EXISTS (
        SELECT FROM search_alias s LEFT JOIN item i USING(item_id) WHERE i.item_id IS NULL
    ), '别名引用不存在的标题';
    ASSERT (SELECT count(*)=40 FROM (
        SELECT norm FROM search_alias
        WHERE scope='synthetic_parallel_v1' AND generation='g1' AND kind='pinyin' AND NOT deleted
        GROUP BY norm HAVING count(DISTINCT item_id)=2
    ) pairs), '同音词覆盖';
    ASSERT NOT EXISTS (
        SELECT FROM user_embedding e LEFT JOIN app_user u USING(user_id) WHERE u.user_id IS NULL
    ), '向量缺少用户';
    ASSERT NOT EXISTS (
        SELECT FROM user_behavior b LEFT JOIN app_user u USING(user_id) LEFT JOIN item i USING(item_id)
        WHERE i.item_id IS NULL OR u.user_id IS NULL OR u.profile->>'cohort' IN ('empty','interests-only')
           OR (b.action='RATING' AND b.value NOT BETWEEN 0.5 AND 5)
           OR (b.action='IMPRESSION' AND (b.position IS NULL OR b.position<1 OR b.exposure_id IS NULL))
    ), '行为关联、冷启动、评分或位置';
    ASSERT NOT EXISTS (
        SELECT FROM user_behavior WHERE action='IMPRESSION' GROUP BY exposure_id HAVING count(*)>1
    ), '重复曝光编号';
    ASSERT NOT EXISTS (
        SELECT FROM user_behavior c LEFT JOIN user_behavior i
          ON i.action='IMPRESSION' AND i.exposure_id=c.exposure_id AND i.user_id=c.user_id
         AND i.item_id=c.item_id AND i.bucket IS NOT DISTINCT FROM c.bucket AND i.ts<=c.ts
        WHERE c.action='CLICK' AND c.exposure_id IS NOT NULL AND i.id IS NULL
    ), '点击归因跨用户、物品、桶或时间';
    ASSERT (SELECT count(*)=3 FROM user_behavior WHERE action='CLICK' AND exposure_id IS NULL),
        '旧版无曝光编号点击';
    ASSERT (SELECT count(*)=1024 FROM (
        SELECT DISTINCT item_id FROM user_behavior WHERE user_id=72001023
    ) seen), '已看全量';
    ASSERT (SELECT count(*)=4 AND bool_and(users=200 AND imps=4000)
                   AND array_agg(clicks ORDER BY clicks)=ARRAY[400,600,800,1000]::bigint[] FROM (
        SELECT bucket, count(DISTINCT user_id) users, count(*) FILTER (WHERE action='IMPRESSION') imps,
               count(*) FILTER (WHERE action='CLICK') clicks
        FROM user_behavior WHERE scene='parallel-feed' AND ts>='2026-12-25' AND ts<'2027-01-01'
        GROUP BY bucket
    ) groups), '实验桶观察窗';
    BEGIN
        INSERT INTO user_behavior(id,user_id,item_id,action,exposure_id)
        VALUES (-1,72001022,73000012,'CLICK','px-repeat-2');
        RAISE EXCEPTION '重复点击未拒绝';
    EXCEPTION WHEN unique_violation THEN
        GET STACKED DIAGNOSTICS failed_key=CONSTRAINT_NAME;
        ASSERT failed_key='uq_behavior_click_exposure', '点击幂等索引未按预期拦截';
    END;

    ASSERT NOT EXISTS (
        SELECT FROM ad a LEFT JOIN item i USING(item_id) LEFT JOIN advertiser b USING(advertiser_id)
        WHERE i.item_id IS NULL OR b.advertiser_id IS NULL
           OR (a.audience_id IS NOT NULL AND NOT EXISTS (
                SELECT FROM ad_audience_seed s WHERE s.audience_id=a.audience_id))
    ), '广告主、目录、人群关联';
    ASSERT NOT EXISTS (
        SELECT FROM ad_audience_seed s LEFT JOIN app_user u USING(user_id) WHERE u.user_id IS NULL
    ), '人群种子缺少用户';
    ASSERT NOT EXISTS (
        SELECT FROM ad_contract c LEFT JOIN ad a USING(ad_id,advertiser_id)
        WHERE a.ad_id IS NULL OR c.start_ts>=c.end_ts
    ), '合约关联和起止时间';
    ASSERT NOT EXISTS (
        SELECT FROM ad_event e LEFT JOIN app_user u USING(user_id) LEFT JOIN ad a USING(ad_id)
        LEFT JOIN advertiser b ON b.advertiser_id=a.advertiser_id
        LEFT JOIN bidword w ON w.id=e.bidword_id AND w.ad_id=e.ad_id
        LEFT JOIN ad_creative c ON c.creative_id=e.creative_id AND c.ad_id=e.ad_id
        WHERE u.user_id IS NULL OR a.ad_id IS NULL OR a.review_status<>'approved'
           OR a.status<>'active' OR b.status<>'active'
           OR (e.event_type='IMPRESSION' AND (w.id IS NULL OR c.creative_id IS NULL
               OR c.status<>'active' OR c.review_status<>'approved'))
    ), '广告事件关联或审核状态';
    ASSERT NOT EXISTS (
        SELECT FROM ad_event GROUP BY request_id,ad_id,user_id
        HAVING count(*) FILTER (WHERE event_type='IMPRESSION')<>1
            OR count(*) FILTER (WHERE event_type IN ('CLICK','INVALID_CLICK'))>1
            OR min(ts) FILTER (WHERE event_type='IMPRESSION')<>min(ts)
            OR (count(*) FILTER (WHERE event_type='CONVERSION')>0 AND
                (count(*) FILTER (WHERE event_type='CLICK')<>1
                 OR max(ts) FILTER (WHERE event_type='CLICK')>=min(ts) FILTER (WHERE event_type='CONVERSION')))
    ), '广告曝光、点击、转化顺序';
    ASSERT (SELECT count(*)=480 FROM ad_event e JOIN ad a USING(ad_id) JOIN ad_conversion_fact f
          ON f.event_id='attributed:'||e.request_id||':'||e.ad_id AND f.advertiser_id=a.advertiser_id
         AND f.user_id=e.user_id AND f.occurred_at=e.ts AND f.objective='purchase'
        WHERE e.event_type='CONVERSION'), '转化事实';
END $$;
