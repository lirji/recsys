package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 旧作业迁移清单。归类不授予执行权，独立入口仍由各自的启动上下文和权限管理。 */
final class PipelineCatalog {
    private PipelineCatalog() {}

    /** 分类仅供进程内规划，命令协议仍使用原有作业名。 */
    enum Group {
        PRESET("import-items", "import-behavior", "backfill-embedding", "user-embedding", "item-cf", "user-cf",
                "swing", "hot", "idf", "build-features", "gen-samples", "gen-samples-mt", "data-quality"),
        MANAGED(DatasetBuildJob.NAME, ReleaseAuditJob.NAME, ReleaseAuditJob.WORKER, AdSimulationJob.NAME, "run-dag"),
        FROZEN_INPUT(OpenAiVectorsJob.NAME, CatalogOpenAiJob.NAME, DatasetPreflightJob.NAME, DatasetImportJob.NAME, DatasetVectorsJob.NAME, DatasetFeaturesJob.NAME,
                DatasetRecallJob.NAME, "import-tower", "import-r9-embeddings", "import-semantic-id",
                TitleDictionaryJob.NAME, "backfill-multimodal"),
        TRAINING("gen-samples-impr", ObjectiveSamplesJob.NAME, "gen-ad-cvr-samples", "gen-ad-uplift-samples",
                CvrSnapshotExportJob.NAME, "bandit-stats", "cold-bandit-stats", "train-ftrl", "rec-calibrate",
                "tune-fusion", "eval"),
        REPORTING("ab-report", "ab-evidence", VerifiedExperimentJob.NAME, "ad-report", "ad-attribution",
                "ad-calibrate", "ad-delay", "ad-explore-stats", "ad-ocpc", "ad-quality", "lookalike", "publish-reports"),
        OWNER_ONLY("sync-ad-event-log", "sync-behavior-log", "sync-item-catalog", "billing-reconciliation",
                "seed-ads", "sim-ad-events", "sim-ad-uplift-data", "sim-rec-events");

        final List<String> names;

        Group(String... names) {
            this.names = List.of(names);
        }
    }

    private static final Map<String, Group> GROUPS = index();

    private static Map<String, Group> index() {
        var entries = new HashMap<String, Group>();
        for (var group : Group.values()) {
            for (String name : group.names) {
                if (entries.putIfAbsent(name, group) != null) {
                    throw new IllegalStateException("离线作业重复归类");
                }
            }
        }
        return Map.copyOf(entries);
    }

    /** 新增作业须显式分类，不能因为 Spring 扫描到实现就默认可调度。 */
    static Group group(String name) {
        var group = GROUPS.get(name);
        if (group == null) throw new PublicErrorException(ErrorCode.JOB_UNKNOWN);
        return group;
    }

    /** 兼容旧版显式目标；预置目标及自动展开的前置依赖只允许迁移清单内的十三个节点。 */
    static void checkPlan(List<String> order, List<String> explicitTargets) {
        for (String name : order) {
            Group group = group(name);
            if ("run-dag".equals(name) || (group != Group.PRESET && !explicitTargets.contains(name))) {
                throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
            }
        }
    }
}
