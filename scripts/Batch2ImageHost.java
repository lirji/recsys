package com.recsys.recengine.personal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.security.*;
import com.recsys.platform.web.*;
import com.recsys.recall.SyntheticPosterIndex;
import com.recsys.user.PreferenceService;
import com.recsys.user.persistence.mapper.PreferenceMapper;
import com.recsys.gateway.security.ConsoleWriteFilter;
import com.recsys.gateway.web.GatewayErrorResponses;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** 仅接受本轮回环控制请求。测试夹具向实际控制器提供本机生成的获准色彩图案。 */
public final class Batch2ImageHost {
    static final ObjectMapper JSON=new ObjectMapper();
    static final String ROUTE="/api/me/images/";
    final HikariDataSource ds=new HikariDataSource();
    final SimpleMeterRegistry metrics=new SimpleMeterRegistry();
    final JdbcTemplate db;
    final SharedImageCommands shared;
    final SyntheticPosterIndex index;
    final String scope;
    final PersonalIdentity actor;
    final Path root;
    final String pin;
    ImageQueryService images;
    PersonalSearchService search;
    MockMvc mvc;
    PreferenceService users;
    PersonalDeliveryStore store;
    Batch2SearchHost fixture;
    LettuceConnectionFactory redis;
    final Map<UUID,UUID> refs=new ConcurrentHashMap<>();

