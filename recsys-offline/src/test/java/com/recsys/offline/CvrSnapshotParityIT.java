package com.recsys.offline;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.FrozenAdCvrSamples.*;
import com.recsys.offline.CvrSnapshotExportJob.*;
import com.recsys.offline.persistence.mapper.primary.AdCvrInputMapper;
import com.recsys.offline.persistence.model.AdEventSource;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.rank.FeatureAssembler;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** V21 使用真实建表脚本、两个物理库和两张来源表，强制同刻归因跨页。 */
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="cvr.output",matches=".+")
@Testcontainers
class CvrSnapshotParityIT {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")).withLabel("batch2.cvr",System.getProperty("cvr.owner"));
    private final Path dir=Path.of(System.getProperty("cvr.output"));
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private Row row(long id, long second, long user, String request, boolean click) {
        Instant at = BASE.plusSeconds(second);
        Feature feature = new Feature("v1", BASE, id == 13 ? at.plusSeconds(1) : at,
                1, user == 7 ? "valid-only" : "a,b", List.of(.1, .2, .3, .4, .5));
        return new Row(id, click ? "CLICK" : "CONVERSION", request, user, 9L, at,
                id == 17 ? BASE.plusSeconds(100) : id == 19 ? BASE.plusSeconds(201) : at, click ? feature : null);
    }

    private void script(String name) throws Exception {
        DB.copyFileToContainer(MountableFile.forHostPath(Path.of("sql", name).toAbsolutePath()), "/tmp/setup.sql");
        var r = DB.execInContainer("psql", "-v", "ON_ERROR_STOP=1", "-U", DB.getUsername(), "-d",
                DB.getDatabaseName(), "-f", "/tmp/setup.sql");
        assertEquals(0, r.getExitCode(), r.getStderr());
    }

