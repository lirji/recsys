package com.recsys.adserving.grpc;

import com.recsys.ad.*;
import com.recsys.ad.trade.*;
import com.recsys.common.ad.CatalogEventCodec;
import com.recsys.common.ad.pilot.*;
import com.recsys.common.error.PublicErrorException;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.security.AuthProperties;
import com.recsys.proto.security.*;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static com.recsys.adserving.grpc.PilotTradeLoopbackPostgresTest.*;

/** 18 仅在投放所有者装配写入口。远程模式客户端使用真实签名 RPC，进程内模式不启动远端服务。 */
public class Batch2TradeHost {
    final List<AnnotationConfigApplicationContext> contexts=new ArrayList<>();
    String tag;
    PilotDelivery.Owner delivery;
    PilotConversions.Inbox inbox;
    javax.sql.DataSource ds;
    boolean trials;
    String database;
    CampaignBook.Charge charge;
    boolean remote;

    public static void main(String[] args) throws Exception {
        DB.withLabel("recsys.batch2.ad",args[2]);
        try {
            DB.start();
            var task=new Batch2TradeHost();
            task.tag=args[2];
            task.run(args[0],java.nio.file.Path.of(args[1]).getParent());
        } finally {DB.stop();}
    }

    void emit(String stage,Object... pairs) throws Exception {
        var data=new LinkedHashMap<String,Object>();
        data.put("target",tag);
        for (int i=0;i<pairs.length;i+=2) data.put((String)pairs[i],pairs[i+1]);
        System.out.println("BATCH2 "+JSON.writeValueAsString(List.of(stage,data)));
    }

    static <T> T fixture(String method,Object... parameters) {
        return ReflectionTestUtils.invokeMethod(PilotTradeLoopbackPostgresTest.class,method,parameters);
    }

    AnnotationConfigApplicationContext context(String name, boolean enabled) throws Exception {
        var app=new AnnotationConfigApplicationContext();
        contexts.add(app);
        var props=new HashMap<String,Object>();
        props.put("spring.application.name",name);
        props.put("recsys.integration.scope",SCOPE);
        props.put("recsys.ad.serving.mode",remote?"grpc":"in-process");
        props.put("recsys.ad.pilot.enabled",Boolean.toString(enabled));
        props.put("recsys.ad.pilot.catalog-source",SOURCE.toString());
        for(String key:List.of("campaigns","finance","delivery","conversions","worker")) props.put("recsys.ad.pilot."+key,"true");
        props.put("recsys.ad.pilot.trials",Boolean.toString(trials));
        app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated",props));
        if (enabled && name.equals(remote?"recsys-ad-serving":"recsys-rec-engine")) {
            app.getBeanFactory().registerSingleton("adDbDataSource",ds);
            var sessions=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/ad/addb/**/*.xml"));
            app.getBeanFactory().registerSingleton("adDbSqlSessionTemplate",sessions);
            AdPipeline pipeline=fixture("pipeline",charge);
            app.getBeanFactory().registerSingleton("adPipeline",pipeline);
            app.getBeanFactory().registerSingleton("mixer",new AdMixer(new AdProperties()));
            app.getBeanFactory().registerSingleton("metrics",new SimpleMeterRegistry());
        }
        app.register(PilotConfiguration.class);
        app.refresh();
        return app;
    }

    Map<String,Object> beans(AnnotationConfigApplicationContext app) {
        return Map.of("name",app.getEnvironment().getProperty("spring.application.name"),
            "owners",app.getBeansOfType(PilotDeliveryService.class).size(),
            "workers",app.getBeansOfType(PilotWorker.class).values().stream().filter(PilotWorker::isRunning).count(),
            "finance",app.getBeansOfType(FinanceCommandService.class).size(),
            "conversions",app.getBeansOfType(ConversionAttributionService.class).size(),
            "stores",app.getBeansOfType(PilotStore.class).size());
    }

