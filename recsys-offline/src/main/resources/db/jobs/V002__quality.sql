CREATE TABLE jobs_v1.quality_report (
    run_id uuid PRIMARY KEY REFERENCES jobs_v1.job_run,
    scope text NOT NULL,
    target text NOT NULL,
    policy text NOT NULL,
    business_window bigint NOT NULL,
    revision integer NOT NULL,
    feature_release text NOT NULL,
    feature_sha text NOT NULL,
    vector_version text NOT NULL,
    recall_version text NOT NULL,
    rank_sha text NOT NULL,
    runtime_sha text NOT NULL,
    expected integer NOT NULL CHECK (expected>0),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
COMMENT ON TABLE jobs_v1.quality_report IS '一次运行的不可变质量策略、资源绑定与期望检查项';
COMMENT ON COLUMN jobs_v1.quality_report.run_id IS '完成巡检的运行号';
COMMENT ON COLUMN jobs_v1.quality_report.scope IS '授权范围';
COMMENT ON COLUMN jobs_v1.quality_report.target IS '逻辑部署目标，跨版本追踪告警';
COMMENT ON COLUMN jobs_v1.quality_report.policy IS '固定阈值版本';
COMMENT ON COLUMN jobs_v1.quality_report.business_window IS '被检查的窗口截止秒';
COMMENT ON COLUMN jobs_v1.quality_report.revision IS '该窗口的显式重算号';
COMMENT ON COLUMN jobs_v1.quality_report.feature_release IS '特征版本';
COMMENT ON COLUMN jobs_v1.quality_report.feature_sha IS '特征清单摘要';
COMMENT ON COLUMN jobs_v1.quality_report.vector_version IS '向量版本或 none';
COMMENT ON COLUMN jobs_v1.quality_report.recall_version IS '召回清单摘要或 none';
COMMENT ON COLUMN jobs_v1.quality_report.rank_sha IS '排序模型摘要或 none';
COMMENT ON COLUMN jobs_v1.quality_report.runtime_sha IS '各路执行统计摘要或 none';
COMMENT ON COLUMN jobs_v1.quality_report.expected IS '策略要求的度量总数';
COMMENT ON COLUMN jobs_v1.quality_report.recorded_at IS '入账时间';

CREATE TABLE jobs_v1.quality_metric (
    run_id uuid NOT NULL REFERENCES jobs_v1.quality_report,
    metric text NOT NULL,
    strategy text NOT NULL,
    source text NOT NULL,
    observed_at bigint NOT NULL,
    valid_until bigint NOT NULL,
    numerator bigint NOT NULL CHECK (numerator>=0),
    denominator bigint NOT NULL CHECK (denominator>=0),
    direction text NOT NULL CHECK (direction IN ('MIN','MAX')),
    threshold numeric NOT NULL,
    required boolean NOT NULL,
    status text NOT NULL CHECK (status IN ('PASSED','BREACHED','NO_DATA','UNKNOWN','STALE')),
    PRIMARY KEY (run_id,metric,strategy)
);
COMMENT ON TABLE jobs_v1.quality_metric IS '按指标与策略保存原始证据。未知和无数据均不视为通过';
COMMENT ON COLUMN jobs_v1.quality_metric.run_id IS '所属巡检';
COMMENT ON COLUMN jobs_v1.quality_metric.metric IS '检查项稳定编码';
COMMENT ON COLUMN jobs_v1.quality_metric.strategy IS 'ALL 代表全局必需项，其他按能力隔离';
COMMENT ON COLUMN jobs_v1.quality_metric.source IS '可追溯数据源';
COMMENT ON COLUMN jobs_v1.quality_metric.observed_at IS '实际采集的 Unix 秒';
COMMENT ON COLUMN jobs_v1.quality_metric.valid_until IS '通过结论失效的 Unix 秒';
COMMENT ON COLUMN jobs_v1.quality_metric.numerator IS '分子，年龄指标记录秒数';
COMMENT ON COLUMN jobs_v1.quality_metric.denominator IS '分母，为零没有有效样本';
COMMENT ON COLUMN jobs_v1.quality_metric.direction IS '下限或上限';
COMMENT ON COLUMN jobs_v1.quality_metric.threshold IS '策略阈值';
COMMENT ON COLUMN jobs_v1.quality_metric.required IS '是否阻止该策略晋级';
COMMENT ON COLUMN jobs_v1.quality_metric.status IS '写入当时的结论';

CREATE TABLE jobs_v1.quality_head (
    scope text NOT NULL,
    target text NOT NULL,
    metric text NOT NULL,
    strategy text NOT NULL,
    run_id uuid NOT NULL REFERENCES jobs_v1.quality_report,
    business_window bigint NOT NULL,
    revision integer NOT NULL,
    is_open boolean NOT NULL,
    changed boolean NOT NULL,
    PRIMARY KEY (scope,target,metric,strategy)
);
COMMENT ON TABLE jobs_v1.quality_head IS '同一部署目标的最新观测和告警状态，旧窗口迟到不回写';
COMMENT ON COLUMN jobs_v1.quality_head.scope IS '授权范围';
COMMENT ON COLUMN jobs_v1.quality_head.target IS '逻辑部署目标';
COMMENT ON COLUMN jobs_v1.quality_head.metric IS '指标';
COMMENT ON COLUMN jobs_v1.quality_head.strategy IS '受影响能力';
COMMENT ON COLUMN jobs_v1.quality_head.run_id IS '最近的运行';
COMMENT ON COLUMN jobs_v1.quality_head.business_window IS '已接纳的最新窗口';
COMMENT ON COLUMN jobs_v1.quality_head.revision IS '该窗口的重算号';
COMMENT ON COLUMN jobs_v1.quality_head.is_open IS '是否处于异常';
COMMENT ON COLUMN jobs_v1.quality_head.changed IS '本次写入是否需要生成转换记录';

CREATE TABLE jobs_v1.quality_alert (
    event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id uuid NOT NULL,
    metric text NOT NULL,
    strategy text NOT NULL,
    event text NOT NULL CHECK (event IN ('OPEN','RECOVER')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(run_id,metric,strategy,event),
    FOREIGN KEY (run_id,metric,strategy) REFERENCES jobs_v1.quality_metric
);
COMMENT ON TABLE jobs_v1.quality_alert IS '去重告警事件，可用于受限查询与投递';
COMMENT ON COLUMN jobs_v1.quality_alert.event_id IS '告警流水';
COMMENT ON COLUMN jobs_v1.quality_alert.run_id IS '产生变化的运行';
COMMENT ON COLUMN jobs_v1.quality_alert.metric IS '指标编码';
COMMENT ON COLUMN jobs_v1.quality_alert.strategy IS '受影响能力';
COMMENT ON COLUMN jobs_v1.quality_alert.event IS '打开或恢复';
COMMENT ON COLUMN jobs_v1.quality_alert.created_at IS '检测到变化的时间';

CREATE INDEX quality_list ON jobs_v1.quality_report(scope,target,business_window DESC,revision DESC);

CREATE VIEW jobs_v1.quality_current AS
SELECT m.*,CASE WHEN status='PASSED' AND valid_until<=extract(epoch FROM now()) THEN 'STALE' ELSE status END AS current_status
  FROM jobs_v1.quality_metric m;
COMMENT ON VIEW jobs_v1.quality_current IS '查询和晋级实时复核时效，不改写历史状态';

CREATE VIEW jobs_v1.quality_gate AS
SELECT r.run_id,r.scope,r.target,r.policy,r.business_window,r.revision,r.feature_release,r.feature_sha,
       r.vector_version,r.recall_version,r.rank_sha,r.runtime_sha,
       count(m.run_id)=r.expected AND coalesce(bool_and(m.current_status='PASSED')
           FILTER (WHERE m.required AND m.strategy='ALL'),false) AS base_ready,
       coalesce(array_agg(DISTINCT m.strategy ORDER BY m.strategy)
           FILTER (WHERE m.required AND m.strategy!='ALL' AND m.current_status!='PASSED'),'{}') AS blocked
  FROM jobs_v1.quality_report r
  JOIN jobs_v1.job_run j ON j.run_id=r.run_id AND j.state='SUCCEEDED'
  LEFT JOIN jobs_v1.quality_current m ON r.run_id=m.run_id GROUP BY r.run_id;
COMMENT ON VIEW jobs_v1.quality_gate IS '必需项缺失关闭全局准入，可选能力分别受限。晋级还必须核对当前版本与实际执行证明';
