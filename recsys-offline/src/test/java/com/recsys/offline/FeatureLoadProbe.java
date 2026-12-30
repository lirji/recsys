package com.recsys.offline;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import static org.junit.jupiter.api.Assertions.*;

/** 08 显式启动的后台特征流。继承独占 PG、Redis，绝不写入在线推荐库。 */
class FeatureLoadProbe extends BuildFeaturesPostgresTest {
    @Test void continuous() throws Exception {
        var root=Path.of(System.getProperty("batch2.activity")).toRealPath();
        var progress=root.resolve("features.log");
        long stop=System.nanoTime()+TimeUnit.MINUTES.toNanos(10);
        db.execute("INSERT INTO item SELECT n,'cat'||(n%4) FROM generate_series(1,12) n");
        db.execute("INSERT INTO user_behavior SELECT n%40+1,n%12+1,'RATING',n%5+1 FROM generate_series(1,2000) n");
        // 复用一个物理连接，避免每批都在共享宿主上执行多次数据库握手。数据和任务保持不变。
        try(var pool=new com.zaxxer.hikari.HikariDataSource()) {
            pool.setJdbcUrl(PG.getJdbcUrl());
            pool.setUsername(PG.getUsername());
            pool.setPassword(PG.getPassword());
            pool.setMaximumPoolSize(1);
            var sql=new org.mybatis.spring.SqlSessionTemplate(com.recsys.persistence.spring.SpringSqlSessions.create(
                    pool,"classpath*:mapper/offline/primary/**/*.xml"));
            var worker=new BuildFeaturesJob(sql.getMapper(
                    com.recsys.offline.persistence.mapper.primary.FeatureStatsMapper.class),features);
            runBatches(root,progress,stop,worker);
        }
    }

    private void runBatches(Path root,Path progress,long stop,BuildFeaturesJob worker) throws Exception {
        int batch=0;
        while(!Files.exists(root.resolve("stop"))) {
            assertTrue(System.nanoTime()<stop,"在线探针未按时停止");
            worker.run(new DefaultApplicationArguments());
            assertFalse(features.itemFeatures(1).isEmpty());
            assertFalse(features.userFeatures(1).isEmpty());
            Files.writeString(progress,Instant.now().toEpochMilli()+" "+(++batch)+"\n",
                    StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            Thread.sleep(400);
        }
        assertTrue(batch>0);
    }
}
