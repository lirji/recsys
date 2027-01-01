package com.recsys.adserving.grpc;

import com.recsys.ad.*;
import com.recsys.ad.trade.*;
import com.recsys.common.ad.*;
import com.recsys.common.ad.pilot.*;
import com.recsys.common.ad.pilot.PilotDelivery.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.rank.RankedItem;
import com.recsys.rank.RankRouter;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static com.recsys.adserving.grpc.PilotTradeLoopbackPostgresTest.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.*;

/** 23 复用 18 的唯一投放写者。只改变隔离模型与受控候选，合成结果在入组前冻结。 */
public final class Batch2UpliftHost extends Batch2TradeHost {
    Path dir,model;
    String sha;
    AdPipeline pipe;
    TrialAssignmentService assignments;
    UpliftService uplift;
    long end;
    String trial,salt;
    final Context natural=new Context(List.of(91L,92L,93L),System.currentTimeMillis()+3600000);

    public static void main(String[] args) throws Exception {
        DB.withLabel("recsys.batch2.ad",args[2]);
        var h=new Batch2UpliftHost();
        h.tag=args[2];
        h.dir=Path.of(args[1]);
        h.model=Path.of(args[3],"uplift");
        h.trials=true;
        try {
            DB.start();
            h.open(false,CampaignBook.Charge.CPM);
            h.fund();
            h.execute(args[0]);
        } finally {
            try {h.closeModel();h.close();} finally {
                DB.stop();
                for(String id:List.of("serving","source","other","trust")) Files.deleteIfExists(h.dir.resolve(id+".p12"));
            }
        }
    }

