package com.recsys.console.jobs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.console.observation.IncidentLab;
import com.recsys.console.persistence.config.ConsolePersistenceConfiguration;
import com.recsys.console.persistence.mapper.primary.ObservationMapper;
import com.recsys.console.persistence.mapper.primary.ReportMapper;
import com.recsys.console.report.*;
import com.recsys.console.registry.*;
import com.recsys.console.persistence.mapper.primary.ModelRegistryMapper;
import com.sun.net.httpserver.HttpServer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.UUID;
import static org.mockito.Mockito.*;

/** 回环联调使用一次性容器、模拟值班身份和真实投影账号。只允许固定接口，首次认领提交后丢弃响应。 */
public class Lab extends JobConsolePostgresTest {
    public static void main(String[] args) throws Exception {
        PG.start();
        REDIS.start();
        start();
        var lab = new Lab();
        lab.seed();
        var dir = Path.of(args[0]);
        var dbSource = db.getDataSource();
        db.execute(Files.readString(Path.of("src/main/resources/db/observation/V001__observation.sql")));
        db.execute(Files.readString(Path.of("../scripts/console-quality/seed.sql")));
        var context = new AnnotationConfigApplicationContext();
        context.getBeanFactory().registerSingleton("dataSource",dbSource);
        context.register(ConsolePersistenceConfiguration.class);
        context.refresh();
        var redis = new StringRedisTemplate(cache);
        when(lab.access.allows(eq("incident"),eq("data-quality"),anyString())).thenReturn(true);
        db.execute(Files.readString(Path.of("src/main/resources/db/registry/V001__registry.sql")));
        var registry = new ModelRegistryController(context.getBean(ModelRegistryMapper.class),lab.access,
                new DataSourceTransactionManager(dbSource),false);
        RegistryLab.seed(db,registry);
        var api = MockMvcBuilders.standaloneSetup(
                registry,
                new JobConsoleController(store,lab.access,redis,false),
                new ReportController(new ReportService(dir.toString(),context.getBean(ReportMapper.class),new ObjectMapper())),
                IncidentLab.controller(context.getBean(ObservationMapper.class),redis,lab.access,new DataSourceTransactionManager(dbSource)))
                .build();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/console/",x -> {
            try (x) {
                var uri=x.getRequestURI();
                String method=x.getRequestMethod();
                var request=MockMvcRequestBuilders.request(HttpMethod.valueOf(method),uri);
                if (method.equals("POST") && uri.getPath().equals("/api/console/incidents/quality-1/actions")) {
                    request.contentType("application/json").content(x.getRequestBody().readNBytes(4097));
                } else if (!method.equals("GET")) {
                    x.sendResponseHeaders(403,-1);
                    return;
                }
                var response=api.perform(request).andReturn().getResponse();
                System.out.println(method+" "+uri.getPath()+" "+response.getStatus());
                if (method.equals("POST")) return;
                var body=response.getContentAsByteArray();
                x.getResponseHeaders().set("Content-Type","application/json");
                x.sendResponseHeaders(response.getStatus(),body.length);
                x.getResponseBody().write(body);
            } catch (Exception failure) {
                failure.printStackTrace();
            }
        });
        server.start();
        try {
            Files.writeString(dir.resolve("port"),Integer.toString(server.getAddress().getPort()));
            for(int i=0;i<240 && !Files.exists(dir.resolve("done"));i++) Thread.sleep(500);
            var id = db.queryForObject("SELECT command_id FROM obs_command WHERE state='COMPLETED'",UUID.class);
            int transitions=db.queryForObject("SELECT count(*) FROM obs_timeline WHERE command_id=? AND action='CLAIM'",Integer.class,id);
            if (transitions!=1 || db.queryForObject("SELECT count(*) FROM jobs_api_v1.job_command",Integer.class)!=0)
                throw new AssertionError("处置与作业写入次数不符");
            System.out.println("CLAIM "+id+" transitions=1 job_commands=0");
        } finally {
            server.stop(0);
            context.close();
            close();
            PG.stop();
            REDIS.stop();
        }
    }
}