    Map<String,Object> open(boolean rpc,CampaignBook.Charge mode) throws Exception {
        remote=rpc;
        charge=mode;
        database="pilot_"+UUID.randomUUID().toString().replace("-","");
        var root=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
        new JdbcTemplate(root).execute("CREATE DATABASE "+database);
        ds=new DriverManagerDataSource(DB.getJdbcUrl().replace("/"+DB.getDatabaseName(),"/"+database),DB.getUsername(),DB.getPassword());
        if(trials) {
            var pool=new com.zaxxer.hikari.HikariDataSource();
            pool.setDataSource(ds);
            pool.setMaximumPoolSize(12);
            ds=pool;
        }
        jdbc=new JdbcTemplate(ds);
        for(String file:List.of("finance/V001__journal.sql","ad-pilot/V001__campaign.sql","ad-trial/V001__assignment.sql",
             "ad-pilot/V002__qualification.sql","ad-pilot/V003__conversion.sql")) jdbc.execute((String)fixture("script",file));
        String catalog=fixture("script","catalog-projection/V001__catalog_projection.sql");
        jdbc.execute("CREATE TABLE ad_servable(ad_id bigint PRIMARY KEY);CREATE TABLE ad_embedding(ad_id bigint PRIMARY KEY);"
                +"SET recsys.catalog.projection.digest='"+CatalogEventCodec.digest(catalog.getBytes(StandardCharsets.UTF_8))+"';"+catalog);
        fixture("seed",mode);
        var engineApp=context("recsys-rec-engine",true);
        var servingApp=context("recsys-ad-serving",rpc);
        var app=rpc?servingApp:engineApp;
        local=app.getBean(PilotDeliveryService.class);
        finance=app.getBean(FinanceCommandService.class);
        conversions=app.getBean(ConversionAttributionService.class);
        payments=app.getBean(PilotSettlement.class);
        books=app.getBean(CampaignProjection.class);
        if(rpc) {
            var auth=new AuthProperties();
            auth.setInternalSecret(SECRET);
            var api=new PilotTradeGrpcService(auth,SCOPE,ENGINE,ADMIN,local,books,finance,conversions);
            var loss=(ServerInterceptor)ReflectionTestUtils.getField(PilotTradeLoopbackPostgresTest.class,"LOSS");
            server=NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1",0))
                .addService(ServerInterceptors.intercept(api,loss,new InternalAuthGrpcServerInterceptor(HEADER,SECRET,true)))
                .build().start();
            channel=ManagedChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().build();
            engine=fixture("client",SCOPE,ENGINE,"SERVICE");
            admin=fixture("client",SCOPE,ADMIN,"SERVICE");
            delivery=engine;
            inbox=admin;
        } else {
            delivery=local;
            inbox=conversions;
        }
        return Map.of("rpc",rpc,"mode",mode,"nodes",List.of(beans(engineApp),beans(servingApp)),
            "database",jdbc.queryForObject("SELECT current_database()",String.class),
            "before",rpc?admin.balance(7,READ):finance.balance(7,READ));
    }

    PilotFinance.Receipt submit(PilotFinance.Operator operator,UUID id,PilotFinance.Request body) {
        return remote?admin.submit(7,operator,id,body):finance.submit(7,operator,id,body);
    }

    void fund() throws Exception {
        var id=UUID.randomUUID();
        var top=submit(MAKER,id,new PilotFinance.Request(PilotFinance.Action.TOP_UP,7,"100","CNY",null,0,"LAB",null,null));
        submit(APPROVER,UUID.randomUUID(),new PilotFinance.Request(PilotFinance.Action.APPROVE,7,top.amount(),"CNY",
            null,1,"CHECK",id,top.conditionSha()));
        finance.drain(5);
        var pub=UUID.randomUUID();
        var book=new CampaignBook(SCOPE,SOURCE,7,1,pub,1,"50",true,
            List.of(new CampaignBook.Campaign(11,"计划",CampaignBook.Objective.TRAFFIC,1,253402300799000L,
                "Asia/Shanghai","50",CampaignBook.State.ACTIVE,1)),
            List.of(new CampaignBook.Group(21,11,"组",null,charge,0,24,"20",CampaignBook.State.ACTIVE,1)),
            List.of(new CampaignBook.Binding(18,21,42,3,1)));
        byte[] body=JSON.writeValueAsBytes(book);
        var message=new CampaignBook.PublisherMessage(SCOPE,SOURCE,7,1,pub,CatalogEventCodec.digest(body),body);
        if(remote) admin.publish(message); else books.publish(message);
    }

    void close() throws Exception {
        if(remote) new PilotTradeLoopbackPostgresTest().stop();
        for (var app:contexts.reversed()) app.close();
        contexts.clear();
        if(ds instanceof com.zaxxer.hikari.HikariDataSource pool) pool.close();
    }

