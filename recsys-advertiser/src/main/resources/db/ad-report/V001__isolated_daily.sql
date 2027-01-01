-- 只在隔离主库 ds_0 安装，应用角色仅 SELECT。批次由离线核对方一次性追加。
CREATE TABLE isolated_ad_day (
  scope text NOT NULL,
  batch text NOT NULL,
  advertiser_id bigint NOT NULL CHECK(advertiser_id>0),
  business_day date NOT NULL,
  ad_id bigint NOT NULL CHECK(ad_id>0),
  currency text NOT NULL CHECK(currency='CNY'),
  impressions bigint NOT NULL CHECK(impressions>=0),
  clicks bigint NOT NULL CHECK(clicks>=0),
  conversions bigint NOT NULL CHECK(conversions>=0),
  posted_fen bigint NOT NULL,
  pending_fen bigint NOT NULL CHECK(pending_fen>=0),
  PRIMARY KEY(scope,batch,advertiser_id,business_day,ad_id,currency)
);
COMMENT ON TABLE isolated_ad_day IS '已核对的隔离广告日快照，严禁用作正式收入';
COMMENT ON COLUMN isolated_ad_day.scope IS '部署范围';
COMMENT ON COLUMN isolated_ad_day.batch IS '不可变核对批次';
COMMENT ON COLUMN isolated_ad_day.advertiser_id IS '授权账户';
COMMENT ON COLUMN isolated_ad_day.business_day IS 'UTC业务日';
COMMENT ON COLUMN isolated_ad_day.ad_id IS '广告编号';
COMMENT ON COLUMN isolated_ad_day.currency IS '隔离人民币';
COMMENT ON COLUMN isolated_ad_day.impressions IS '曝光次数';
COMMENT ON COLUMN isolated_ad_day.clicks IS '点击次数';
COMMENT ON COLUMN isolated_ad_day.conversions IS '转化次数';
COMMENT ON COLUMN isolated_ad_day.posted_fen IS '隔离入账含冲正净额分';
COMMENT ON COLUMN isolated_ad_day.pending_fen IS '未决义务分';
