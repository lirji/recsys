package com.recsys.console.business;

import static org.mockito.Mockito.*;

import com.recsys.console.system.*;
import com.recsys.console.user.*;
import com.recsys.recengine.*;
import com.recsys.user.persistence.mapper.UserProfileMapper;
import com.sun.net.httpserver.HttpServer;

import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.*;

/** 独占回环浏览器夹具。真实控制器和 PostgreSQL，权限用例单独验证。 */
public class Lab extends BusinessPostgresTest {
    public static void main(String[] args) throws Exception {
        PG.start();
        schema();
        var source=context.getBean(javax.sql.DataSource.class);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.FileSystemResource("scripts/console-business/operations.sql")).execute(source);

        var session = context.getBean(org.mybatis.spring.SqlSessionTemplate.class);
        var users = session.getMapper(UserProfileMapper.class);
        var profiles =
                session.getMapper(
                        com.recsys.console.persistence.mapper.primary.UserProfileMapper.class);

        when(grants.userAction(anyLong(), anyString())).thenReturn(true);
        var props = new SystemMetricsProperties();
        props.setEnabled(false);
        var mvc =
                MockMvcBuilders.standaloneSetup(
                                controller,
                                new OperationsController(db,grants,true),
                                new InterestCommands(users, db, grants, true),
                                new com.recsys.console.item.ItemController(
                                        new com.recsys.content.MybatisContentService(
                                                session.getMapper(
                                                        com.recsys.content.persistence.mapper
                                                                .ItemMapper.class))),
                                new UserInterestController(
                                        new com.recsys.recengine.user.InProcessUserGateway(
                                                new com.recsys.user.UserProfileService(users))),
                                new ConsoleUserPermissionsController(grants),
                                new DebugPreviewController(db, users, grants),
                                new UserProfileController(new UserProfileService(profiles, null)),
                                new SystemController(
                                        new SystemOverviewService(),
                                        new SystemHealthService(new SystemHealthProperties()),
                                        new SystemMetricsService(props),
                                        null))
                        .build();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    try {
                        var uri = x.getRequestURI();
                        if (!uri.getPath().startsWith("/api/")) {
                            x.sendResponseHeaders(404, -1);
                            return;
                        }
                        var builder =
                                MockMvcRequestBuilders.request(
                                        HttpMethod.valueOf(x.getRequestMethod()), uri);
                        var bytes = x.getRequestBody().readNBytes(4097);
                        if (bytes.length > 0)
                            builder.contentType("application/json").content(bytes);
                        var result =
                                tx.execute(
                                        t -> {
                                            try {
                                                var response =
                                                        mvc.perform(builder)
                                                                .andReturn()
                                                                .getResponse();
                                                if (response.getStatus() >= 400)
                                                    t.setRollbackOnly();
                                                return response;
                                            } catch (Exception e) {
                                                throw new RuntimeException(e);
                                            }
                                        });
                        System.out.println(uri.getPath() + " " + result.getStatus());
                        var body = result.getContentAsByteArray();
                        x.getResponseHeaders().set("Content-Type", "application/json");
                        x.sendResponseHeaders(result.getStatus(), body.length);
                        x.getResponseBody().write(body);
                    } catch (Exception e) {
                        e.printStackTrace();
                        x.sendResponseHeaders(500, 0);
                    } finally {
                        x.close();
                    }
                });
        Runtime.getRuntime()
                .addShutdownHook(
                        new Thread(
                                () -> {
                                    server.stop(0);
                                    close();
                                    PG.stop();
                                }));
        server.start();
        java.nio.file.Files.writeString(
                java.nio.file.Path.of(args[0]), Integer.toString(server.getAddress().getPort()));
    }
}
