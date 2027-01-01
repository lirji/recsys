package com.recsys.ad.billing;

import com.fasterxml.jackson.databind.*;
import com.recsys.common.ad.*;
import com.recsys.common.ad.billing.*;
import com.recsys.common.ad.delivery.SandboxDelivery.*;
import com.recsys.ad.trade.Batch2FinanceHost;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.PostgreSQLContainer;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 13 只接受联合驱动提供的本地独占投放库。保留原始资格和操作号，站点切换后绑定新连接。 */
public final class Batch2BillingRecovery extends BillingRecoveryPostgresKafkaTest {
    final ObjectMapper json=ConversionEventsFixture.JSON.copy().findAndRegisterModules();
    final Map<ChargeMode,UUID> expired=new EnumMap<>(ChargeMode.class);
    final Map<ChargeMode,UUID> active=new EnumMap<>(ChargeMode.class);
    final Map<ChargeMode,String> tokens=new EnumMap<>(ChargeMode.class);
    final Map<ChargeMode,UUID> captured=new EnumMap<>(ChargeMode.class);
    final Map<String,String> opening=new TreeMap<>();
    final List<Object> failures=new ArrayList<>(),copies=new ArrayList<>();
    final List<String> published=new ArrayList<>(),consumed=new ArrayList<>(),projected=new ArrayList<>();
    final List<Map<String,Object>> positions=new ArrayList<>();
    final List<Object> resumed=new ArrayList<>();
    String schema,tag;
    LocalDate day;
    BudgetAccount initial;
    Map<String,Object> before;
    BillingRecovery.Command delta;
    Batch2FinanceHost.CrossDay pilot;

    /** 仅给已有测试工厂提供受控连接信息，不启动或重建协调器管理的库。 */
    static final class Endpoint extends PostgreSQLContainer<Endpoint> {
        final JsonNode db;
        Endpoint(JsonNode db) {super("postgres:16-alpine");this.db=db;}
        @Override public String getJdbcUrl(){return "jdbc:postgresql://127.0.0.1:"+db.get("PGPORT").asInt()+"/billing?loggerLevel=OFF";}
        @Override public String getUsername(){return db.get("PGUSER").asText();}
        @Override public String getPassword(){return db.get("PGPASSWORD").asText();}
    }

