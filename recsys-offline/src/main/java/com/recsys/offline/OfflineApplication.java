package com.recsys.offline;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 离线作业启动类。各作业以 CommandLineRunner / 带 --job= 参数的方式触发:
 *   import-items / backfill-embedding / itemcf / hot / user-embedding / gen-samples
 * 具体作业由 Track A/E 实现。
 */
@SpringBootApplication(scanBasePackages = "com.recsys")
public class OfflineApplication {
    /** 文件预检与独立对账使用最小上下文，避免全量扫描初始化四路数据库。 */
    public static void main(String[] args) {
        var requested = new DefaultApplicationArguments(args).getOptionValues("job");
        // 独立 worker 不经过 JobRunner，先在创建任何启动上下文前校验整个请求。
        if (requested != null) requested.forEach(PipelineCatalog::group);
        if (requested != null && requested.contains(OpenAiVectorsJob.NAME)) {
            ReleaseAuditPlan.require(requested.size() == 1);
            var application = new SpringApplication(OpenAiVectorsJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(CatalogOpenAiJob.NAME)) {
            ReleaseAuditPlan.require(requested.size() == 1);
            var application = new SpringApplication(CatalogOpenAiJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(DatasetBuildJob.NAME)) {
            ReleaseAuditPlan.require(requested.size() == 1);
            var application = new SpringApplication(DatasetBuildJob.class, JobRunner.class,
                    com.recsys.embedding.LocalBgeEmbeddingClient.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(AdSimulationJob.NAME)) {
            ReleaseAuditPlan.require(requested.size()==1);
            var application=new SpringApplication(AdSimulationJob.class,JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && (requested.contains(ReleaseAuditJob.NAME) || requested.contains(ReleaseAuditJob.WORKER))) {
            boolean worker = requested.contains(ReleaseAuditJob.WORKER);
            ReleaseAuditPlan.require(requested.size()==1 && (!worker || args.length==1));
            var application = worker
                    ? new SpringApplication(ReleaseAuditJob.class, OfflineJobHandler.class, OfflineWorker.class)
                    : new SpringApplication(ReleaseAuditJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            try (var context = application.run(args)) {
                if (worker) context.getBean(OfflineWorker.class).awaitTermination();
            }
            return;
        }
        if (requested != null && requested.contains(TitleDictionaryJob.NAME)) {
            ReleaseAuditPlan.require(requested.size()==1);
            var application = new SpringApplication(TitleDictionaryJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && (requested.contains(CvrSnapshotExportJob.NAME) || requested.contains(VerifiedExperimentJob.NAME))) {
            ReleaseAuditPlan.require(requested.size()==1);
            Class<?> job=requested.contains(CvrSnapshotExportJob.NAME)?CvrSnapshotExportJob.class:VerifiedExperimentJob.class;
            var application=new SpringApplication(job,JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(ObjectiveSamplesJob.NAME)) {
            ReleaseAuditPlan.require(requested.size()==1);
            var application = new SpringApplication(ObjectiveSamplesJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(DatasetRecallJob.NAME)) {
            if (requested.size() != 1) {
                throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.JOB_INVALID_ARGUMENT);
            }
            var application = new SpringApplication(DatasetRecallJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(DatasetVectorsJob.NAME)) {
            if (requested.size() != 1) {
                throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.JOB_INVALID_ARGUMENT);
            }
            var application = new SpringApplication(DatasetVectorsJob.class, JobRunner.class,
                    com.recsys.embedding.LocalBgeEmbeddingClient.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(DatasetFeaturesJob.NAME)) {
            if (requested.size() != 1) {
                throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.JOB_INVALID_ARGUMENT);
            }
            var application = new SpringApplication(DatasetFeaturesJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(DatasetImportJob.NAME)) {
            if (requested.size() != 1) {
                throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.JOB_INVALID_ARGUMENT);
            }
            // 专用连接参数没有主库回退，命令也不能混入 DAG 或旧写作业。
            var application = new SpringApplication(DatasetImportJob.class, DatasetPreflightJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains(DatasetPreflightJob.NAME)) {
            // 禁止混入 import-behavior 等有写入副作用的作业。
            if (requested.size() != 1) {
                throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.JOB_INVALID_ARGUMENT);
            }
            var application = new SpringApplication(DatasetPreflightJob.class, JobRunner.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.run(args).close();
            return;
        }
        if (requested != null && requested.contains("billing-reconciliation")) {
            if (requested.size() != 1) throw new com.recsys.common.error.PublicErrorException(com.recsys.common.error.ErrorCode.JOB_INVALID_ARGUMENT);
            var application = new SpringApplication(BillingReconciliationCliConfiguration.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            try (var context = application.run(args)) {
                // ApplicationRunner已经完成本次有界调用；及时关闭channel而不是遗留CLI进程。
            }
            return;
        }
        SpringApplication.run(OfflineApplication.class, args);
    }
}