    Map<String,Object> snapshot() {
        var rows=new LinkedHashMap<String,Object>();
        rows.put("database",database);
        rows.put("rpc",remote);
        rows.put("charge",charge);
        for(var table:List.of("operation","qualification","receipt","budget","outbox","conversion_inbox","effect",
                             "account","journal","movement","command")) {
            String schema=Set.of("account","journal","movement","command").contains(table)?"finance_v1":"ad_pilot_v1";
            var records=jdbc.queryForList("SELECT * FROM "+schema+"."+table+" ORDER BY 2");
            rows.put(table,records);
        }
        rows.put("legacy",org.mockito.Mockito.mockingDetails(LEGACY).getInvocations().size());
        return rows;
    }

    Map<String,Object> slot(com.fasterxml.jackson.databind.JsonNode feed) throws Exception {
        var person=new com.recsys.common.personal.PersonalIdentity(SCOPE,feed.path("subject").asText(),
            feed.path("source").asText(),"-");
        var ids=new ArrayList<Long>();
        feed.path("orderedItemIds").forEach(i -> ids.add(i.asLong()));
        var grants="SELECT * FROM ad_pilot_v1.placement WHERE scope=? ORDER BY source,placement";
        var original=jdbc.queryForList(grants,SCOPE);
        if (!person.equals(ACTOR)) {
            // 42 是受控候选的固定用户。同一来源下它已绑定原主体，不能重绑或冒充。
            if(person.source().equals(ACTOR.source())) throw new IllegalStateException("试点来源已绑定其他主体");
            // 单独登记已验证的自然来源。原批准项连同来源均不可改写，也不扩大版位或计价范围。
            int inserted=jdbc.update("""
                INSERT INTO ad_pilot_v1.placement(scope,source,placement,approval,traffic,charge,keyword,floor_micros,
                    per_ad,per_owner,issuing,receiving)
                SELECT scope,?,placement,approval,traffic,charge,keyword,floor_micros,per_ad,per_owner,issuing,receiving
                FROM ad_pilot_v1.placement
                WHERE scope=? AND source=? AND placement='flow-v1' AND approval='test' AND traffic='ISOLATED'
                    AND charge=? AND trial IS NULL AND issuing AND receiving
                """,person.source(),SCOPE,ACTOR.source(),charge.name());
            if(inserted!=1) throw new IllegalStateException("未找到唯一的试点版位");
            jdbc.update("INSERT INTO ad_pilot_v1.member(scope,source,subject,user_id,approval,active) VALUES(?,?,?,42,'test',true)",
                SCOPE,person.source(),person.subject());
        }
        var request=new PilotDelivery.Request("flow-v1","FEED",feed.path("size").asInt(),UUID.fromString(feed.path("contextRef").asText()));
        var context=new PilotDelivery.Context(ids,feed.path("expiresMs").asLong());
        var duplicate=new ArrayList<>(ids);
        if (!duplicate.contains(42L)) duplicate.set(duplicate.size()-1,42L);
        var organic=delivery.issue(person,UUID.randomUUID(),request,new PilotDelivery.Context(duplicate,context.expiresMs()));
        var view=delivery.issue(person,UUID.randomUUID(),request,context);
        var before=snapshot();
        var release=delivery.receive(person,UUID.randomUUID(),new PilotDelivery.ReceiptRequest(view.qualificationRef(),
            PilotDelivery.Kind.RELEASE,2,0,0,false));
        return Map.of("organic",organic,"view",view,"before",before,"release",release,"after",snapshot(),
                      "originalPlacements",original,"finalPlacements",jdbc.queryForList(grants,SCOPE));
    }

    PilotDelivery.Receipt receive(UUID ref,PilotDelivery.Kind kind,int pos,int ratio,int ms,boolean hidden) {
        return delivery.receive(ACTOR,UUID.randomUUID(),new PilotDelivery.ReceiptRequest(ref,kind,pos,ratio,ms,hidden));
    }

