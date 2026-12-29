package com.recsys.offline;

import com.recsys.offline.persistence.mapper.primary.*;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

/** 真实 PG 证明同窗冻结、丢文件恢复、不可覆盖与重复发布。 */
@Testcontainers
class ExperimentReportBindingTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");

    @Test void freezeAndPublish(@TempDir Path dir) throws Exception {
        var ds=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        var db=new JdbcTemplate(ds);
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/offline/primary/**/*.xml"));
        db.execute(Files.readString(Path.of("../recsys-rec-engine/src/main/resources/db/experiment-version/V001__experiment_version.sql")));
        db.execute(Files.readString(Path.of("src/main/resources/db/ab-report-context/V001__ab_report_context.sql")));
        db.execute("insert into experiment_membership values('demo',gen_random_uuid(),array['a'],1,20000,10000)");
        db.execute("insert into experiment_version(scope,version,revision,payload,digest,snapshot) values('demo','v1',1,'first','hash','{}')");
        db.execute("insert into experiment_applied(scope,instance,boot,version,at_ms) select 'demo','a','12345678-1234-1234-1234-123456789abc'::uuid,'v1',t from generate_series(1000,10000,1000) t");
        var reports=sessions.getMapper(ReportPublicationMapper.class);
        var binding=new ExperimentReportBinding(sessions.getMapper(ExperimentReportMapper.class),reports,ds,"demo","UTC");
        binding.generate(dir,"user_behavior",null,"1970-01-01T00:00:02","1970-01-01T00:00:07",0,
                (since,until,file)-> Files.writeString(file,"bucket,total\nb,42\n"));
        var name=db.queryForObject("select file_name from ab_report_run",String.class);
        Files.delete(dir.resolve(name));
        db.execute("delete from experiment_applied");
        assertEquals(0,db.queryForObject("select count(*) from ab_report_context_v1",Integer.class));
        var job=new PublishReportsJob(reports);
        ReflectionTestUtils.setField(job,"binding",binding);
        var args=new DefaultApplicationArguments("--eval-dir="+dir);
        job.run(args);
        job.run(args);
        assertEquals("bucket,total\nb,42\n",Files.readString(dir.resolve(name)));
        assertEquals(1,db.queryForObject("select count(*) from ab_report_context_v1 where segment_from=2000 and segment_to=7000 and version='v1'",Integer.class));
        Files.writeString(dir.resolve(name),"altered\n0\n");
        assertThrows(com.recsys.common.error.PublicErrorException.class,()->job.run(args));
        assertEquals(1,db.queryForObject("select count(*) from eval_report",Integer.class));

        // 101 个独立启动批次各证明一段。超限必须整窗失败，不得只保留前 100 个。
        db.execute("insert into experiment_applied(scope,instance,boot,version,at_ms) " +
                "select 'demo','a',md5(t::text)::uuid,'v1',t*10+d from generate_series(1,101) t cross join generate_series(1,2) d");
        assertEquals(101,db.queryForObject("select count(*) from experiment_effective_v1",Integer.class));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->binding.generate(
                dir,"user_behavior",null,"1970-01-01","1970-01-02",0,
                (since,until,file)-> Files.writeString(file,"bucket,total\nb,43\n")));
        assertEquals(1,db.queryForObject("select count(*) from ab_report_run",Integer.class));
    }
}
