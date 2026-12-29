package com.recsys.console.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.console.persistence.mapper.primary.ExperimentContextMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;

/** 授权交集与内容校验都通过后才可关联历史。 */
@Testcontainers
class ExperimentContextPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");

    @Test void bothScopesRequired(@TempDir Path folder) throws Exception {
        var ds=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        var db=new JdbcTemplate(ds);
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/console/primary/**/*.xml"));
        db.execute(Files.readString(Path.of("../recsys-offline/src/main/resources/db/ab-report-context/V001__ab_report_context.sql")));
        db.execute("create table eval_report(id bigint, name text,category text)");
        String name="ab-report-test.csv";
        db.update("insert into eval_report values (1,?,'ab-report')",name);
        db.update("insert into ab_report_run(scope,run_id,file_name,source,zone,from_ms,to_ms,file_digest,report_id) values('demo',gen_random_uuid(),?,'user_behavior','UTC',1000,3000,'digest',1)",name);
        var access=mock(ResourceAccess.class);
        when(access.actor()).thenReturn("operator");
        when(access.scope()).thenReturn("demo");
        var controller=new ExperimentContextController(sessions.getMapper(ExperimentContextMapper.class),access,new ObjectMapper(),folder.toString());
        assertThrows(PublicHttpException.class,()->controller.read(name));
        when(access.allows("report",name,"view")).thenReturn(true);
        assertThrows(PublicHttpException.class,()->controller.read(name));
        when(access.allows("experiment","current","view")).thenReturn(true);
        assertEquals(0,controller.read(name).get("segments").size());
        db.update("insert into ab_report_segment select scope,run_id,1,'v1',1500,2500,'{}'::jsonb,'version' from ab_report_run");
        assertEquals("v1",controller.read(name).at("/segments/0/version").textValue());
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.recsys.platform.web.GlobalExceptionHandler()).build();
        mvc.perform(get("/api/console/report/experiment-context").param("name",name))
                .andExpect(status().isOk()).andExpect(jsonPath("$.segments[0].version").value("v1"));
        mvc.perform(get("/api/console/report/experiment-context").param("name",name,name))
                .andExpect(status().isBadRequest());
        Files.writeString(folder.resolve(name),"unrelated");
        assertEquals(409,assertThrows(PublicHttpException.class,()->controller.read(name)).getStatusCode().value());
    }
}