    Batch2ImageHost(Path root,boolean seed,boolean recovery) throws Exception {
        this.root=root;
        var inputs=JSON.readTree(root.resolve("image.json").toFile());
        scope=inputs.get("scope").asText();
        pin=inputs.get("pin").asText();
        String data=inputs.get("dataset").asText();
        actor=PersonalIdentity.fromClaims(scope,"issuer","org","a","client",null);
        index=SyntheticPosterIndex.load(root.resolve("posters.json"),pin,scope,data,System.currentTimeMillis());
        String port=System.getenv("PGPORT"), database=System.getenv("PGDATABASE");
        if(!"127.0.0.1".equals(System.getenv("PGHOST")) || !port.matches("[0-9]{1,5}") ||
                !database.matches("[a-zA-Z0-9_-]{1,63}")) throw new IllegalArgumentException();
        ds.setJdbcUrl("jdbc:postgresql://127.0.0.1:"+port+"/"+database+"?connectTimeout=2&socketTimeout=4");
        ds.setUsername(System.getenv("PGUSER"));
        ds.setPassword(System.getenv("PGPASSWORD"));
        ds.setMaximumPoolSize(6);
        ds.setConnectionTimeout(2500);
        db=new JdbcTemplate(ds);
        if(seed) db.execute(new ClassPathResource("db/personal-images/V001__temporary.sql")
            .getContentAsString(StandardCharsets.UTF_8));
        var sql=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/*/primary/**/*.xml"));
        shared=new SharedImageCommands(sql,scope);
        if(recovery) return;
        fixture=new Batch2SearchHost(root,seed);
        if(seed) {
            fixture.preparePool(sql);
            fixture.personalSetup();
        } else {
            db.query("SELECT item_id,title,category FROM item",(org.springframework.jdbc.core.RowCallbackHandler)rs->{
                long id=rs.getLong(1);
                fixture.titles.put(id,new com.recsys.content.Item(id,rs.getString(2),rs.getString(3),List.of(),"",1));
            });
        }
        redis=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("REDIS_PORT")));
        redis.afterPropertiesSet();
        users=new PreferenceService(sql.getMapper(PreferenceMapper.class),ds,scope,true);
        store=new PersonalDeliveryStore(sql);
        search=new PersonalSearchService(sql,store,users,fixture::lookup,
                new StringRedisTemplate(redis),metrics,null,scope,"g1",data,"db",false,true,false,false,.64,false,"","");
        int ttl=inputs.get("ttl").asInt();
        images=inputs.get("shared").asBoolean()?new ImageQueryService(search,index,ttl,shared):
                new ImageQueryService(search,index,ttl,System::currentTimeMillis);
        images.start();
        var auth=new AuthProperties();
        auth.setInternalSecret(UUID.randomUUID().toString());
        mvc=MockMvcBuilders.standaloneSetup(new PersonalImageController(new PersonalAccess(auth,scope),images))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    void close() throws Exception {
        if(images!=null) images.close();
        if(search!=null) search.close();
        if(redis!=null) redis.destroy();
        metrics.close();
        ds.close();
    }

    long now() {
        return db.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint",Long.class);
    }

    Map<String,Object> state(UUID id) {
        return db.queryForMap("""
            SELECT count(*) AS commands, count(*) FILTER(WHERE state='READY') AS active,
              coalesce(max(state),'ABSENT') AS state,coalesce(max(expires_ms),0) AS expires,
              count(*) FILTER(WHERE pattern_hash<>'' OR pin<>'') AS retained
              FROM personal_image_command WHERE scope=? AND command_id=?
            """,scope,id);
    }

    byte[] sample(int slot) {
        return Base64.getDecoder().decode(index.examples().get(slot).data());
    }

    String hash(int slot) {
        return index.checkedDigest(index.examples().get(slot).mediaType(),sample(slot));
    }

    /** 13 的站点重放只对新恢复的镜像操作；已撤销记录不能因重试旧命令重新激活。 */
    void recovery(String stage,UUID deleted,UUID revoked) throws Exception {
        if("seed".equals(stage)) {
            shared.store(actor,deleted,pin,hash(0),120000,index.expiresAt());
            shared.store(actor,revoked,pin,hash(1),120000,index.expiresAt());
        }
        var out=new LinkedHashMap<String,Object>();
        if("delta".equals(stage) || "replay".equals(stage)) {
            shared.store(actor,deleted,null,null,0,0);
            out.put("deleteMs",now());
            shared.revoke(actor);
            out.put("revokeMs",now());
        }
        if("read".equals(stage)) {
            for(var id:List.of(deleted,revoked)) {
                var view=shared.store(actor,id,pin,hash(id.equals(deleted)?0:1),120000,index.expiresAt());
                if(!"DELETED".equals(view.state()) || view.imageRef()!=null) throw new IllegalStateException();
            }
        }
        out.put("deleted",state(deleted));
        out.put("revoked",state(revoked));
        System.out.println("STATE "+JSON.writeValueAsString(out));
    }

    /** 回查只给控制器传入原命令号。可用引用不写磁盘，不跨主体传递。 */
    Map<String,Object> request(String op,UUID id,int slot) throws Exception {
        var response=new LinkedHashMap<String,Object>();
        response.put("pid",ProcessHandle.current().pid());
        response.put("atMs",System.currentTimeMillis());
        if("state".equals(op)) {
            // 解除拒连后，连接池可能仍在重连。仅报告只读观察暂不可用，不重试业务操作。
            try {
                response.putAll(state(id));
                response.put("dbMs",now());
            } catch (org.springframework.jdbc.CannotGetJdbcConnectionException reconnecting) {
                response.put("state","RECONNECTING");
            }
            return response;
        }
        if(Set.of("limits","quota").contains(op)) {
            // 每个名额都归属有效测试主体，异步清理不会把未绑定主体误作已撤权业务。
            for(int i=0;i<23;i++) {
                var p=principal(i);
                db.update("INSERT INTO app_user(user_id) VALUES(?)",i+2);
                db.update("""
                    INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,write_rules,
                        measure,valid_until,soft_ttl_seconds,block_ttl_seconds,soft_permille)
                    VALUES('test',?,?,?,'lab',true,true,true,now()+interval '1 hour',3600,0,500)
                    """,p.subject(),p.source(),i+2);
            }
            return "limits".equals(op)?limits():quota();
        }
        var identity="foreign".equals(op)?PersonalIdentity.fromClaims(scope,"issuer","org","b","client",null):actor;
        var token=UsernamePasswordAuthenticationToken.authenticated(identity.subject(),null,
                List.of(new SimpleGrantedAuthority("ROLE_PERSONAL")));
        token.setDetails(identity.scene());
        SecurityContextHolder.getContext().setAuthentication(token);
        try {
            switch(op) {
                case "upload","read","delete","tamper" -> {
                    var req=switch(op) {
                        case "read" -> get(ROUTE+id);
                        case "delete" -> delete(ROUTE+id);
                        default -> {
                            byte[] bytes=sample(slot);
                            if("tamper".equals(op)) bytes[0]^=1;
                            yield put(ROUTE+id).contentType(index.examples().get(slot).mediaType()).content(bytes);
                        }
                    };
                    var res=mvc.perform(req).andReturn().getResponse();
                    response.put("code",res.getStatus());
                    if(res.getStatus()==200) {
                        var parsed=JSON.readTree(res.getContentAsByteArray());
                        response.put("state",parsed.path("state").asText());
                        response.put("expires",parsed.path("expiresAt").asLong());
                        response.put("cache",res.getHeader("Cache-Control"));
                        if(parsed.path("imageRef").isTextual()) refs.put(id,UUID.fromString(parsed.path("imageRef").asText()));
                    }
                }
                case "foreign","wrong" -> shared.read(identity,id,"wrong".equals(op)?"0".repeat(64):pin);
                case "pure","mixed","text","late" -> {
                    var visual="text".equals(op)?null:images.resolve(actor,Objects.requireNonNull(refs.get(id)));
                    var ranking=new PersonalRanking(users.read(actor),ids->store.permitted(actor,ids));
                    var result=search.search(actor,"pure".equals(op)?null:"海上",4,"sandbox",ranking,visual);
                    if("late".equals(op)) images.remove(actor,id);
                    search.confirm(actor,result);
                    response.put("ids",result.result().response().items().stream().map(x->x.itemId()).toList());
                    response.put("routes",List.of(result.lexical(),result.image()));
                    response.put("code",200);
                }
                case "revoke" -> response.put("changed",db.update(
                        "UPDATE personal_delivery_v1.policy SET active=false,revoked=true WHERE active"));
                case "grant" -> { fixture.renewPolicy(); response.put("changed",db.queryForObject(
                        "SELECT count(*) FROM personal_delivery_v1.policy WHERE active",Integer.class)); }
                case "during" -> {
                    var body=new ByteArrayInputStream(sample(slot)) {
                        @Override public byte[] readNBytes(int n) throws IOException {
                            db.update("UPDATE personal_delivery_v1.policy SET active=false,revoked=true");
                            return super.readNBytes(n);
                        }
                    };
                    images.put(actor,id,index.examples().get(slot).mediaType(),sample(slot).length,body);
                }
                default -> throw new IllegalArgumentException();
            }
        } catch(PublicHttpException refused) {
            response.put("code",refused.getStatusCode().value());
        } catch(org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException down) {
            response.put("dbError",down.getClass().getSimpleName());
        } finally { SecurityContextHolder.clearContext(); }
        return response;
    }

    void serve() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),4);
        var workers=Executors.newFixedThreadPool(3);
        server.setExecutor(workers);
        server.createContext("/exercise",exchange->{
            try(exchange) {
                if(!"POST".equals(exchange.getRequestMethod()) ||
                        !System.getenv("CONTROL").equals(exchange.getRequestHeaders().getFirst("X-Run"))) {
                    exchange.sendResponseHeaders(403,-1);
                    return;
                }
                try {
                    var raw=JSON.readTree(exchange.getRequestBody().readNBytes(1024));
                    var result=request(raw.get("op").asText(),UUID.fromString(raw.get("id").asText()),raw.get("slot").asInt());
                    byte[] body=JSON.writeValueAsBytes(result);
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                } catch(Exception failure) {
                    failure.printStackTrace();
                    exchange.sendResponseHeaders(500,-1);
                }
            }
        });
        server.start();
        try {
            System.out.println("READY "+JSON.writeValueAsString(Map.of("port",server.getAddress().getPort(),
                "pid",ProcessHandle.current().pid(),"start",ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli(),
                "pin",index.version(),"samples",index.size())));
            System.out.flush();
            System.in.read();
        } finally { server.stop(0); workers.shutdownNow(); }
    }

    public static void main(String[] args) throws Exception {
        boolean recovery=args.length==4;
        var host=new Batch2ImageHost(Path.of(args[0]),"seed".equals(args[1]),recovery);
        try {
            if(recovery) host.recovery(args[1],UUID.fromString(args[2]),UUID.fromString(args[3]));
            else host.serve();
        } finally { host.close(); }
    }

    /** 网关使用真实过滤器。只有完整通过限额校验的块才可进入下游。 */
    List<Integer> gateway(int bytes,boolean chunked,String mode) {
        String path=ROUTE+UUID.randomUUID()+("query".equals(mode)?"?url=invalid":"");
        var req=MockServerHttpRequest.put(path);
        req.header("Content-Type",switch(mode) {
            case "multipart" -> "multipart/form-data";
            case "type" -> "text/plain";
            default -> "image/png";
        });
        if("compressed".equals(mode)) req.header("Content-Encoding","gzip");
        if("filename".equals(mode)) req.header("Content-Disposition","attachment; filename=sample");
        if(!chunked) req.contentLength(bytes);
        var f=org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance;
        var first=f.wrap(new byte[bytes/2]);
        var last=f.wrap(new byte[bytes-bytes/2]);
        var exchange=MockServerWebExchange.from(req.body(reactor.core.publisher.Flux.just(first,last)));
        var forwarded=new AtomicInteger();
        new ConsoleWriteFilter(false,0,true,new GatewayErrorResponses(JSON)).filter(exchange,x->
            x.getRequest().getBody().doOnNext(b->forwarded.addAndGet(b.readableByteCount())).then())
            .block(java.time.Duration.ofSeconds(3));
        var code=exchange.getResponse().getStatusCode();
        return List.of(code==null?200:code.value(),forwarded.get());
    }

    PersonalIdentity principal(int number) {
        return PersonalIdentity.fromClaims(scope,"issuer","org","limit-"+number,"client",null);
    }

    int store(PersonalIdentity p,UUID key,boolean delete) {
        try {
            shared.store(p,key,pin,delete?null:hash(0),120000,index.expiresAt());
            return 200;
        } catch(PublicHttpException failure) { return failure.getStatusCode().value(); }
    }

    List<Integer> compete(PersonalIdentity a,PersonalIdentity b) throws Exception {
        var barrier=new CyclicBarrier(2);
        try(var threads=Executors.newFixedThreadPool(2)) {
            var x=threads.submit(()->{barrier.await(3,TimeUnit.SECONDS); return store(a,UUID.randomUUID(),false);});
            var y=threads.submit(()->{barrier.await(3,TimeUnit.SECONDS); return store(b,UUID.randomUUID(),false);});
            return List.of(x.get(10,TimeUnit.SECONDS),y.get(10,TimeUnit.SECONDS));
        }
    }

    Map<String,Object> quota() throws Exception {
        // 一名主体 31 个删除先到命令，最后一条与并发写竞争，不清空表重试。
        var result=new LinkedHashMap<String,Object>();
        int successful=0;
        for(int i=0;i<31;i++) if(store(principal(0),UUID.randomUUID(),true)==200) successful++;
        result.put("perSubject",compete(principal(0),principal(0)));
        for(int p=1;p<16;p++) for(int n=0;n<(p==15?31:32);n++)
            if(store(principal(p),UUID.randomUUID(),true)==200) successful++;
        result.put("inserted",successful);
        result.put("scope",compete(principal(16),principal(17)));
        result.put("count",db.queryForObject("SELECT count(*) FROM personal_image_command",Integer.class));
        result.put("overflow",store(principal(18),UUID.randomUUID(),true));
        shared.revoke(principal(0));
        result.put("cleaned",db.queryForObject("SELECT count(*) FROM personal_image_command WHERE subject=? AND state='READY'",
                Integer.class,principal(0).subject()));
        return result;
    }

    Map<String,Object> limits() throws Exception {
        var result=new LinkedHashMap<String,Object>();
        var edge=new TreeMap<String,Object>();
        int max=192*1024;
        for(boolean chunked:List.of(false,true))
            for(int length:List.of(max-1,max,max+1))
                edge.put(length+"-"+chunked,gateway(length,chunked,"plain"));
        for(String name:List.of("query","compressed","filename","multipart","type"))
            edge.put(name,gateway(128,true,name));
        result.put("edge",edge);
        var durations=new ArrayList<Object>();
        for(int ttl:List.of(4,5,90,120,121)) {
            try(var limited=new ImageQueryService(search,index,ttl,System::currentTimeMillis)) {
                long before=System.currentTimeMillis();
                var value=limited.put(actor,UUID.randomUUID(),index.examples().getFirst().mediaType(),
                        sample(0).length,new ByteArrayInputStream(sample(0)));
                durations.add(List.of(ttl,before,value.expiresAt(),System.currentTimeMillis()));
            } catch(IllegalArgumentException invalid) { durations.add(List.of(ttl,invalid.getClass().getSimpleName())); }
        }
        result.put("ttl",durations);
        Thread.sleep(1050);
        var key=UUID.randomUUID();
        long start=System.nanoTime();
        var codes=new ArrayList<Object>();
        for(int i=0;i<4;i++) codes.add(request("upload",key,0).get("code"));
        result.put("rate",codes);
        result.put("elapsed",(System.nanoTime()-start)/1000000);
        Thread.sleep(1050);
        result.put("tamper",request("tamper",UUID.randomUUID(),0).get("code"));
        result.put("reset",request("upload",key,0).get("code"));
        result.put("subject",compete(actor,actor));
        int ok=0;
        for(int i=0;i<29;i++) if(store(principal(i/2),UUID.randomUUID(),false)==200) ok++;
        result.put("inserted",ok);
        result.put("scope",compete(principal(20),principal(21)));
        result.put("count",db.queryForObject("SELECT count(*) FROM personal_image_command WHERE state='READY'",Integer.class));
        var barrier=new CyclicBarrier(2);
        try(var threads=Executors.newFixedThreadPool(2)) {
            var drop=threads.submit(()->{barrier.await(); return store(actor,key,true);});
            var put=threads.submit(()->{barrier.await(); return store(principal(22),UUID.randomUUID(),false);});
            result.put("interleaved",List.of(drop.get(),put.get()));
        }
        result.put("after",db.queryForObject("SELECT count(*) FROM personal_image_command WHERE state='READY'",Integer.class));
        result.put("deleted",state(key));
        return result;
    }
}
