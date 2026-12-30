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
import org.junit.jupiter.api.io.TempDir;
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
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** V21 使用真实建表脚本、两个物理库和两张来源表，强制同刻归因跨页。 */
@Testcontainers
class FrozenAdCvrPostgresTest {
    @Container static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
    @TempDir Path dir;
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

    private DefaultApplicationArguments args(AdEventSource source, List<Row> rows, String target, String mode) throws Exception {
        Window window = new Window(source.code(), "fixture", "v1", "+08:00", BASE, BASE.plusSeconds(100),
                BASE.plusSeconds(200), BASE.plusSeconds(190), 10, List.of());
        Path file = dir.resolve(target + ".json");
        json.writeValue(file.toFile(), new Snapshot(1, mode, "test", window, FeatureAssembler.FEATURE_ORDER, rows));
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        return new DefaultApplicationArguments("--cvr-snapshot=" + file, "--cvr-snapshot-sha256=" + hash,
                "--cvr-output=" + dir.resolve(target), "--cvr-batch=2");
    }

    /** 先独立签准事件摘要、观察点和分片检查，再让导出器从真实来源物化。 */
    private void verifyExport(CvrSnapshotExportJob exporter,FrozenAdCvrSamples job,AdEventSource source,
                              List<Row> rows,Map<String,String> checks,JdbcTemplate db) throws Exception {
        var w=new Window(source.code(),"fixture","v1","+08:00",BASE,BASE.plusSeconds(100),
                BASE.plusSeconds(200),BASE.plusSeconds(190),10,List.of());
        var events=new ArrayList<Evidence>();
        for(Row r:rows) events.add(new Evidence(r.id(),CvrSnapshotExportJob.rowHash(r),r.visibleAt(),r.feature(),2,900L+events.size()));
        var proof=new Proof(1,"SYNTHETIC","lab",DB.getDatabaseName(),"public",BASE.plusSeconds(230),w,
                FeatureAssembler.FEATURE_ORDER,checks,List.of(new Slice(2,900,900L+events.size())),events);
        Path root=Files.createTempDirectory(dir,"private");
        Path file=root.resolve("proof.json");
        var clock=Clock.fixed(BASE.plusSeconds(220),ZoneOffset.UTC);
        var pin=FrozenAdCvrSamples.digest(Files.readAllBytes(Files.write(file,json.writeValueAsBytes(proof))));
        assertThrows(PublicErrorException.class,()->exporter.export(root,"0".repeat(64),"fixture",clock));
        assertThrows(PublicErrorException.class,()->exporter.export(root,pin,"other",clock));
        assertThrows(PublicErrorException.class,()->exporter.export(root,pin,"fixture",Clock.offset(clock,Duration.ofSeconds(10))));
        var original=events.set(1,events.getFirst());
        var dup=FrozenAdCvrSamples.digest(Files.readAllBytes(Files.write(file,json.writeValueAsBytes(proof))));
        assertThrows(PublicErrorException.class,()->exporter.export(root,dup,"fixture",clock));
        events.set(1,original);
        Files.write(file,json.writeValueAsBytes(proof));
        db.update("UPDATE "+source.code()+" SET request_id='changed' WHERE id=2");
        assertThrows(PublicErrorException.class,()->exporter.export(root,pin,"fixture",clock));
        db.update("UPDATE "+source.code()+" SET request_id='x' WHERE id=2");
        db.update("INSERT INTO "+source.code()+" (id,event_type,ts) VALUES(1,'CLICK','2026-01-01 08:00:01')");
        assertThrows(PublicErrorException.class,()->exporter.export(root,pin,"fixture",clock));
        db.update("DELETE FROM "+source.code()+" WHERE id=1");
        assertFalse(Files.exists(root.resolve("frozen")));
        Receipt receipt=exporter.export(root,pin,"fixture",clock);
        assertEquals(events.size(),receipt.events());
        assertEquals(checks,receipt.shardChecks());
        assertThrows(PublicErrorException.class,()->exporter.export(root,pin,"fixture",clock));
        job.generate(new DefaultApplicationArguments("--cvr-snapshot="+root.resolve("frozen/snapshot.json"),
                "--cvr-snapshot-sha256="+receipt.snapshotSha256(),"--cvr-output="+dir.resolve(source.code()+"-export"),
                "--cvr-batch=2"),source);
    }