    public static void main(String[] args) throws Exception {
        var host=new Batch2BillingRecovery();
        host.tag=args[0];
        try {
            KAFKA.withLabel("recsys.batch2.ad",host.tag).start();
            var reader=new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line=reader.readLine())!=null) {
                var result=host.stage(host.json.readTree(line));
                System.out.println("BATCH2 "+host.json.writeValueAsString(result));
            }
        } finally {KAFKA.stop();}
    }

    static String sha(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
    static long micros(BigDecimal amount) {return amount.movePointRight(6).longValueExact();}
    static Map<String,Object> sample(String key,Object value) {
        return Map.of("atMs",System.currentTimeMillis(),key,value);
    }
    void fault(String name,Object trigger,Object observed,Object disabled,Object recovered) {
        failures.add(Map.of("name",name,"trigger",trigger,"observed",observed,"disabled",disabled,"recovered",recovered));
    }
    String topic(ChargeMode mode) {return tag+"-"+mode.name().toLowerCase(Locale.ROOT);}
    String family(ChargeMode m) {return switch(m) {case IMPRESSION->"CPM";case CLICK->"CPC";case CONVERSION->"CPA";};}
    String prefix(ChargeMode m) {return table(m).replace("_outbox","");}
    BudgetAccount account() {return snapshots.inspect(new BillingReconciliation.Scope(1,day)).account();}

    void install(Endpoint db,boolean extended) throws Exception {
        f=new ConversionEventsFixture(db);
        schema=f.jdbc.queryForObject("SELECT current_schema()",String.class);
        for(String path:List.of(PreparationRepository.CONVERSION_MIGRATION,ReconciliationRepository.MIGRATION,
            ReconciliationTaskRepository.MIGRATION,BillingRecoveryRepository.MIGRATION)) {
            try(var in=new ClassPathResource(path).getInputStream();var c=f.ds.getConnection();var st=c.createStatement()) {
                st.execute("SET recsys.migration_sha256='"+BudgetRepository.migrationSha256(path)+"'");
                st.execute(new String(in.readAllBytes(),StandardCharsets.UTF_8));
            }
        }
        repository=new BillingRecoveryRepository(f.cpm.sessions,json);
        repository.verifySchema();
        reservations=new ReservationService(f.cpm.reservations,f.cpm.quotes,BudgetConfiguration.transactions(f.ds,5),false);
        service=fresh(repository);
        snapshots=new ReconciliationService(new ReconciliationRepository(f.cpm.sessions),ReconciliationConfiguration.transactions(f.ds));
        day=f.cpm.today();
        pilot=new Batch2FinanceHost.CrossDay(db);
        if(extended) pilot.extend();
        try(var admin=Admin.create(Map.of("bootstrap.servers",KAFKA.bootstrap()))) {
            for(var m:ChargeMode.values()) {
                var topic=topic(m);
                admin.createTopics(List.of(new NewTopic(topic,1,(short)1))).all().get(20,TimeUnit.SECONDS);
                var info=admin.describeTopics(List.of(topic)).allTopicNames().get(10,TimeUnit.SECONDS).get(topic);
                positions.add(Map.of("cluster",admin.describeCluster().clusterId().get(10,TimeUnit.SECONDS),
                    "topic",info.topicId().toString(),"group",topic,"partition","0","next",0));
                captured.put(m,capture(m));
                pending(m);
            }
        }
        // 只让这一组新报价在数秒后真实过期，绝不更新已签发的历史。
        f.jdbc.execute("CREATE FUNCTION recovery_short_quote() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
            +"NEW.issued_at=clock_timestamp()-interval '292 seconds'; NEW.expires_at=NEW.issued_at+interval '300 seconds'; RETURN NEW; END; $$");
        for(String name:List.of("ad_cpm_quote","ad_click_quote","ad_conversion_quote"))
            f.jdbc.execute("CREATE TRIGGER zz_recovery_short_quote BEFORE INSERT ON "+name+" FOR EACH ROW EXECUTE FUNCTION recovery_short_quote()");
        for(var m:ChargeMode.values()) expired.put(m,hold(m));
        initial=account();
        before=sample("unpublished",pendingCount());
    }

    long pendingCount() {
        long count=0;
        for(var m:ChargeMode.values()) count+=f.jdbc.queryForObject(
            "SELECT count(*) FROM "+table(m)+" WHERE delivery_state<>'PUBLISHED'",Long.class);
        return count;
    }

    void pending(ChargeMode mode) {
        UUID id=UUID.randomUUID(),op=UUID.randomUUID();
        active.put(mode,id);
        var amount=new BigDecimal("0.100000");
        if(mode==ChargeMode.IMPRESSION) {
            var ad=new SponsoredAd(10,20,1,0,"title",AdChannel.KW_EXACT,1,1,1,1,1,1,1,1,88,"CPM");
            var price=new CpmPrice(amount,BigDecimal.ONE,BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ONE);
            f.cpm.quotes.freeze(id,op,1,ad.adId(),1,price);
            var offer=new Offer(op,"admin",1,id,ad,price,"test",f.cpm.reservations.databaseNow().plusSeconds(300));
            tokens.put(mode,f.cpm.prepare.prepare(new Prepare(op,"admin",1,id,1,f.cpm.tokens.sign("offer",offer))).qualificationToken());
        } else if(mode==ChargeMode.CLICK) {
            f.clicks.quotes.freezeBefore(new ClickQuoteRepository.Draft(id,op,"admin",1,1,2,3,4,1,"点击",
                new ClickPrice(BidType.CPC,new GspPrice(amount,BigDecimal.ONE,BigDecimal.ZERO,BigDecimal.ZERO,amount))),
                Instant.now().plusSeconds(30)).orElseThrow();
            tokens.put(mode,f.clicks.settlement.prepare(id,"admin").qualificationToken());
        } else {
            f.quotes.freezeBefore(new ConversionQuoteRepository.Draft(id,op,"admin",1,1,2,3,4,1,"转化",
                new ConversionPrice(new GspPrice(amount,BigDecimal.ONE,BigDecimal.ZERO,BigDecimal.ZERO,amount))),
                Instant.now().plusSeconds(30)).orElseThrow();
            tokens.put(mode,f.settlement.prepare(id,"admin").qualificationToken());
        }
    }

    long expiresAtMs;

    /** 按签发原号读取三类有效资格，不含故意过期的组。新站不得变更截止。 */
    long deadline() {
        long earliest=Long.MAX_VALUE;
        for(var m:ChargeMode.values()) {
            String quote=m==ChargeMode.IMPRESSION?"ad_cpm_quote":prefix(m)+"_quote";
            long value=f.jdbc.queryForObject("SELECT floor(extract(epoch FROM expires_at)*1000)::bigint FROM "
                +quote+" WHERE quote_id=?",Long.class,active.get(m));
            earliest=Math.min(earliest,value);
        }
        return earliest;
    }

    static void ensureLive(long now,long deadline) {
        if(now>=deadline) throw new IllegalStateException("BillingQualificationExpired");
    }

    void finish(ChargeMode mode) {
        var token=tokens.get(mode);
        var cmd=UUID.randomUUID();
        if(mode==ChargeMode.IMPRESSION) {
            var request=new ImpressionReceipt.Command(cmd,"admin",token,1000,5000,true);
            var start=sample("request",cmd);
            ensureLive(System.currentTimeMillis(),expiresAtMs);
            f.cpm.receipt.accept(request);
            var visible=sample("charges",account().chargedAmount());
            var check=sample("receipt",cmd);
            ensureLive(System.currentTimeMillis(),expiresAtMs);
            var replay=f.cpm.receipt.accept(request);
            fault("lost_response",start,visible,check,sample("originalLedger",replay.ledgerId()));
        } else if(mode==ChargeMode.CLICK) {
            ensureLive(System.currentTimeMillis(),expiresAtMs);
            f.clicks.settlement.accept(new ClickSettlement.Command(cmd,"admin",token,ClickSettlement.Kind.VISIBLE,1000,5000,true));
            ensureLive(System.currentTimeMillis(),expiresAtMs);
            f.clicks.settlement.accept(new ClickSettlement.Command(UUID.randomUUID(),"admin",token,ClickSettlement.Kind.CLICK,0,0,false));
        } else {
            ensureLive(System.currentTimeMillis(),expiresAtMs);
            f.settlement.acceptVisible(new ConversionSettlement.VisibleCommand(cmd,"admin",token,1000,5000,true));
            ensureLive(System.currentTimeMillis(),expiresAtMs);
            f.settlement.acceptAuthorizedConversion(new ConversionSettlement.ConversionCommand(1,UUID.randomUUID(),"operator",token,Instant.now().minusMillis(100)));
        }
        var expiredResult=service.recover(command(mode,BillingRecovery.Action.EXPIRE,expired.get(mode)));
        if(expiredResult.status()!=BillingRecovery.Status.EXPIRED) throw new IllegalStateException("过期资格未释放");
    }

    void copy(String event,String stage,String id,String payload) throws Exception {
        copies.add(Map.of("stage",stage,"copy",id,"event",event,"sha256",sha(payload)));
    }

    void drain(ChargeMode mode) throws Exception {
        var name=topic(mode);
        var env=new MockEnvironment().withProperty("spring.kafka.bootstrap-servers",KAFKA.bootstrap())
            .withProperty("recsys.ad.billing.events.group",name);
        var tp=new TopicPartition(name,0);
        try(var publisher=new BillingKafkaPublisher(new KafkaProducer<>(BillingEventConfiguration.producerProperties(env)),name);
            var consumer=new KafkaConsumer<String,String>(BillingEventConfiguration.consumerProperties(env))) {
            consumer.assign(List.of(tp));
            long earliest=consumer.beginningOffsets(List.of(tp)).get(tp);
            consumer.seek(tp,earliest);
            var repo=outbox(mode);
            var initial=repo.claim().orElseThrow();
            publisher.publish(initial);
            var failure=sample("afterBroker",consumer.endOffsets(List.of(tp)).get(tp));
            var observed=sample("sending",f.jdbc.queryForObject("SELECT delivery_state FROM "+table(mode)+" WHERE event_id=?",
                String.class,initial.eventId()));
            if(!repo.failed(initial,0,"ACK_UNKNOWN")) throw new IllegalStateException("原号未保留");
            var disabled=sample("requeued",pendingCount());
            var relay=relay(mode,publisher);
            for(int n=0;n<6 && relay.relayOne();n++) { /* 仅两份唯一业务事件 */ }
            long end=consumer.endOffsets(List.of(tp)).get(tp);
            if(end!=3 || earliest!=0) throw new IllegalStateException("原事件重复次数不符");
            for(int i=0;i<12 && consumer.position(tp)<end;i++) {
                for(var record:consumer.poll(Duration.ofSeconds(2))) {
                    String event=json.readTree(record.value()).path("eventId").asText();
                    copy(event,"inbox",name+"/"+record.offset(),record.value());
                    if(!consumed.contains(event)) consumed.add(event);
                    apply(mode,record.key(),record.value());
                }
            }
            consumer.commitSync();
            long next=consumer.committed(Set.of(tp)).get(tp).offset();
            var offsets=new HashMap<>(positions.get(mode.ordinal()));
            offsets.remove("next");
            offsets.putAll(Map.of("earliest",earliest,"start",earliest,"end",end,"appliedNext",next));
            resumed.add(offsets);
            if(mode==ChargeMode.IMPRESSION) fault("after_ack",failure,observed,disabled,sample("committed",next));
        }
        for(String stage:List.of("outboxPublished","projection")) {
            boolean sent=stage.equals("outboxPublished");
            var query="SELECT event_id,payload_json FROM "+(sent?table(mode)+" WHERE delivery_state='PUBLISHED'":prefix(mode)+"_projection_fact");
            for(var r:f.jdbc.queryForList(query)) {
                var event=r.get("event_id").toString();
                copy(event,stage,event,r.get("payload_json").toString());
                (sent?published:projected).add(event);
            }
        }
    }

    List<Map<String,Object>> obligations() {
        var result=new ArrayList<Map<String,Object>>();
        for(var mode:ChargeMode.values()) {
            String quote=mode==ChargeMode.IMPRESSION?"ad_cpm_quote":prefix(mode)+"_quote";
            String funds=mode==ChargeMode.IMPRESSION?"ad_budget_reservation":prefix(mode)+"_settlement";
            String id=mode==ChargeMode.IMPRESSION?"reservation_id":"qualification_id";
            String receipt=switch(mode) {case IMPRESSION->"receipt_id";case CLICK->"click_receipt_id";case CONVERSION->"outcome_id";};
            for(var row:f.jdbc.queryForList("SELECT q.quote_id, q.amount, q.issued_at, b.state,l."+receipt+" AS receipt FROM "
                    +funds+" b JOIN "+quote+" q ON b."+id+"=q.quote_id LEFT JOIN "+prefix(mode)
                    +"_ledger l ON l.qualification_id=q.quote_id ORDER BY q.quote_id")) {
                var ref=row.get("quote_id").toString();
                var state=row.get("state").toString();
                var fields=new LinkedHashMap<String,Object>();
                fields.put("qualification",ref);
                fields.put("family",family(mode));
                fields.put("account",schema+"/1");
                fields.put("currency","CNY");
                fields.put("micros",micros((BigDecimal)row.get("amount")));
                fields.put("issuedMs",((java.sql.Timestamp)row.get("issued_at")).getTime());
                fields.put("before",opening.computeIfAbsent(ref,k->state));
                fields.put("after",state.equals("EXPIRED")?"RELEASED":state);
                fields.put("receipt",Objects.toString(row.get("receipt"),null));
                result.add(fields);
            }
        }
        return result;
    }

    Object run() throws Exception {
        var ledger=new ArrayList<>();
        for(var mode:ChargeMode.values()) {
            String receipt=switch(mode) {case IMPRESSION->"receipt_id";case CLICK->"click_receipt_id";case CONVERSION->"outcome_id";};
            for(var r:f.jdbc.queryForList("SELECT l.ledger_id,l.qualification_id,l."+receipt+" AS receipt,l.advertiser_id,"
                    +"l.currency,l.budget_date,l.amount,o.payload_json FROM "+prefix(mode)+"_ledger l JOIN "+table(mode)
                    +" o ON o.event_id=l.ledger_id")) {
                ledger.add(Map.of("event",r.get("ledger_id"),"qualification",r.get("qualification_id"),"receipt",r.get("receipt"),
                    "account",schema+"/"+r.get("advertiser_id"),"currency",r.get("currency"),"day",r.get("budget_date").toString(),
                    "micros",micros((BigDecimal)r.get("amount")),"origin","authority","family",family(mode),
                    "sha256",sha(r.get("payload_json").toString())));
            }
        }
        var a=account();
        var balance=Map.of("account",schema+"/1","currency","CNY","day",day.toString(),"openingHeld",micros(initial.heldAmount()),
            "openingCharged",micros(initial.chargedAmount()),"held",micros(a.heldAmount()),"charged",micros(a.chargedAmount()),
            "limit",micros(a.limitAmount()));
        return Map.of("accounts",List.of(balance),"obligations",obligations(),"ledger",ledger,
            "outboxPublished",published,"inbox",consumed,"projection",projected,"copies",copies);
    }

    Object refs() throws Exception {
        var hashes=f.jdbc.queryForList("SELECT script_sha256 FROM ad_billing_schema_history ORDER BY version",String.class);
        if(hashes.size()!=18) throw new IllegalStateException("账务迁移不全");
        return Map.of("migration",sha(json.writeValueAsString(hashes)),"configVersion",sha(schema+"/"+tag+"/"+day));
    }
    Object marks() throws Exception {
        // 当前账务域无这两类水位表。未来若增加表，必须改为查询其记录，不能继续按空集通过。
        String query="SELECT table_name FROM information_schema.tables WHERE table_schema=current_schema() AND table_name ~ ?";
        var revoked=f.jdbc.queryForList(query,"(revok|revoc)");
        var deleted=f.jdbc.queryForList(query,"(delet|tombstone)");
        if(!revoked.isEmpty() || !deleted.isEmpty()) throw new IllegalStateException("需接入账务域水位");
        return Map.of("revocation",sha(json.writeValueAsString(revoked)),"deletion",sha(json.writeValueAsString(deleted)));
    }

    Object inventory(boolean expected) {
        var rows=new ArrayList<>();
        for(var o:obligations()) {
            var ref=o.get("qualification");
            boolean timeout=expired.containsValue(UUID.fromString(ref.toString()));
            rows.add(Map.of("key",ref,"fields",Map.of("family",o.get("family"),"micros",o.get("micros"),
                "state",expected?(timeout?"RELEASED":"CAPTURED"):o.get("after"))));
        }
        rows.add(Map.of("key","pilot","fields",expected?pilot.expected():pilot.read()));
        var ext=pilot.extension(expected);
        if(!ext.isEmpty()) rows.add(Map.of("key","trial-finance","fields",ext));
        return rows;
    }

    Object stage(JsonNode input) throws Exception {
        var db=new Endpoint(input.path("shards").get(0));
        switch(input.get("stage").asText()) {
            case "seed" -> {
                install(db,input.path("phase").asText().equals("extended"));
                expiresAtMs=deadline();
                ensureLive(System.currentTimeMillis(),expiresAtMs);
                return Map.of("expected",inventory(false),"offsets",positions,"refs",refs(),"broker",KAFKA.getContainerId(),
                    "expiresAtMs",expiresAtMs,"pid",ProcessHandle.current().pid());
            }
            case "delta" -> {
                var id=UUID.fromString(json.readTree(event(ChargeMode.CLICK,captured.get(ChargeMode.CLICK)).payload())
                    .path("qualificationId").asText());
                delta=command(ChargeMode.CLICK,BillingRecovery.Action.EXPIRE,id);
                if(service.recover(delta).status()!=BillingRecovery.Status.ALREADY_TERMINAL) throw new IllegalStateException();
                return Map.of("expected",inventory(true),"watermarks",marks(),"commits",List.of(
                    Map.of("commitId",delta.commandId(),"atMs",System.currentTimeMillis())));
            }
            case "replay" -> {
                f.ds.setUrl(db.getJdbcUrl()+"&currentSchema="+schema);
                f.ds.setUsername(db.getUsername());
                f.ds.setPassword(db.getPassword());
                repository.verifySchema();
                pilot.connect(db);
                if(service.recover(delta).status()!=BillingRecovery.Status.ALREADY_TERMINAL) throw new IllegalStateException();
                if(input.path("site").asText().equals("new")) {
                    if(deadline()!=expiresAtMs) throw new IllegalStateException("资格期限变更");
                    var observed=sample("pending",pendingCount());
                    for(var mode:ChargeMode.values()) finish(mode);
                    var disabled=sample("resuming",pendingCount());
                    for(var mode:ChargeMode.values()) drain(mode);
                    fault("before_send",before,observed,disabled,sample("backlog",pendingCount()));
                    failures.add(pilot.finish());
                    pilot.replayExtension();
                    ensureLive(System.currentTimeMillis(),expiresAtMs);
                }
                return Map.of("watermarks",marks(),"refs",refs());
            }
            case "read" -> {
                return Map.of("restored",inventory(false),"run",run(),"faults",failures,"resumed",resumed);
            }
            default -> throw new IllegalArgumentException();
        }
    }
}