    /** 模型、证书和样本清单使用原始字节摘要，目录事件的 512 KiB 限制仅属于目录协议。 */
    static String sha256(byte[] bytes) {
        try {return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(java.security.NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }

    void closeModel() {if(uplift!=null) invokeMethod(uplift,"close");}
    void load(String mode) {
        closeModel();
        var cfg=(AdProperties)getField(pipe,"props");
        cfg.getAuction().setPriceIncrement(.000001);
        var p=cfg.getUplift();
        p.setScoringEnabled(!mode.equals("off"));
        p.setCollectionEnabled(false);
        p.setModelPath(model.resolve(mode.equals("missing")?"absent.onnx":"model_uplift.onnx").toString());
        p.setSchemaPath(model.resolve("uplift_schema.json").toString());
        uplift=new UpliftService(cfg,new RelevanceGate(cfg));
        invokeMethod(uplift,"load");
        setField(pipe,"upliftService",uplift);
    }

    long now(){return jdbc.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint",Long.class);}

    void register(String id,String digest,int seconds) {
        trial=id;
        salt=sha256(UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long start=now();
        end=start+seconds*1000L;
        jdbc.update("""
            INSERT INTO ad_trial_v1.policy(scope,trial,source,advertiser_id,objective,outcome_source,approval,traffic,
            salt,model_sha,start_ms,end_ms,horizon_ms,treatment_bps,validation_bps,tolerance_bps,minimum_arm,
            admission,observation,review)
            VALUES(?,?,?,7,'PURCHASE','independent','test','ISOLATED',?,?,?,?,30000,5000,5000,500,200,true,true,true)
            """,SCOPE,trial,ACTOR.source(),salt,digest,start,end);
        jdbc.update("""
            INSERT INTO ad_pilot_v1.placement(scope,source,placement,approval,traffic,charge,keyword,floor_micros,
            per_ad,per_owner,trial,trial_owner,issuing,receiving)
            VALUES(?,?,?,'test','ISOLATED','CPM','movie',1000,10,10,?,7,true,true)
            """,SCOPE,ACTOR.source(),trial,trial);
    }

    Request request(){return new Request(trial,"FEED",3,UUID.randomUUID());}

    Map<String,Object> tally() {
        return jdbc.queryForMap("""
            SELECT reason,state,
            (SELECT count(*) FROM ad_trial_v1.participant WHERE trial=?) AS people,
            (SELECT count(*) FROM ad_trial_v1.activity WHERE trial=?) AS activity,
            (SELECT count(*) FROM ad_pilot_v1.qualification q JOIN ad_pilot_v1.operation o USING(scope,op_id) WHERE o.trial=?) AS funds
            FROM ad_pilot_v1.operation WHERE trial=?
            """,trial,trial,trial,trial);
    }

    void score() throws Exception {
        var checks=new LinkedHashMap<String,Object>();
        for(var mode:List.of("missing","off","mismatch","write","valid")) {
            load(mode);
            register(UUID.randomUUID().toString(),mode.equals("mismatch")?"0".repeat(64):sha,60);
            if(mode.equals("write")) jdbc.execute("ALTER TABLE ad_trial_v1.opportunity ADD CONSTRAINT stop_write CHECK(false) NOT VALID");
            var q=pipe.pilotCandidates(42,"movie",charge,1000,true).getFirst();
            var view=delivery.issue(ACTOR,UUID.randomUUID(),request(),natural);
            if(mode.equals("write")) jdbc.execute("ALTER TABLE ad_trial_v1.opportunity DROP CONSTRAINT stop_write");
            if(view.qualificationRef()!=null) {
                var release=new ReceiptRequest(view.qualificationRef(),Kind.RELEASE,2,0,0,false);
                if(!delivery.receive(ACTOR,UUID.randomUUID(),release).accepted()) throw new IllegalStateException();
            }
            var record=tally();
            record.put("score",q.upliftPpm());
            record.put("model",q.modelSha());
            record.put("sponsored",view.slots().stream().filter(Slot::sponsored).count());
            checks.put(mode,record);
        }
        var c=new AdCandidate(18,42,7,13,1,AdChannel.KW_EXACT,5,1);
        var heads=uplift.estimate(42,List.of(c),Map.of(42L,.3),Map.of(42L,.5)).get(18L);
        // 训练端保留的双头探针单独校验，防止合法范围内的错头仍通过。
        var fixture=JSON.readTree(Files.readAllBytes(model.resolve("probe.json")));
        var inputs=fixture.path("inputs");
        float[][] dense=JSON.treeToValue(inputs.get("dense"),float[][].class);
        long[][] sparse=JSON.treeToValue(inputs.get("sparse"),long[][].class);
        float[][][] probe=invokeMethod(uplift,"predict",dense,sparse);
        emit("observed","checks",checks,"heads",heads,"legacy",mockingDetails(LEGACY).getInvocations().size(),
            "probe",probe,"reference",fixture.path("outputs"));
    }

    record Person(String subject,boolean noAd,boolean ad) {}
    record Hold(PersonalIdentity actor,Delivery issued) {}
    final Queue<Hold> due=new ConcurrentLinkedQueue<>();

    /** 不以机会次数决定投放组。重复指定操作号回查，三笔实际机会按人关联。 */
    void issue(Person person) {
        var actor=new PersonalIdentity(SCOPE,person.subject(),ACTOR.source(),"-");
        for(int i=0;i<3;i++) {
            var op=UUID.randomUUID();
            var req=request();
            var view=delivery.issue(actor,op,req,natural);
            if(i==0 && !view.equals(delivery.issue(actor,op,req,natural))) throw new IllegalStateException("重放变化");
            if(view.qualificationRef()!=null) due.add(new Hold(actor,view));
        }
    }

    void settleTrial(boolean drain) throws Exception {
        while(!due.isEmpty()) {
            var hold=due.peek();
            var v=hold.issued();
            long wait=v.issuedMs()+1050-System.currentTimeMillis();
            if(wait>0 && !drain) return;
            if(wait>0) Thread.sleep(wait);
            var proof=new ReceiptRequest(v.qualificationRef(),Kind.VISIBLE,2,5000,1000,false);
            if(!delivery.receive(hold.actor(),UUID.randomUUID(),proof).accepted()) throw new IllegalStateException("未结");
            due.remove();
        }
    }

    List<Map<String,Object>> users() {
        return jdbc.queryForList("""
            WITH activity AS (
               SELECT subject,count(*) FILTER(WHERE kind='RESERVE') AS reserved,
                 count(*) FILTER(WHERE kind='VISIBLE') AS visible,count(*) FILTER(WHERE kind='CHARGE') AS charged,
                 count(*) FILTER(WHERE kind='RELEASE') AS released,
                 sum(amount_micros) FILTER(WHERE kind='CHARGE') AS cost
               FROM ad_trial_v1.activity WHERE trial=? GROUP BY subject
            ), ops AS (
               SELECT o.subject,count(*) AS opportunities,string_agg(o.operation_id,',' ORDER BY o.operation_id) AS ids,
                   count(q.ref) AS qualifications,count(*) FILTER(WHERE q.state='HELD') AS pending,
                   min((convert_from(d.proposal,'UTF8')::jsonb #>> '{offer,score}')::integer) AS low,
                   max((convert_from(d.proposal,'UTF8')::jsonb #>> '{offer,score}')::integer) AS high,
                   count(*) FILTER (WHERE d.state='ISSUED') AS sponsored,coalesce(sum(j.amount),0) AS paid
               FROM ad_trial_v1.opportunity o JOIN ad_pilot_v1.operation d ON d.op_id=o.operation_id AND d.scope=o.scope
               LEFT JOIN ad_pilot_v1.qualification q ON q.op_id=o.operation_id AND q.scope=o.scope
               LEFT JOIN finance_v1.journal j ON q.scope=j.scope AND q.settlement=j.entry_id
               WHERE o.trial=? GROUP BY o.subject
            )
            SELECT p.subject,p.treatment,p.validation,p.score_ppm AS "scorePpm",p.first_ms AS "firstMs",p.mature_ms AS "matureMs",
                y.result,y.outcome_source AS source,y.occurred_ms AS "occurredMs",y.watermark_ms AS "watermarkMs",
                o.opportunities,o.ids,o.pending,o.qualifications,o.paid,o.low,o.high,o.sponsored,coalesce(a.reserved,0) AS reserved,
                coalesce(a.visible,0) AS visible,coalesce(a.charged,0) AS charged,
                coalesce(a.released,0) AS released,coalesce(a.cost,0) AS "costMicros"
            FROM ad_trial_v1.participant p LEFT JOIN ad_trial_v1.outcome y USING(scope,trial,subject)
            LEFT JOIN activity a USING(subject) LEFT JOIN ops o USING(subject) WHERE p.trial=? ORDER BY p.subject
            """,trial,trial,trial);
    }

    void execute(String key) throws Exception {
        pipe=contexts.getFirst().getBean(AdPipeline.class);
        assignments=contexts.getFirst().getBean(TrialAssignmentService.class);
        var targeting=(AudienceTargeting)getField(pipe,"audienceTargeting");
        var rank=(RankRouter)getField(pipe,"rankRouter");
        when(targeting.filter(anyLong(),anyList())).thenAnswer(call->call.getArgument(1));
        when(rank.rank(anyLong(),anyList(),anyString())).thenReturn(List.of(new RankedItem(42,.3,Map.of("pCVR",.5))));
        sha=sha256(Files.readAllBytes(model.resolve("model_uplift.onnx")));
        load("valid");
        if(!sha.equals(uplift.modelSha())) throw new IllegalStateException("模型不符");
        var input=dir.getParent().resolve("potential.json");
        var cohort=JSON.readValue(input.toFile(),Person[].class);
        String inputs=sha256(Files.readAllBytes(input));
        if(key.equals("23/scoring")) {
            emit("ready","sha",sha,"input",inputs);
            score();
            return;
        }
        boolean estimate=key.equals("23/estimate");
        int n=key.equals("23/observe")?32:4000;
        var members=new ArrayList<Object[]>();
        for(int i=0;i<n;i++) members.add(new Object[]{SCOPE,ACTOR.source(),cohort[i].subject(),10000000+i});
        jdbc.batchUpdate("INSERT INTO ad_pilot_v1.member(scope,source,subject,user_id,approval,active) VALUES(?,?,?,?,'test',true)",members);
        register(UUID.randomUUID().toString(),sha,n==4000?540:60);
        emit("ready","sha",sha,"input",inputs,"trial",trial,"salt",salt,"scope",SCOPE,"end",end);
        try(var workers=Executors.newFixedThreadPool(4)) {
            for(int i=0;i<n;i+=32) {
                var tasks=new ArrayList<Future<?>>();
                for(int j=i;j<i+32;j++) {
                    var person=cohort[j];
                    tasks.add(workers.submit(()->issue(person)));
                }
                for(var task:tasks) task.get(60,TimeUnit.SECONDS);
                settleTrial(false);
            }
        }
        jdbc.update("UPDATE ad_trial_v1.policy SET admission=false WHERE trial=?",trial);
        jdbc.update("UPDATE ad_pilot_v1.placement SET issuing=false WHERE trial=?",trial);
        settleTrial(true);
        var pre=assignments.review(trial,sha);
        var negatives=new ArrayList<Integer>();
        if(!key.equals("23/assign")) {
            var people=users();
            try(var wire=new Wire()) {
                long deadline=people.stream().mapToLong(row->(Long)row.get("matureMs")).max().orElseThrow();
                Thread.sleep(Math.max(0,deadline-now()+10));
                var byId=new HashMap<String,Person>();
                for(var p:cohort) byId.put(p.subject(),p);
                for(var user:people) wire.submit(byId.get(user.get("subject")),user,negatives);
            }
            if(estimate) Thread.sleep(Math.max(0,end-now()+10));
        }
        var report=assignments.review(trial,sha);
        var rows=users();
        emit("observed","users",rows,"now",now(),"pre",pre,"report",report,"negative",negatives,
             "legacy",mockingDetails(LEGACY).getInvocations().size());
    }

    /** 使用原合作方证书工厂与安全链，仅将测试 Inbox 的观察调用转交实际所有者。 */
    final class Wire implements AutoCloseable {
        final AnnotationConfigServletWebServerApplicationContext app=new AnnotationConfigServletWebServerApplicationContext();
        final HttpClient client,anonymous,other;
        final String base;

        Wire() throws Exception {
            var type=Class.forName("com.recsys.advertiser.pilot.PartnerMutualTlsTest");
            var ctor=type.getDeclaredConstructor();
            ctor.setAccessible(true);
            var fixture=ctor.newInstance();
            setField(fixture,"dir",dir);
            String pass=(String)getField(fixture,"password");
            var trust=KeyStore.getInstance("PKCS12");
            trust.load(null,null);
            var env=new HashMap<String,Object>();
            var stores=new ArrayList<KeyStore>();
            String prefix="recsys.ad.pilot.";
            for(String id:List.of("serving","source","other")) {
                KeyStore store=invokeMethod(fixture,"ephemeral",id);
                stores.add(store);
                var cert=store.getCertificate(id);
                trust.setCertificateEntry(id,cert);
                if(id.equals("serving")) continue;
                String fp=sha256(cert.getEncoded());
                String p=prefix+"partners.clients["+(stores.size()-2)+"].";
                env.put(p+"source",id.equals("source")?"independent":"another");
                env.put(p+"organization",id.equals("source")?"lab":"another");
                env.put(p+"advertiser-id","7");
                env.put(p+"certificate-sha",fp);
                if(id.equals("source")) jdbc.update("""
                    INSERT INTO ad_pilot_v1.partner(scope,source,organization,advertiser_id,certificate_sha,objective,
                    approval,accepting,reading,independent) VALUES(?,'independent','lab',7,?,'PURCHASE','test',true,true,true)
                    """,SCOPE,fp);
            }
            try(var f=Files.newOutputStream(dir.resolve("trust.p12"))) {trust.store(f,pass.toCharArray());}
            env.put("fixture.base",dir.toString());
            env.put("fixture.key",dir.resolve("serving.p12").toUri().toString());
            env.put("fixture.trust",dir.resolve("trust.p12").toUri().toString());
            env.put("fixture.password",pass);
            env.put("recsys.security.enabled","true");
            env.put("recsys.security.internal-secret",UUID.randomUUID().toString());
            env.put(prefix+"admin","true");
            env.put(prefix+"partners.enabled","true");
            anonymous=invokeMethod(fixture,"client",trust,null);
            client=invokeMethod(fixture,"client",trust,stores.get(1));
            other=invokeMethod(fixture,"client",trust,stores.get(2));
            app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("temporary",env));
            app.register(Class.forName(type.getName()+"$Web"));
            app.refresh();
            var api=app.getBean(PilotConversions.Inbox.class);
            doAnswer(call->{inbox.observe(call.getArgument(0),call.getArgument(1),call.getArgument(2));return null;})
                .when(api).observe(any(),any(),any());
            base="https://127.0.0.1:"+app.getWebServer().getPort()+"/api/partners/v1/trial-results/";
        }

        int send(HttpClient http,UUID id,PilotConversions.Outcome outcome) throws Exception {
            var request=HttpRequest.newBuilder(URI.create(base+id)).timeout(Duration.ofSeconds(8))
                .header("Content-Type","application/json").PUT(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(outcome)));
            return http.send(request.build(),HttpResponse.BodyHandlers.discarding()).statusCode();
        }

        void submit(Person p,Map<String,Object> u,List<Integer> codes) throws Exception {
            boolean positive=(boolean)u.get("treatment")?p.ad():p.noAd();
            long first=(Long)u.get("firstMs"),mature=(Long)u.get("matureMs");
            String evidence=sha256(JSON.writeValueAsBytes(p));
            var row=new PilotConversions.Outcome(trial,p.subject(),"PURCHASE",positive,positive?first+1:null,mature,evidence);
            var id=UUID.randomUUID();
            if(codes.isEmpty()) {
                codes.add(send(anonymous,id,row));
                codes.add(send(other,id,row));
                codes.add(send(client,id,new PilotConversions.Outcome(trial,p.subject(),"PURCHASE",false,null,mature-1,evidence)));
                send(client,id,row);
                int accepted=jdbc.queryForObject("SELECT count(*) FROM ad_trial_v1.outcome WHERE observation_id=?",Integer.class,id.toString());
                if(accepted!=1) throw new IllegalStateException("原号未受理");
                codes.add(send(client,id,row));
                codes.add(send(client,id,new PilotConversions.Outcome(trial,p.subject(),"PURCHASE",!positive,positive?null:first,mature,evidence)));
            }
            if(send(client,id,row)!=204) throw new IllegalStateException("结果未受理");
        }
        public void close() throws Exception {
            app.close();anonymous.close();client.close();other.close();
            for(String id:List.of("serving","source","other","trust")) Files.deleteIfExists(dir.resolve(id+".p12"));
        }
    }
}