    /** 10 扩容批与原有错误批共用独占库。两来源逐行对账完成后再清掉本批行。 */
    private void largeParity(JdbcTemplate db,CvrSnapshotExportJob exporter,FrozenAdCvrSamples job,
                             Map<String,String> checks,Path output) throws Exception {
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
        Path first=null;
        for(var source:AdEventSource.values()) {
            String table=source.code();
            db.batchUpdate("INSERT INTO "+table+"(id,event_type,request_id,user_id,ad_id,ts) VALUES (?,?,?,?,?,?)",
                    rows,500,(ps,r)->{
                        ps.setLong(1,r.id());
                        ps.setString(2,r.kind());
                        ps.setString(3,r.requestId());
                        ps.setLong(4,r.userId());
                        ps.setLong(5,r.adId());
                        ps.setObject(6,LocalDateTime.ofInstant(r.at(),ZoneOffset.ofHours(8)));
                    });
            var window=new Window(table,"fixture","v1","+08:00",BASE,BASE.plusSeconds(864000),end,end,86400,List.of());
            var proof=new Proof(1,"SYNTHETIC","lab",DB.getDatabaseName(),"public",end.plusSeconds(60),window,
                    FeatureAssembler.FEATURE_ORDER,checks,List.of(new Slice(2,900,15900)),events);
            var root=Files.createTempDirectory(dir,"large");
            var file=Files.write(root.resolve("proof.json"),json.writeValueAsBytes(proof));
            var clock=Clock.fixed(end.plusSeconds(10),ZoneOffset.UTC);
            var receipt=exporter.export(root,FrozenAdCvrSamples.digest(Files.readAllBytes(file)),"fixture",clock);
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
                if(first==null) first=target;
                for(var name:List.of("samples.csv","lineage.jsonl"))
                    assertEquals(-1,Files.mismatch(first.resolve(name),target.resolve(name)));
            }
            assertEquals(15000,db.update("DELETE FROM "+table+" WHERE id BETWEEN 2 AND 24001"));
        }
        Files.createDirectory(output);
        for(var name:List.of("samples.csv","lineage.jsonl","manifest.json"))
            Files.copy(first.resolve(name),output.resolve(name));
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
            checks.put("ds_"+checks.size(),FrozenAdCvrSamples.digest(audit.getStdout().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }

        var mapper = new SqlSessionTemplate(SpringSqlSessions.create(ds,
                "classpath*:mapper/offline/primary/**/*.xml")).getMapper(AdCvrInputMapper.class);
        var job = new FrozenAdCvrSamples(ds, mapper);
        String expanded=System.getProperty("batch2.cvr");
        if(expanded!=null) largeParity(jdbc,new CvrSnapshotExportJob(ds,mapper),job,checks,Path.of(expanded));
        var rows = List.of(row(2, 1, 3, "x", false), row(3, 2, 3, "x", true),
                row(4, 2, 3, "x", true), row(5, 2, 3, "x", false), row(6, 3, 3, "x", false),
                row(7, 2, 4, "x", true), row(8, 12, 4, "x", false), row(9, 91, 5, "y", true),
                row(10, 100, 7, "z", true), row(19, 100, 7, "z", false), row(11, 101, 7, "z", false), row(12, 120, 7, "z", true),
                row(13, 130, 8, "z", true), row(14, 181, 9, "z", true),
                row(15, 99, 2, "x", true), row(16, 100, 2, "x", true),
                row(17, 88, 3, "late", true), row(18, 70, 0, "missing", true));
        for (var source : AdEventSource.values()) {
            String table = source.code();
            for (var r : rows) {
                jdbc.update("INSERT INTO " + table + "(id,event_type,request_id,user_id,ad_id,ts) VALUES (?,?,?,?,?,?)",
                        r.id(), r.kind(), r.requestId(), r.userId(), r.adId(), LocalDateTime.ofInstant(r.at(), ZoneOffset.ofHours(8)));
            }
            jdbc.update("INSERT INTO " + table + "(id,event_type,ts) VALUES (100,'CLICK','2026-01-02')");
            verifyExport(new CvrSnapshotExportJob(ds,mapper),job,source,rows,checks,jdbc);
            var run = args(source, rows, table, "SYNTHETIC");
            job.generate(run, source);
            assertThrows(PublicErrorException.class, () -> job.generate(run, source));
            job.generate(args(source, rows, table + "2", "SYNTHETIC"), source);
            var q = json.readTree(FrozenAdCvrSamples.quality(dir.resolve(table)));
            assertEquals(3, q.get("trainRows").asInt());
            assertEquals(2, q.get("validRows").asInt());
            for (String key : List.of("noPriorClick","outsideWindow","extraConversion","trainCensored","validCensored",
                    "invalidIdentity","late","lateConversion","unavailableFeature","validPositive","trainPositive")) assertEquals(1, q.get(key).asInt(), key);
            assertEquals(2, q.get("crossing").asInt());
            assertTrue(Files.readString(dir.resolve(table + "/lineage.jsonl")).contains("[4,5,"));
            for (String name : List.of("samples.csv", "lineage.jsonl", "manifest.json")) {
                assertEquals(-1, Files.mismatch(dir.resolve(table + "/" + name), dir.resolve(table + "2/" + name)));
                if(!name.equals("manifest.json")) assertEquals(-1,Files.mismatch(dir.resolve(table+"/"+name),
                        dir.resolve(table+"-export/"+name)));
            }
            assertThrows(PublicErrorException.class, () -> job.generate(args(source, rows, "unapproved", "APPROVED"), source));
            jdbc.update("INSERT INTO " + table + "(id,event_type,ts) VALUES (1,'CLICK','2026-01-01 08:00:01')");
            assertThrows(PublicErrorException.class, () -> job.generate(args(source, rows, "late", "SYNTHETIC"), source));
            assertFalse(Files.exists(dir.resolve("late")));
            jdbc.update("UPDATE " + table + " SET ts=NULL WHERE id=1");
            assertThrows(PublicErrorException.class, () -> job.generate(args(source, rows, "null-time", "SYNTHETIC"), source));
        }
        jdbc.execute("ALTER TABLE ad_creative DROP COLUMN review_status");
        assertNotEquals(0, DB.execInContainer("psql", "-U", DB.getUsername(), "-d", DB.getDatabaseName(),
                "-f", "/tmp/check-cvr-shard.sql").getExitCode());
        for (String name : List.of("samples.csv", "lineage.jsonl"))
            assertEquals(-1, Files.mismatch(dir.resolve("ad_event/" + name), dir.resolve("ad_event_log/" + name)));
        if (System.getProperty("cvr.test.samples") != null) {
            Path output = Files.createDirectory(Path.of(System.getProperty("cvr.test.samples")));
            for (String name : List.of("samples.csv", "lineage.jsonl", "manifest.json"))
                Files.copy(dir.resolve("ad_event-export/" + name), output.resolve(name));
        }
    }
}
