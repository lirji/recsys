package com.recsys.advertiser.catalog;

import com.fasterxml.jackson.databind.*;
import com.lrj.authz.protocol.AuthzEngine;
import com.lrj.authz.sdk.RemoteAuthzEngine;
import com.recsys.advertiser.authz.AdvertiserAuthz;
import com.recsys.advertiser.pilot.FinanceController;
import com.recsys.advertiser.pilot.PilotAccess;
import com.recsys.advertiser.pilot.PilotCapabilitiesController;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.InternalToken;
import com.recsys.platform.security.InternalTokenAuthFilter;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.GlobalExceptionHandler;
import com.recsys.proto.pilot.PilotClient;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.testcontainers.containers.GenericContainer;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.recsys.advertiser.catalog.CatalogPhysicalTransactionTest.*;
import static org.assertj.core.api.Assertions.*;

/** 显式执行的真实SDK→权限服务→独占SpiceDB验收，不进入默认测试时伪装成跳过/PASS。 */
public final class CatalogRealAuthzAcceptance {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final HttpClient CLIENT=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static String authUrl,token;
    public static void main(String[] args) throws Exception {
        Path jar=Path.of(required("ACTIONS_AUTHZ_SERVER_JAR")),schema=Path.of(required("ACTIONS_AUTHZ_SCHEMA"));
        if(!Files.isRegularFile(jar) || !Files.isRegularFile(schema))throw new IllegalStateException("需要已核验的权限平台jar和schema");
        String scenario=System.getenv().getOrDefault("CATALOG_AUTHZ_SCENARIO","full");
        if(!Set.of("full","root-recovery","status-fanout","console-resources").contains(scenario))throw new IllegalArgumentException("未知权限验收范围");
        boolean rootOnly=scenario.equals("root-recovery");
        Path evidence=Path.of("target","catalog-authz-evidence-"+UUID.randomUUID());Files.createDirectories(evidence);
        String key=UUID.randomUUID().toString();token=UUID.randomUUID().toString();
        var spice=new GenericContainer<>(required("ACTIONS_SPICEDB_IMAGE")).withExposedPorts(8443)
                .withEnv("SPICEDB_GRPC_PRESHARED_KEY",key).withCommand("serve","--http-enabled","--http-addr=:8443","--dispatch-cluster-enabled=false");
        Process server=null;com.sun.net.httpserver.HttpServer proxy=null;ExecutorService proxyWorkers=null;CatalogApplicationTest app=null;boolean fixtureStarted=false;
        try {
            spice.start();String spiceUrl="http://"+spice.getHost()+":"+spice.getMappedPort(8443);
            String definitions=Files.readString(schema)+(scenario.equals("console-resources")
                    ? "\n"+Files.readString(Path.of("src/test/resources/console-resources.zed")) : "");
            until(()->send(spiceUrl,"/v1/schema/write",Map.of("schema",definitions),key).statusCode()==200,30);
            int port;try(var socket=new java.net.ServerSocket(0,1,InetAddress.getLoopbackAddress())){port=socket.getLocalPort();}
            var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-jar",jar.toString(),"--server.address=127.0.0.1","--server.port="+port);
            builder.environment().putAll(Map.of("SPICEDB_HTTP",spiceUrl,"SPICEDB_KEY",key,"AUTHZ_SERVER_SECURITY_ENABLED","true","AUTHZ_SERVER_TOKEN",token));
            server=builder.redirectErrorStream(true).redirectOutput(evidence.resolve("authz-server.log").toFile()).start();authUrl="http://127.0.0.1:"+port;
            until(()->send(authUrl,"/actuator/health",null,null).statusCode()==200,40);
            if (scenario.equals("console-resources")) {
                verifyConsoleResources();
                verifyPilotOwners(server);
                Files.writeString(evidence.resolve("result.json"),JSON.writeValueAsString(Map.of(
                        "status","PASS","scenario",scenario,"pilotOwnerIsolation",true,"sharedEnvironment",false)));
                return;
            }
            relations(List.of(relation("platform","recsys","admin","user","creator","TOUCH"),relation("platform","recsys","admin","user","other-admin","TOUCH"),
                    relation("platform","recsys","operator","user","reviewer","TOUCH"),relation("advertiser","1","platform","platform","recsys","TOUCH"),
                    relation("advertiser","1","owner","user","owner","TOUCH"),relation("advertiser","1","member","user","editor","TOUCH")));
            AtomicBoolean dropRelationships=new AtomicBoolean(false);
            // 业务 SDK 可能先于代理上游返回超时。只有真实关系写入得到 200，代理才发出丢响应信号。
            CountDownLatch lost=new CountDownLatch(1);
            proxy=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),10);proxyWorkers=Executors.newFixedThreadPool(2);proxy.setExecutor(proxyWorkers);
            proxy.createContext("/",exchange->{
                try {
                    var request=HttpRequest.newBuilder(URI.create(authUrl+exchange.getRequestURI())).timeout(Duration.ofSeconds(5)).header("Content-Type","application/json")
                            .header("Authorization","Bearer "+token).method(exchange.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes())).build();
                    var response=CLIENT.send(request,HttpResponse.BodyHandlers.ofByteArray());
                    if(exchange.getRequestURI().getPath().equals("/v1/relationships") && dropRelationships.get() && response.statusCode()==200){lost.countDown();return;}
                    exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(response.statusCode(),response.body().length);exchange.getResponseBody().write(response.body());
                }catch(Exception error){/* 此代理只制造真实响应丢失，不伪造成功或权限结果。 */}
                finally{exchange.close();}
            });proxy.start();
            ZERO.start();ONE.start();KAFKA.start();CatalogInitializationTest.REDIS.start();
            CatalogApplicationTest.startFixture();fixtureStarted=true;app=new CatalogApplicationTest();app.directory=evidence;app.prepare();
            var runtime=app.start("http-a",false,false,true,true,Map.of("RECSYS_AUTHZ_MODE","enforce","AUTHZ_SERVER_URL","http://127.0.0.1:"+proxy.getAddress().getPort(),"AUTHZ_CLIENT_TOKEN",token));
            if(scenario.equals("status-fanout")) {
                String body="{\"status\":\"paused\"}";UUID id=UUID.randomUUID();
                assertThat(app.call(runtime,"PUT","/api/advertiser/1",body,"editor","ADVERTISER",id).statusCode()).isEqualTo(403);
                assertThat(app.call(runtime,"PUT","/api/advertiser/1",body,"stranger","ADMIN",id).statusCode()).isEqualTo(403);
                assertThat(app.fixture.local.command(CatalogProtocol.CommandKey.advertiser(SOURCE,1,id))).isNull();
                assertThat(app.call(runtime,"PUT","/api/advertiser/1",body,"owner","ADVERTISER",id).statusCode()).isEqualTo(503);
                var current=app;until(()->current.call(runtime,"PUT","/api/advertiser/1",body,"owner","ADVERTISER",id).statusCode()==200,20);
                assertThat(app.fixture.business.root(1).status()).isEqualTo("paused");
                var original=app.call(runtime,"PUT","/api/advertiser/1",body,"owner","ADVERTISER",id);
                assertThat(JSON.readTree(original.body())).isEqualTo(JSON.readTree(app.fixture.local.command(CatalogProtocol.CommandKey.advertiser(SOURCE,1,id)).resultBytes()));
                assertThat(app.call(runtime,"GET","/api/advertiser/1/catalog-commands/"+id,null,"stranger","ADMIN",null).statusCode()).isEqualTo(403);
                assertThat(app.call(runtime,"PUT","/api/advertiser/1","{\"status\":\"active\"}","editor","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(403);
                Files.writeString(evidence.resolve("result.json"),JSON.writeValueAsString(Map.of("status","PASS","scenario",scenario,"scope","real SDK/auth-platform/isolated SpiceDB and status HTTP manage policy","sharedEnvironment",false)));
                System.out.println("PASS: real status fanout manage authorization; evidence="+evidence);return;
            }
            if(!rootOnly) {
            assertThat(app.call(runtime,"PUT","/api/advertiser/ad/102","{\"title\":\"真实edit\"}","editor","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(200);
            assertThat(app.call(runtime,"PUT","/api/advertiser/ad/102","{\"title\":\"不允许view代edit\"}","reviewer","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(403);
            assertThat(app.call(runtime,"PUT","/api/advertiser/1","{\"name\":\"不允许edit代manage\"}","editor","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(403);
            assertThat(app.call(runtime,"PUT","/api/advertiser/ad/102","{\"title\":\"不能仅靠ADMIN\"}","stranger","ADMIN",UUID.randomUUID()).statusCode()).isEqualTo(403);
            assertThat(app.call(runtime,"POST","/api/advertiser/ad/102/submit-review",null,"owner","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(200);
            String queue="/api/advertiser/review-queue?owner=1&ad=102";
            assertThat(app.call(runtime,"GET",queue,null,"owner","ADVERTISER",null).statusCode()).isEqualTo(403);
            assertThat(app.call(runtime,"GET",queue.replace("owner=1","owner=2"),null,"reviewer","ADVERTISER",null).statusCode()).isEqualTo(403);
            var pending=app.call(runtime,"GET",queue,null,"reviewer","ADVERTISER",null);
            assertThat(pending.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(pending.body()).at("/items/0/version").asText()).isEqualTo("3");
            var reviewId=UUID.randomUUID();
            var reviewPath="/api/advertiser/ad/102/review?expectedVersion=3&decision=approve";
            assertThat(app.call(runtime,"POST",reviewPath,null,"reviewer","ADVERTISER",reviewId).statusCode()).isEqualTo(200);
            assertThat(app.call(runtime,"GET","/api/advertiser/1/catalog-commands/"+reviewId,null,"reviewer","ADVERTISER",null).statusCode()).isEqualTo(200);
            var approved=app.call(runtime,"GET",queue,null,"reviewer","ADVERTISER",null);
            assertThat(JSON.readTree(approved.body()).at("/items/0/history/0/decision").asText()).isEqualTo("approve");
            assertThat(app.call(runtime,"PUT","/api/advertiser/1","{\"name\":\"真实manage\",\"dailyBudget\":20}","owner","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(200);
            }
            // 确认 SDK、双库和开户权限均可读取，避免把冷启动的 503 当成丢回执。
            var readyApp = app;
            until(() -> readyApp.call(runtime, "GET", "/api/advertiser/catalog-commands",
                    null, "creator", "ADMIN", null).statusCode() == 200, 20);
            var initial = app.call(runtime, "GET", "/api/advertiser/catalog-commands",
                    null, "creator", "ADMIN", null);
            assertThat(JSON.readTree(initial.body()).required("items").size()).isZero();
            UUID create=UUID.randomUUID();String body="{\"name\":\"原actor开户\",\"dailyBudget\":10}";dropRelationships.set(true);
            var unknown=app.call(runtime,"POST","/api/advertiser",body,"creator","ADMIN",create);assertThat(unknown.statusCode()).isEqualTo(503);
            assertThat(lost.await(5,TimeUnit.SECONDS)).as("权限平台关系提交后丢响应").isTrue();
            var command=app.fixture.local.command(CatalogProtocol.CommandKey.root(SOURCE,create));assertThat(command.phase()).isEqualTo("AUTHZ");assertThat(command.actor()).isEqualTo("creator");
            assertThat(app.call(runtime,"POST","/api/advertiser",body,"other-admin","ADMIN",create).statusCode()).isEqualTo(409);
            assertThat(app.call(runtime,"GET","/api/advertiser/catalog-commands/"+create,null,"creator","ADMIN",null).statusCode()).isEqualTo(200);
            assertThat(app.call(runtime,"GET","/api/advertiser/catalog-commands/"+create,null,"other-admin","ADMIN",null).statusCode()).isEqualTo(404);
            var list=app.call(runtime,"GET","/api/advertiser/catalog-commands?state=PENDING",null,"creator","ADMIN",null);
            assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
            assertThat(list.body()).contains(create.toString()).doesNotContain("原actor开户","request_bytes","creator");
            assertThat(app.call(runtime,"GET","/api/advertiser/catalog-commands",null,"other-admin","ADMIN",null).body()).doesNotContain(create.toString());
            dropRelationships.set(false);Thread.sleep(1300);
            var resumed=app.call(runtime,"POST","/api/advertiser",body,"creator","ADMIN",create);assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(200);
            long owner=JSON.readTree(resumed.body()).get("advertiserId").longValue();assertThat(owner).isEqualTo(command.advertiserId());
            relations(List.of(relation("platform","recsys","admin","user","creator","DELETE")));
            assertThat(fullCheck("creator","manage","advertiser",Long.toString(owner))).isTrue();
            assertThat(app.call(runtime,"PUT","/api/advertiser/"+owner,"{\"name\":\"原actor仍是owner\"}","creator","ADVERTISER",UUID.randomUUID(),owner).statusCode()).isEqualTo(200);
            if(!rootOnly) {
            UUID delete=UUID.randomUUID();assertThat(app.call(runtime,"DELETE","/api/advertiser/ad/102",null,"owner","ADVERTISER",delete).statusCode()).isEqualTo(200);
            relations(List.of(relation("advertiser","1","owner","user","owner","DELETE")));
            assertThat(fullCheck("owner","edit","advertiser","1")).isFalse();
            // 删除归属后首次重查也必须立即拒绝。
            assertThat(app.call(runtime,"GET","/api/advertiser/1/catalog-commands",null,"owner","ADVERTISER",null).statusCode()).isEqualTo(403);
            var currentApp=app;until(()->currentApp.call(runtime,"DELETE","/api/advertiser/ad/102",null,"owner","ADVERTISER",delete).statusCode()==403,20);
            server.destroy();assertThat(server.waitFor(10,TimeUnit.SECONDS)).isTrue();
            assertThat(app.call(runtime,"PUT","/api/advertiser/1","{\"name\":\"依赖停机拒绝\"}","editor","ADVERTISER",UUID.randomUUID()).statusCode()).isEqualTo(503);
            }
            Files.writeString(evidence.resolve("result.json"),JSON.writeValueAsString(Map.of("status","PASS","scenario",scenario,"scope","real SDK/auth-platform/isolated SpiceDB and product HTTP","relationshipResponseLoss",true,"sharedEnvironment",false)));
            System.out.println("PASS: real catalog authz, original actor/root identity and relationship response loss; evidence="+evidence);
        } finally {
            if(app!=null)app.stopChildren();if(fixtureStarted)CatalogApplicationTest.closeFixture();
            if(proxy!=null)proxy.stop(0);if(proxyWorkers!=null)proxyWorkers.shutdownNow();
            if(server!=null && server.isAlive()){server.destroy();if(!server.waitFor(10,TimeUnit.SECONDS)){server.destroyForcibly();server.waitFor(10,TimeUnit.SECONDS);}}
            for(var container:List.of(ZERO,ONE,KAFKA,CatalogInitializationTest.REDIS,spice))if(container.isRunning())container.stop();
        }
    }
    /** 使用部署范围前缀和真实资源格式，核对逐权限强一致读、跨主体、跨范围与撤权。 */
    private static void verifyConsoleResources() throws Exception {
        var resources=new java.util.LinkedHashMap<>(Map.of("observation","traces","metric","recommendation-p95","report","ab-report-day.csv",
                "trace_resource","engine/r1","incident","service:gateway","experiment","current","experience","build.1",
                "pipeline","RELEASE_AUDIT","ad_operations","7","registry","models"));
        resources.put("console_operation","strategies/home");
        resources.put("console_user","7");
        resources.put("console_business","items");
        for (var entry:resources.entrySet()) {
            String type=entry.getKey(), id=ResourceAccess.objectId("test",entry.getValue());
            var permissions=switch(type) {
                case "console_operation" -> List.of("view","publish");
                case "console_business" -> List.of("view","manage");
                case "console_user" -> List.of("view","diagnose","override","deliver","auction","edit_interests","report");
                case "incident" -> List.of("view","logs","log_trace","claim","transfer","resolve");
                case "experience" -> List.of("view","send");
                case "experiment" -> List.of("view","apply","clear","rollback");
                case "ad_operations" -> List.of("campaign_view","campaign_edit","simulation_view","simulation_run",
                        "conversion_view","finance_read","finance_make","finance_review");
                case "registry" -> List.of("view","validate","approve","promote","rollback","retire");
                case "pipeline" -> List.of("view","validate","run","resume","cancel");
                default -> List.of("view");
            };
            for (String permission:permissions) {
                String grant="grant_"+permission;
                relations(List.of(relation(type,id,grant,"user","actor","TOUCH")));
                assertThat(fullCheck("actor",permission,type,id)).isTrue();
                assertThat(fullCheck("other",permission,type,id)).isFalse();
                assertThat(fullCheck("actor",permission,type,ResourceAccess.objectId("elsewhere",entry.getValue()))).isFalse();
                for (String other:permissions) if (!other.equals(permission))
                    assertThat(fullCheck("actor",other,type,id)).isFalse();
                relations(List.of(relation(type,id,grant,"user","actor","DELETE")));
                assertThat(fullCheck("actor",permission,type,id)).isFalse();
            }
        }
    }

    /** 从签名身份到真实 SDK、独占权限服务和 SpiceDB。账本只作为禁止调用的边界。 */
    private static void verifyPilotOwners(Process server) throws Exception {
        var auth = new AuthProperties();
        auth.setInternalSecret(UUID.randomUUID().toString());
        var beans = new StaticListableBeanFactory();
        beans.addBean("engine", new RemoteAuthzEngine(authUrl, token, Duration.ofSeconds(1), Duration.ofSeconds(3)));
        var guard = new AdvertiserAuthz("enforce", beans.getBeanProvider(AuthzEngine.class));
        var access = new PilotAccess(auth, guard, "test");
        var ledger = mock(PilotClient.class);
        var mvc = MockMvcBuilders.standaloneSetup(new PilotCapabilitiesController(access, false, false, false, true),
                        new FinanceController(ledger, access))
                .addFilters(new InternalTokenAuthFilter(auth))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String owner = UUID.randomUUID().toString(), other = UUID.randomUUID().toString();
        String seven = ResourceAccess.objectId("test", "7"), eight = ResourceAccess.objectId("test", "8");
        String page = "/api/advertiser/7/operation-access";
        String command = "/api/advertiser/7/finance/commands/" + UUID.randomUUID();
        String body = """
                {"action":"TOP_UP","accountId":"7","expectedVersion":"0","amount":"10.00","currency":"CNY","reasonCode":"LAB"}
                """;
        // 同一主体对 7 有归属，对 8 仅有动作。另一主体只有其他部署的动作，即使是管理员也不放行。
        relations(List.of(relation("advertiser","7","owner","user",owner,"TOUCH"),
                relation("advertiser","7","member","user",other,"TOUCH"),
                relation("advertiser","8","owner","user",other,"TOUCH"),
                relation("ad_operations",seven,"grant_finance_read","user",owner,"TOUCH"),
                relation("ad_operations",seven,"grant_finance_make","user",owner,"TOUCH"),
                relation("ad_operations",eight,"grant_finance_read","user",owner,"TOUCH"),
                relation("ad_operations",ResourceAccess.objectId("elsewhere","7"),"grant_finance_read","user",other,"TOUCH")));
        // 无签名的直连和同一主体的普通用户身份均不应获得管理权限。
        SecurityContextHolder.clearContext();
        mvc.perform(get(page)).andExpect(status().isUnauthorized());
        signed(mvc, auth, owner, "USER", get(page)).andExpect(status().isForbidden());
        signed(mvc, auth, owner, "ADVERTISER", get(page)).andExpect(status().isOk())
                .andExpect(jsonPath("$.financeMake").value(true)).andExpect(jsonPath("$.financeReview").value(false));
        signed(mvc, auth, owner, "ADVERTISER", get("/api/advertiser/8/operation-access")).andExpect(status().isForbidden());
        signed(mvc, auth, other, "ADMIN", get(page)).andExpect(status().isForbidden());
        signed(mvc, auth, other, "ADMIN", get("/api/advertiser/8/finance/accounts/8")).andExpect(status().isForbidden());

        // 查看后立即撤销动作，再恢复动作并撤销归属。两种拒绝都必须在账本调用之前发生。
        relations(List.of(relation("ad_operations",seven,"grant_finance_make","user",owner,"DELETE")));
        signed(mvc, auth, owner, "ADVERTISER", get(page)).andExpect(status().isOk())
                .andExpect(jsonPath("$.financeMake").value(false));
        signed(mvc, auth, owner, "ADVERTISER", put(command).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        relations(List.of(relation("ad_operations",seven,"grant_finance_make","user",owner,"TOUCH"),
                relation("advertiser","7","owner","user",owner,"DELETE")));
        signed(mvc, auth, owner, "ADVERTISER", put(command).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        signed(mvc, auth, owner, "ADVERTISER", get("/api/advertiser/7/finance/accounts/7")).andExpect(status().isForbidden());
        relations(List.of(relation("advertiser","7","owner","user",owner,"TOUCH")));
        signed(mvc, auth, owner, "ADVERTISER", get(page)).andExpect(status().isOk())
                .andExpect(jsonPath("$.financeMake").value(true));
        server.destroy();
        assertThat(server.waitFor(10, TimeUnit.SECONDS)).isTrue();
        signed(mvc, auth, owner, "ADVERTISER", put(command).contentType("application/json").content(body))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(ledger);
    }

    /** 独立 MockMvc 请求显式清理线程身份，防止前次请求的授权污染后续断言。 */
    private static ResultActions signed(MockMvc mvc, AuthProperties auth, String actor, String role,
                                        MockHttpServletRequestBuilder request) throws Exception {
        String signed = InternalToken.mint(actor, role, "edge", 120, Instant.now().getEpochSecond(), auth.getInternalSecret());
        SecurityContextHolder.clearContext();
        try {
            return mvc.perform(request.header(auth.getInternalHeader(), signed));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static Map<String,Object> relation(String type,String id,String name,String subjectType,String subject,String operation) {
        return Map.of("operation",operation,"resource",Map.of("type",type,"id",id),"relation",name,"subject",Map.of("type",subjectType,"id",subject));
    }
    private static void relations(List<Map<String,Object>> updates) throws Exception {assertThat(send(authUrl,"/v1/relationships",Map.of("updates",updates),token).statusCode()).isEqualTo(200);}
    private static boolean fullCheck(String subject,String permission,String type,String id) throws Exception {
        var response=send(authUrl,"/v1/check",Map.of("subject",Map.of("type","user","id",subject),"resource",Map.of("type",type,"id",id),"permission",permission,"consistency",Map.of("mode","full")),token);
        assertThat(response.statusCode()).isEqualTo(200);return JSON.readTree(response.body()).get("allowed").booleanValue();
    }
    private static HttpResponse<String> send(String base,String path,Object body,String key) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(5)).header("Content-Type","application/json");
        if(key!=null)builder.header("Authorization","Bearer "+key);
        return CLIENT.send(body==null?builder.GET().build():builder.POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    private interface Probe{boolean ready() throws Exception;}
    private static void until(Probe probe,int seconds) throws Exception {long deadline=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();while(System.nanoTime()<deadline){try{if(probe.ready())return;}catch(Exception pending){}Thread.sleep(100);}throw new IllegalStateException("独占权限依赖启动超时");}
    private static String required(String name){String value=System.getenv(name);if(value==null || value.isBlank())throw new IllegalArgumentException("缺少隔离验收输入："+name);return value;}
}