    Map<String,Object> settle(boolean first) throws Exception {
        var operation=UUID.randomUUID();
        var request=new PilotDelivery.Request("flow-v1","FEED",3,UUID.randomUUID());
        var context=new PilotDelivery.Context(List.of(91L,92L,93L),System.currentTimeMillis()+180000);
        if (first) emit("ready","operation",operation,"snapshot",snapshot());
        PilotDelivery.Delivery view;
        if (remote) {
            loseIssue.set(true);
            String rejected=null;
            try {delivery.issue(ACTOR,operation,request,context);}
            catch(PublicErrorException lost) {rejected=lost.getClass().getSimpleName();}
            if (first) emit("fault","fault","ISSUE_ACK_LOST","effective",rejected!=null && !loseIssue.get(),
                "error",rejected,"snapshot",snapshot());
            view=delivery.operation(ACTOR,operation);
            if (first) emit("observed","view",view,"snapshot",snapshot());
            if (first) emit("disabled","effective",loseIssue.get(),"replay",delivery.issue(ACTOR,operation,request,context));
        } else view=delivery.issue(ACTOR,operation,request,context);
        var ref=view.qualificationRef();
        var invalid=new ArrayList<PilotDelivery.Receipt>();
        var visible=PilotDelivery.Kind.VISIBLE;
        var click=PilotDelivery.Kind.CLICK;
        Thread.sleep(1100);
        invalid.add(receive(ref,visible,2,4999,1000,false));
        invalid.add(receive(ref,visible,2,5000,999,false));
        invalid.add(receive(ref,visible,2,5000,1000,true));
        if (charge==CampaignBook.Charge.CPC) invalid.add(receive(ref,click,2,0,0,false));
        var order=UUID.randomUUID();
        var purchase=new PilotConversions.Request("e".repeat(64),null,ACTOR.subject(),"PURCHASE",System.currentTimeMillis(),
            "10","CNY",ref,null,null);
        var results=new ArrayList<>();
        if (charge==CampaignBook.Charge.CPA) results.add(inbox.receive(PARTNER,order,purchase));
        var command=UUID.randomUUID();
        var proof=new PilotDelivery.ReceiptRequest(ref,visible,2,5000,1000,false);
        var accepted=delivery.receive(ACTOR,command,proof);
        if (charge==CampaignBook.Charge.CPA) {
            for (int n=0;n<30 && !inbox.query(PARTNER,order).settlement().equals("CHARGED");n++) {
                Thread.sleep(200);
                conversions.drain(10);
            }
            results.add(inbox.query(PARTNER,order));
            results.add(inbox.receive(PARTNER,order,purchase));
        }
        if (charge==CampaignBook.Charge.CPC) {
            try(var pool=Executors.newFixedThreadPool(6)) {
                var barrier=new CyclicBarrier(6);
                var jobs=new ArrayList<Future<PilotDelivery.Receipt>>();
                for(int n=0;n<6;n++) jobs.add(pool.submit(()->{
                    barrier.await(10,TimeUnit.SECONDS);
                    return receive(ref,click,2,0,0,false);
                }));
                for(var job:jobs) results.add(job.get(20,TimeUnit.SECONDS));
            }
        }
        var retry=delivery.receive(ACTOR,command,proof);
        var unused=delivery.issue(ACTOR,UUID.randomUUID(),request,context);
        var released=receive(unused.qualificationRef(),PilotDelivery.Kind.RELEASE,2,0,0,false);
        var sent=new TreeMap<String,String>();
        payments.deliver(10,(id,bytes)->sent.put(id,CatalogEventCodec.digest(bytes)));
        return Map.of("view",view,"rejected",invalid,"accepted",accepted,"retry",retry,"results",results,
            "released",released,"sent",sent,"snapshot",snapshot());
    }

    void run(String key,java.nio.file.Path root) throws Exception {
        var records=new ArrayList<>();
        boolean settlement=key.equals("18/settle");
        var feed=key.equals("18/final-slot")?JSON.readTree(root.resolve("feed.json").toFile()):null;
        if (!settlement) emit("ready","sourceId",SOURCE,"system",
            new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword()))
            .queryForObject("SELECT system_identifier::text FROM pg_control_system()",String.class));
        for (boolean rpc:List.of(true,false)) {
            for (var mode:CampaignBook.Charge.values()) {
                try {
                    var config=open(rpc,mode);
                    fund();
                    if (settlement) records.add(settle(records.isEmpty()));
                    else if (feed!=null) records.add(slot(feed));
                    else records.add(Map.of("config",config,"snapshot",snapshot()));
                } finally {close();}
            }
        }
        if (settlement) emit("recovered","healthy",records.size()==6,"records",records);
        else emit("observed","records",records,"feed",feed);
    }
}
