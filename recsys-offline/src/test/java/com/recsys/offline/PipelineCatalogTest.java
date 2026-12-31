package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.objenesis.SpringObjenesis;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.recsys.offline.JobRunnerErrorTest.args;
import static com.recsys.offline.JobRunnerErrorTest.job;
import static com.recsys.offline.PipelineCatalog.Group;
import static org.junit.jupiter.api.Assertions.*;

/** 检查实际编译产物，覆盖独立 CLI、带条件的 Bean 和常规扫描入口。 */
class PipelineCatalogTest {
    @Test void everyConcreteJobAndStandaloneWorkerBelongsToExactlyOneGroup() throws Exception {
        var resources = new PathMatchingResourcePatternResolver();
        var metadata = new CachingMetadataReaderFactory(resources);
        var jobs = new AssignableTypeFilter(OfflineJob.class);
        var instances = new SpringObjenesis();
        var discovered = new HashSet<>(Set.of(ReleaseAuditJob.WORKER));
        for (var resource : resources.getResources("classpath*:com/recsys/offline/**/*.class")) {
            var reader = metadata.getMetadataReader(resource);
            var type = reader.getClassMetadata();
            if (!type.isIndependent() || !type.isConcrete() || !jobs.match(reader, metadata)) continue;
            // 只调用无依赖的 name()，不初始化业务构造器、数据库、模型或调度中心。
            var jobClass = Class.forName(type.getClassName()).asSubclass(OfflineJob.class);
            String name = instances.newInstance(jobClass).name();
            assertTrue(discovered.add(name), "重名作业 " + name);
        }
        var catalog = new HashSet<String>();
        for (var group : Group.values()) {
            for (var name : group.names) {
                assertTrue(catalog.add(name));
                assertEquals(group, PipelineCatalog.group(name));
            }
        }
        assertEquals(discovered, catalog);
        assertEquals(Group.MANAGED, PipelineCatalog.group(ReleaseAuditJob.WORKER));
    }

    @Test void onlyPresetStepsMayBeIntroducedByDependencyExpansion() {
        for (var template : List.of("recall", "ranking", "full", "quality")) {
            var plan = DagJob.plan(args("--pipeline=" + template));
            assertFalse(plan.isEmpty());
            assertTrue(Group.PRESET.names.containsAll(plan));
            assertEquals(plan.size(), Set.copyOf(plan).size());
        }
        assertEquals(13, Group.PRESET.names.size());
        assertEquals(Set.copyOf(Group.PRESET.names), Set.copyOf(DagJob.plan(args("--pipeline=full"))));
        assertEquals(List.of("sync-item-catalog"), DagJob.plan(args("--targets=sync-item-catalog")));
        assertEquals(ErrorCode.JOB_INVALID_ARGUMENT, assertThrows(PublicErrorException.class,
                () -> PipelineCatalog.checkPlan(List.of("seed-ads", "hot"), List.of("hot"))).errorCode());
        assertThrows(PublicErrorException.class, () -> DagJob.plan(args("--targets=run-dag")));
    }

    @Test void unclassifiedJobsCannotRunDirectlyOrAfterEarlierWrites() {
        var calls = new AtomicInteger();
        var runner = new JobRunner(List.of(job("import-items", calls::incrementAndGet),
                job("unclassified", calls::incrementAndGet), job("run-dag", calls::incrementAndGet)));
        assertEquals(ErrorCode.JOB_UNKNOWN, assertThrows(PublicErrorException.class,
                () -> OfflineApplication.main(new String[]{"--job=unclassified"})).errorCode());
        assertEquals(ErrorCode.JOB_UNKNOWN, assertThrows(PublicErrorException.class,
                () -> runner.run(args("--job=import-items", "--job=unclassified"))).errorCode());
        assertEquals(ErrorCode.JOB_UNKNOWN, assertThrows(PublicErrorException.class,
                () -> runner.run(args("--job=import-items", "--job=run-dag", "--targets=unclassified"))).errorCode());
        // 虽然已分类，当前上下文未装配的依赖也不能留到首项执行后才报错。
        assertEquals(ErrorCode.JOB_UNKNOWN, assertThrows(PublicErrorException.class,
                () -> runner.run(args("--job=import-items", "--job=run-dag", "--targets=hot"))).errorCode());
        assertEquals(0, calls.get());
    }
}