    @Test void sourceParityMaturityAndSnapshotBinding() throws Exception {
        var ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE EXTENSION vector; CREATE TABLE item(item_id BIGINT PRIMARY KEY)");
        script("02_ad_schema.sql");
        script("04b_ds1_bootstrap.sql");
        script("14_ad_event_log.sql");
        DB.copyFileToContainer(MountableFile.forHostPath(Path.of("../scripts/check-cvr-shard.sql").toAbsolutePath()),
                "/tmp/check-cvr-shard.sql");
        var checks=new TreeMap<String,String>();
        for (String database : List.of(DB.getDatabaseName(), "recsys_ds1")) {
            var audit = DB.execInContainer("psql", "-U", DB.getUsername(), "-d", database, "-f", "/tmp/check-cvr-shard.sql");
            assertEquals(0, audit.getExitCode(), audit.getStderr());
            assertTrue(audit.getStdout().contains("matches bootstrap contract"));
            Files.writeString(dir.resolve("ds_"+checks.size()),audit.getStdout());
            checks.put("ds_"+checks.size(),FrozenAdCvrSamples.digest(audit.getStdout().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }

        var mapper = new SqlSessionTemplate(SpringSqlSessions.create(ds,
                "classpath*:mapper/offline/primary/**/*.xml")).getMapper(AdCvrInputMapper.class);
        var job = new FrozenAdCvrSamples(ds, mapper);

        Files.writeString(dir.resolve("container"),DB.getContainerId());
        var exporter=new CvrSnapshotExportJob(ds,mapper);
        if(Boolean.getBoolean("cvr.reject")) {
            reject(jdbc,job,exporter,checks);
            return;
        }
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/offline/primary/**/*.xml"));
        var sync=new SyncAdEventLogJob(sessions);
        var store=new com.recsys.offline.adlog.AdEventSyncStore(sessions);
        List<Row> rows=new ArrayList<>();
        for(int i=1;i<=12000;i++) {
            int offset=i<=8000?i:i-8000;
            Instant click=BASE.plusSeconds((i<=8000?0:864000L)+offset*60L);
            String category=i>8000 && i%7==0?"only-valid":"group"+(i%3);
            var feature=new Feature("v1",BASE,click,1+i%251,category,
                    List.of(i%101/100d,i%13/12d,i%19/18d,i%23/22d,i%17/16d));
            rows.add(new Row(i*2L,"CLICK","op"+i,(long)i,9L,click,click,feature));
            if(i%4==0) {
                var conversion=click.plusSeconds(1+i%3600);
                rows.add(new Row(i*2L+1,"CONVERSION","op"+i,(long)i,9L,conversion,conversion,null));
            }
        }
        rows.sort(Comparator.comparing(Row::at).thenComparingLong(Row::id));
        var events=new ArrayList<Evidence>();
        for(var r:rows) events.add(new Evidence(r.id(),CvrSnapshotExportJob.rowHash(r),r.visibleAt(),
                r.feature(),2,900L+events.size()));
        var end=BASE.plusSeconds(1728000);

        // 低号在第一次扫描结束后才提交，必须由下一轮补齐，不以最大 ID 推断无洞。
        var sourceId=UUID.randomUUID().toString();
        var args=new DefaultApplicationArguments("--source-id="+sourceId);
        try(var connection=ds.getConnection()) {
            connection.setAutoCommit(false);
            try(var insert=connection.createStatement()) {
                insert.execute("INSERT INTO ad_event(id,event_type,request_id,user_id,ad_id,ts) VALUES(2,'CLICK','op1',1,9,'2026-01-01 08:01:00')");
            }
            jdbc.batchUpdate("INSERT INTO ad_event(id,event_type,request_id,user_id,ad_id,ts) VALUES (?,?,?,?,?,?)",
                    rows.subList(1,rows.size()),500,(ps,r)->{
                        ps.setLong(1,r.id());
                        ps.setString(2,r.kind());
                        ps.setString(3,r.requestId());
                        ps.setLong(4,r.userId());
                        ps.setLong(5,r.adId());
                        ps.setObject(6,LocalDateTime.ofInstant(r.at(),ZoneOffset.ofHours(8)));
                    });

            sync.run(args);
            checkpoint(jdbc,store,"before",14999);
            connection.commit();
        }
        sync.run(args);
        checkpoint(jdbc,store,"after",15000);
        for(var source:AdEventSource.values()) {
            var table=source.code();
            var window=new Window(table,sourceId,"v1","+08:00",BASE,BASE.plusSeconds(864000),end,end,86400,List.of());
            var proof=new Proof(1,"SYNTHETIC","lab",DB.getDatabaseName(),"public",end.plusSeconds(60),window,
                    FeatureAssembler.FEATURE_ORDER,checks,List.of(new Slice(2,900,15900)),events);
            var root=folder(table);
            var file=Files.write(root.resolve("proof.json"),json.writeValueAsBytes(proof));
            var clock=Clock.fixed(end.plusSeconds(10),ZoneOffset.UTC);
            var receipt=exporter.export(root,FrozenAdCvrSamples.digest(Files.readAllBytes(file)),sourceId,clock);
            assertEquals(15000,receipt.events());
            for(int page:List.of(1000,5000)) {
                Path target=root.resolve("page"+page);
                job.generate(new DefaultApplicationArguments("--cvr-snapshot="+root.resolve("frozen/snapshot.json"),
                        "--cvr-snapshot-sha256="+receipt.snapshotSha256(),"--cvr-output="+target,"--cvr-batch="+page),source);
                var q=json.readTree(FrozenAdCvrSamples.quality(target));
                assertEquals(2000,q.required("trainPositive").asInt());
                assertEquals(6000,q.required("trainNegative").asInt());
                assertEquals(1000,q.required("validPositive").asInt());
                assertEquals(3000,q.required("validNegative").asInt());

            }
        }
    }

    private Path folder(String name) throws Exception {
        return Files.createDirectory(dir.resolve(name), java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
    }

    private void checkpoint(JdbcTemplate jdbc, com.recsys.offline.adlog.AdEventSyncStore store,
                            String phase,int count) throws Exception {
        var cp=store.checkpoint();
        assertEquals("COMPLETE",cp.state());
        var actual=jdbc.queryForMap("SELECT count(*) AS total,count(*) filter(where id=2) AS low FROM ad_event_log");
        assertEquals(count,((Number)actual.get("total")).intValue());
        json.writeValue(dir.resolve(phase+".json").toFile(),Map.of("checkpoint",cp,"counts",actual));
    }

    /** 保留每个失败输入及拒绝结果；解除注入后在原表上重新冻结并逐行分页。 */
    private void reject(JdbcTemplate jdbc,FrozenAdCvrSamples job,CvrSnapshotExportJob exporter,
                        Map<String,String> checks) throws Exception {
        var rows = List.of(row(2, 1, 3, "x", false), row(3, 2, 3, "x", true),
                row(4, 2, 3, "x", true), row(5, 2, 3, "x", false), row(6, 3, 3, "x", false),
                row(7, 2, 4, "x", true), row(8, 12, 4, "x", false), row(9, 91, 5, "y", true),
                row(10, 100, 7, "z", true), row(19, 100, 7, "z", false), row(11, 101, 7, "z", false), row(12, 120, 7, "z", true),
                row(13, 130, 8, "z", true), row(14, 181, 9, "z", true),
                row(15, 99, 2, "x", true), row(16, 100, 2, "x", true),
                row(17, 88, 3, "late", true), row(18, 70, 0, "missing", true));

        var source=AdEventSource.AD_EVENT;
        var table=source.code();
            for (var r : rows) {
                jdbc.update("INSERT INTO " + table + "(id,event_type,request_id,user_id,ad_id,ts) VALUES (?,?,?,?,?,?)",
                        r.id(), r.kind(), r.requestId(), r.userId(), r.adId(), LocalDateTime.ofInstant(r.at(), ZoneOffset.ofHours(8)));
            }
        var w=new Window(source.code(),"fixture","v1","+08:00",BASE,BASE.plusSeconds(100),
                BASE.plusSeconds(200),BASE.plusSeconds(190),10,List.of());
        var events=new ArrayList<Evidence>();
        for(Row r:rows) events.add(new Evidence(r.id(),CvrSnapshotExportJob.rowHash(r),r.visibleAt(),r.feature(),2,900L+events.size()));
        var proof=new Proof(1,"SYNTHETIC","lab",DB.getDatabaseName(),"public",BASE.plusSeconds(230),w,
                FeatureAssembler.FEATURE_ORDER,checks,List.of(new Slice(2,900,900L+events.size())),events);

        var clock=Clock.fixed(BASE.plusSeconds(220),ZoneOffset.UTC);
        for(String fault:List.of("missing","gap","jump","expired","duplicate","mutation","undated","fingerprint","limit","oversize","restored")) {
            var root=folder(fault);
            var node=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(proof);
            var list=(com.fasterxml.jackson.databind.node.ArrayNode)node.get("events");
            switch(fault) {
                case "missing" -> ((com.fasterxml.jackson.databind.node.ObjectNode)node.get("shardChecks")).remove("ds_1");
                case "gap" -> ((com.fasterxml.jackson.databind.node.ArrayNode)node.at("/window/gaps")).add("pending");
                case "jump" -> ((com.fasterxml.jackson.databind.node.ObjectNode)list.get(1)).put("offset",1000);
                case "expired" -> node.put("validUntil",clock.instant().toString());
                case "duplicate" -> ((com.fasterxml.jackson.databind.node.ObjectNode)list.get(1)).put("id",2);
                case "mutation" -> assertEquals(1,jdbc.update("UPDATE ad_event SET request_id='changed' WHERE id=2"));
                case "undated" -> assertEquals(1,jdbc.update("UPDATE ad_event SET ts=NULL WHERE id=2"));
                case "limit" -> { while(list.size()<=100000) list.add(list.get(0)); }
                case "oversize" -> node.put("approvalRef","x".repeat(64*1024*1024));
            }
            var file=root.resolve("proof.json");
            json.writeValue(file.toFile(),node);
            var pin=FrozenAdCvrSamples.digest(Files.readAllBytes(file));
            if(!fault.equals("restored")) {
                var sourceId=fault.equals("fingerprint")?"replaced":"fixture";
                var dbRow=jdbc.queryForMap("SELECT request_id, ts::text AS time FROM ad_event WHERE id=2");
                var error=assertThrows(PublicErrorException.class,()->exporter.export(root,pin,sourceId,clock));
                assertFalse(Files.exists(root.resolve("frozen")));
                json.writeValue(root.resolve("rejection.json").toFile(),Map.of("source",sourceId,"db",dbRow,
                        "error",error.getClass().getSimpleName(),"pin",pin));
                jdbc.update("UPDATE ad_event SET request_id='x',ts='2026-01-01 08:00:01' WHERE id=2");
                continue;
            }
            var receipt=exporter.export(root,pin,"fixture",clock);
            for(int page:List.of(5001,1,1000)) {
                var args=new DefaultApplicationArguments("--cvr-snapshot="+root.resolve("frozen/snapshot.json"),
                        "--cvr-snapshot-sha256="+receipt.snapshotSha256(),"--cvr-output="+root.resolve("page"+page),
                        "--cvr-batch="+page);
                if(page>5000) {
                    var failure=assertThrows(PublicErrorException.class,()->job.generate(args,source));
                    Files.writeString(root.resolve("page-error"),failure.getClass().getSimpleName());
                } else job.generate(args,source);
            }
        }
        jdbc.execute("ALTER TABLE ad_creative DROP COLUMN review_status");
        var audit=DB.execInContainer("psql","-U",DB.getUsername(),"-d",DB.getDatabaseName(),"-f","/tmp/check-cvr-shard.sql");
        assertNotEquals(0,audit.getExitCode());
        Files.writeString(dir.resolve("audit-error"),audit.getStdout()+audit.getStderr());
        jdbc.execute("ALTER TABLE ad_creative ADD COLUMN review_status text DEFAULT 'approved'");
        var recovered=DB.execInContainer("psql","-U",DB.getUsername(),"-d",DB.getDatabaseName(),"-f","/tmp/check-cvr-shard.sql");
        assertEquals(0,recovered.getExitCode());
        Files.writeString(dir.resolve("audit-restored"),recovered.getStdout());
    }
}
