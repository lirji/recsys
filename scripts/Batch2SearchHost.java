package com.recsys.recengine.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.PublicErrorException;
import com.recsys.content.TitleDictionary;
import com.recsys.content.persistence.model.CatalogTable;
import com.recsys.offline.TitleDictionaryJob;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.query.SearchRelevanceScorer;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.SQLException;
import java.util.*;
import com.recsys.recall.PublishedVectorIndex;
import com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper;
import com.recsys.recall.CrossEncoderReranker;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.offline.DatasetVectorsJob;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.security.*;
import com.recsys.platform.web.GlobalExceptionHandler;
import com.recsys.recengine.experiment.ExperimentService;
import com.recsys.user.PreferenceService;
import com.recsys.user.persistence.mapper.PreferenceMapper;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import java.security.MessageDigest;
import com.recsys.common.personal.Preferences;
import com.recsys.content.Item;
import com.recsys.content.persistence.mapper.ItemCatalogMapper;
import com.recsys.recall.SearchFusion;
import com.recsys.recall.execution.SearchExecution;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.zaxxer.hikari.*;

/** 专项宿主只接受本轮回环库，在空库执行与生产相同的迁移、校验和词典写入。 */
public final class Batch2SearchHost {
    static final ObjectMapper JSON=new ObjectMapper();
    final Path root;
    final String url, user, password;
    final JdbcTemplate db;
    final SqlSessionTemplate sessions;
    final Map<String,String> inputs;
    final String dataset="d".repeat(64);
    final TitleDictionary dictionary;

    Batch2SearchHost(Path directory) throws Exception { this(directory,true); }

    Batch2SearchHost(Path directory,boolean seed) throws Exception {
        root=directory;
        String port=System.getenv("PGPORT");
        if(!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException();
        url="jdbc:postgresql://127.0.0.1:"+port+"/postgres?connectTimeout=3&socketTimeout=30";
        user=System.getenv("PGUSER");
        password=System.getenv("PGPASSWORD");
        var source=new DriverManagerDataSource(url,user,password);
        db=new JdbcTemplate(source);
        sessions=new SqlSessionTemplate(SpringSqlSessions.create(source,"classpath*:mapper/content/primary/**/*.xml"));
        if(seed) {
            db.execute("""
                CREATE TABLE item(item_id bigint PRIMARY KEY,title text NOT NULL,category text NOT NULL);
                COMMENT ON TABLE item IS '隔离合成目录';
                COMMENT ON COLUMN item.item_id IS '测试物品编号';
                COMMENT ON COLUMN item.title IS '目录标题';
                COMMENT ON COLUMN item.category IS '目录分类';
                """);
            for(var script:List.of("V001__aliases.sql","V002__title_dictionary.sql"))
                db.execute(new ClassPathResource("db/search/"+script).getContentAsString(StandardCharsets.UTF_8));
        }
        inputs=JSON.readValue(root.resolve("inputs.json").toFile(),new com.fasterxml.jackson.core.type.TypeReference<>(){});
        dictionary=new TitleDictionary(sessions,CatalogTable.OWNED,new TitleDictionary.Key("test","g1"),dataset);
    }

    void register(String scope,String generation,String data) {
        db.update("""
            INSERT INTO search_v2.dictionary(scope,generation,dataset,approval,tokenizer,digest,valid_until)
            VALUES(?,?,?,'synthetic-lab','title-grams-v1',?,now()+interval '1 hour')
            """,scope,generation,data,"0".repeat(64));
    }

    void load(String name) throws Exception {
        String pin=inputs.get(name);
        String generation=name.equals("old")?"old":"g1";
        boolean chain=name.equals("chain");
        new TitleDictionaryJob(url,user,password,"test","synthetic-lab").run(new DefaultApplicationArguments(
            "--generation="+generation,"--dataset-id="+dataset,
            chain?"--chain-dir="+root:"--change="+root.resolve(pin+".json"),
            (chain?"--chain-sha256=":"--change-sha256=")+pin));
    }

    String reject(String name) throws Exception {
        try { load(name); return "ACCEPTED"; }
        catch(PublicErrorException expected) { return expected.getClass().getSimpleName(); }
    }

    String unavailable() {
        try { dictionary.current(); return "READABLE"; }
        catch(IllegalStateException expected) { return expected.getClass().getSimpleName(); }
    }

    Map<String,Object> snapshot() {
        return db.queryForMap("""
            SELECT revision,digest,
              (SELECT count(*) FROM search_v2.document WHERE generation='g1') AS documents,
              (SELECT count(*) FROM search_alias WHERE generation='g1' AND NOT deleted) AS words,
              (SELECT count(*) FROM search_v2.document WHERE generation='g1' AND deleted) AS deleted,
              (SELECT count(*) FROM search_alias WHERE generation='g1' AND deleted AND display_name IS NULL
                AND NOT suggest) AS cleared
            FROM search_v2.dictionary WHERE generation='g1'
            """);
    }

    List<List<Long>> ranks() {
        var results=new ArrayList<List<Long>>();
        for(String q:List.of("海 上 灯 塔 (２０２１)","Ｓｅａ Ｌｉｇｈｔ","海上灯塔 (2002)","远方书屋","新城公园")) {
            var phrases=dictionary.candidates(q,"zh",false,512).matches().stream().map(m->
                new SearchRelevanceScorer.Phrase(m.itemId(),m.title(),m.locale(),m.kind(),m.norm(),
                        m.display(),m.coverage(),m.suggest())).toList();
            results.add(SearchRelevanceScorer.rank(q,phrases,10,false).stream().map(h->h.phrase().itemId()).toList());
        }
        return results;
    }

    int triggers() {
        return db.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgname='cut_second'",Integer.class);
    }

    /** 水位相同仍要比对每条获准明文，拒绝未完整加载就打开读。 */
    void compareAll() throws Exception {
        var expected=new TreeSet<String>();
        for(String part:List.of("first","last")) {
            var batch=JSON.readValue(root.resolve(inputs.get(part)+".json").toFile(),TitleDictionary.Change.class);
            for(var d:batch.documents()) for(var w:d.words())
                expected.add(d.itemId()+"|"+w.kind()+"|"+w.norm()+"|"+w.text()+"|"+w.reference());
        }
        var actual=db.queryForList("""
            SELECT item_id||'|'||kind||'|'||norm||'|'||display_name||'|'||source
              FROM search_alias WHERE generation='g1' AND NOT deleted
            """,String.class);
        if(!new TreeSet<>(actual).equals(expected) || !inputs.get("last").equals(snapshot().get("digest")))
            throw new IllegalStateException("词典与源不一致");
    }

    void experiment() throws Exception {
        var events=new LinkedHashMap<String,Object>();
        db.execute("INSERT INTO item SELECT i,'Title '||i,'test' FROM generate_series(1,501) i");
        for(String generation:List.of("old","g1")) register("test",generation,dataset);
        load("old");
        db.update("UPDATE search_v2.dictionary SET active=true WHERE generation='old'");
        var reject=new TreeMap<String,String>();
        for(String name:List.of("overflow","tooManyWords")) reject.put(name,reject(name));
        load("chain");
        var full=snapshot();
        load("chain");
        load("last");
        for(String name:List.of("conflict","gap","wrong")) reject.put(name,reject(name));
        String inactive=unavailable();
        compareAll();
        db.execute("ANALYZE item; ANALYZE search_alias; ANALYZE search_v2.gram; ANALYZE search_v2.document");
        var batches=db.queryForList("SELECT count(*) FROM search_v2.document WHERE generation='g1' GROUP BY revision ORDER BY revision",Long.class);
        int max=db.queryForObject("SELECT max(n) FROM (SELECT count(*) n FROM search_alias WHERE generation='g1' GROUP BY item_id) t",Integer.class);
        db.update("UPDATE search_v2.dictionary SET active=(generation='g1')");
        events.put("ready",Map.of("inputs",inputs,"inactive",inactive,"batchSizes",batches,"maxWords",max,
            "full",full,"retry",snapshot(),"reject",reject,"ranks",ranks()));
        // 第二件写入时才终止后端，并要求第一件在当前未提交事务中已更新。
        db.execute("""
            CREATE FUNCTION cut_session() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
              IF NEW.item_id=2 AND NEW.revision=3 AND EXISTS (
                SELECT 1 FROM search_v2.document WHERE generation='g1' AND item_id=1 AND revision=3)
              THEN PERFORM pg_terminate_backend(pg_backend_pid()); END IF;
              RETURN NEW;
            END $$;
            CREATE TRIGGER cut_second BEFORE INSERT ON search_v2.document FOR EACH ROW EXECUTE FUNCTION cut_session();
            """);
        String state="";
        try { load("delta"); }
        catch(RuntimeException error) {
            // 回滚连接已断开时 Spring 包装为回滚异常，原业务异常仍保留实际断线 SQLSTATE。
            Throwable original=error instanceof org.springframework.transaction.TransactionSystemException tx
                ?tx.getOriginalException():error;
            for(Throwable e=original;e!=null;e=e.getCause()) if(e instanceof SQLException sql) state=sql.getSQLState();
            if(state==null || state.isEmpty()) throw error;
        }
        events.put("fault",Map.of("fault","MID_BATCH_DISCONNECT","sqlState",state,
            "trigger",triggers(),"effective","57P01".equals(state)));
        events.put("observed",Map.of("after",snapshot(),"ranks",ranks()));
        db.execute("DROP TRIGGER cut_second ON search_v2.document");
        events.put("disabled",Map.of("trigger",triggers(),"effective",triggers()!=0));
        load("delta");
        var changed=snapshot();
        load("delta");
        String stale=reject("last");
        var retry=snapshot();
        var results=ranks();
        db.update("UPDATE search_v2.dictionary SET valid_until=now() WHERE generation='g1'");
        String revoked=unavailable();
        db.update("UPDATE search_v2.dictionary SET valid_until=now()+interval '1 hour' WHERE generation='g1'");
        events.put("recovered",Map.of("healthy",dictionary.current().digest().equals(inputs.get("delta")),
            "changed",changed,"retry",retry,"ranks",results,"oldBatch",stale,"revoked",revoked,
            "oldDigest",db.queryForObject("SELECT digest FROM search_v2.dictionary WHERE generation='old' AND NOT active",String.class)));
        JSON.writeValue(root.resolve("dictionary-diff.json").toFile(),events);
    }

    final Map<Long,Item> titles=new TreeMap<>();
    final PersonalRanking person=new PersonalRanking(new Preferences.Snapshot(1,0,false,false,false,List.of()),
            ids->Set.copyOf(titles.keySet()));

    /** 检索宿主不读取答案，只装载目录及已冻结的查询。独立装载后核对整个数据摘要。 */
    TitleDictionary preparePool(SqlSessionTemplate sql) throws Exception {
        byte[] bytes=Files.readAllBytes(root.resolve("catalog.json"));
        String snapshot=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if(!snapshot.equals(inputs.get("snapshot"))) throw new IllegalArgumentException();
        var docs=List.of(JSON.readValue(bytes,TitleDictionary.Document[].class));
        var key=new TitleDictionary.Key("test","g1");
        var writer=new TitleDictionary(sql,CatalogTable.OWNED,key,snapshot);
        register("test","g1",snapshot);
        db.execute("""
            ALTER TABLE item ADD COLUMN title_tsv tsvector GENERATED ALWAYS AS (to_tsvector('english', title)) STORED;
            COMMENT ON COLUMN item.title_tsv IS '英文全文索引';
            CREATE INDEX item_terms ON item USING gin(title_tsv)
            """);
        db.batchUpdate("INSERT INTO item(item_id,title,category) VALUES (?,?,'test')",docs,250,(ps,d)->{
            String title=d.words().getFirst().text();
            ps.setLong(1,d.itemId());
            ps.setString(2,title);
            titles.put(d.itemId(),new Item(d.itemId(),title,"test",List.of(),"",1));
        });
        String previous="0".repeat(64);
        for(int i=0;i<docs.size();i+=125) {
            var change=new TitleDictionary.Change(key,snapshot,"synthetic-lab",i/125+1,previous,
                    docs.subList(i,Math.min(i+125,docs.size())));
            previous=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(change)));
            writer.synchronize(change,previous);
        }
        db.execute("ANALYZE item; ANALYZE search_alias; ANALYZE search_v2.gram; ANALYZE search_v2.document");
        if(db.queryForObject("SELECT count(*) FROM search_alias WHERE NOT deleted",Integer.class)
                !=docs.stream().mapToInt(d->d.words().size()).sum()) throw new IllegalStateException();
        db.update("UPDATE search_v2.dictionary SET active=true WHERE digest=?",previous);
        return writer;
    }

    /** 对英文全文和纯语义施加与主流水线一致的许可、标题和显式年份约束。 */
    List<Long> filtered(String q,List<Long> candidates,TitleDictionary index) {
        var allowed=new HashSet<>(person.eligible(candidates));
        if(!allowed.isEmpty() && SearchRelevanceScorer.requiresYear(q)) {
            var phrases=index.candidates(q,"zh",false,400).matches().stream().map(SearchPipeline::phrase).toList();
            var eligible=new HashSet<Long>();
            SearchRelevanceScorer.rank(q,phrases,100,false).forEach(h->eligible.add(h.phrase().itemId()));
            allowed.retainAll(eligible);
        }
        return candidates.stream().distinct().filter(allowed::contains).filter(i->titles.containsKey(i)
                && person.preferences().weight(i,titles.get(i).category())>0).limit(10).toList();
    }

    void holdout() throws Exception {
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        var metrics=new SimpleMeterRegistry();
        try(var ds=new HikariDataSource(config);var workers=new SearchExecution(metrics)) {
            var sql=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/content/primary/**/*.xml"));
            var index=preparePool(sql);
            var head=index.current();
            var english=sql.getMapper(ItemCatalogMapper.class);
            var lexical=new SearchPipeline(index,workers,null,null,ids->titles,
                    new SearchPipeline.Policy(new SearchFusion.Policy(60,1,0,1,100,0),700,500,75));
            var rows=new ArrayList<Object>();
            for(String line:Files.readAllLines(root.resolve("queries.jsonl"))) {
                var row=JSON.readTree(line);
                String id=row.get("queryId").asText(), q=row.get("query").asText();
                if(!row.get("snapshot").asText().equals(head.dataset())) throw new IllegalArgumentException();
                for(String arm:List.of("english","lexical")) {
                    List<Long> ids=List.of();
                    String status="ok";
                    long start=System.nanoTime();
                    try {
                        if(arm.equals("english")) {
                            var result=english.lexicalSearch(CatalogTable.OWNED,q,100);
                            ids=filtered(q,result.stream().map(r->r.itemId()).toList(),index);
                        } else {
                            var d=lexical.search(q,10,"sandbox",person,null);
                            lexical.confirm(d);
                            ids=d.result().response().items().stream().map(i->i.itemId()).toList();
                        }
                    } catch(RuntimeException failure) {
                        status=(System.nanoTime()-start>=500000000L)?"timeout":"error";
                    }
                    long us=(System.nanoTime()-start)/1000;
                    rows.add(Map.of("queryId",id,"arm",arm,"status",status,"us",us,
                            "items",ids.stream().map(String::valueOf).toList()));
                }
            }
            if(!index.current().equals(head)) throw new IllegalStateException();
            JSON.writeValue(root.resolve("raw.json").toFile(),Map.of("head",head,"rows",rows));
        } finally { metrics.close(); }
    }

    final PersonalIdentity subject=PersonalIdentity.fromClaims("test","issuer","org","a","client",null);
    final AtomicReference<Runnable> duringLookup=new AtomicReference<>();
    final AtomicInteger delayed=new AtomicInteger();
    volatile boolean pause;
    MockMvc http;
    StringRedisTemplate limiter;

    /** 注入点在候选鉴权之后，最后一次权限检查之前。不替换实际查询及服务判断。 */
    Map<Long,Item> lookup(List<Long> ids) {
        Runnable action=duringLookup.getAndSet(null);
        if(action!=null) action.run();
        if(pause) {
            delayed.incrementAndGet();
            try {
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                while(pause && System.nanoTime()<until) {
                    try { Thread.sleep(10); } catch(InterruptedException ignored) { /* 模拟不能取消的下游 */ }
                }
            } finally { delayed.decrementAndGet(); }
        }
        return titles;
    }

    void personalSetup() throws Exception {
        db.execute("""
            CREATE TABLE app_user(user_id bigint PRIMARY KEY);
            COMMENT ON TABLE app_user IS '合成绑定';
            COMMENT ON COLUMN app_user.user_id IS '合成主体';
            INSERT INTO app_user VALUES(1)
            """);
        for(String name:List.of("preferences/V001__preference.sql","personal-delivery/V001__personal_delivery.sql",
                "personal-delivery/V004__search_decision.sql"))
            db.execute(new ClassPathResource("db/"+name).getContentAsString(StandardCharsets.UTF_8));
        db.update("""
            INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,write_rules,measure,
                valid_until,soft_ttl_seconds,block_ttl_seconds,soft_permille)
            VALUES('test',?,?,1,'lab',true,true,true,now()+interval '1 hour',3600,0,500)
            """,subject.subject(),subject.source());
        db.update("""
            INSERT INTO personal_delivery_v1.policy(scope,source,version,traffic,approval,ratio,duration_ms,ttl_ms,active,allow_search)
            VALUES('test',?,'sandbox','ISOLATED','synthetic-lab',5000,1000,300000,true,true)
            """,subject.source());
        db.update("""
            INSERT INTO personal_delivery_v1.content_grant(scope,source,item_id,approval,valid_until,enabled)
            SELECT 'test',?,item_id,'lab',now()+interval '1 hour',true FROM item
            """,subject.source());
    }

    /** 撤权不可逆，恢复必须下发新的隔离版本，旧政策保留。 */
    void renewPolicy() {
        db.update("""
            INSERT INTO personal_delivery_v1.policy(scope,source,version,traffic,approval,ratio,duration_ms,ttl_ms,active,allow_search)
            VALUES('test',?,?,'ISOLATED','synthetic-lab',5000,1000,300000,true,true)
            """,subject.source(),UUID.randomUUID().toString());
    }

    record Reply(int status,List<String> kinds,String version,int count,int exact,int invalid) {}

    /** MockMvc 只模拟安全上下文和 HTTP 传输，执行真实请求解码、搜词、限流和交付。 */
    Reply call(String prefix,int limit,boolean issue,String expected) throws Exception {
        var auth=UsernamePasswordAuthenticationToken.authenticated(subject.subject(),null,
            List.of(new SimpleGrantedAuthority("ROLE_PERSONAL")));
        auth.setDetails(subject.scene());
        SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            var request=issue?put("/api/me/deliveries/"+UUID.randomUUID()):post("/api/me/suggestions");
            var body=issue?Map.of("scene","SEARCH","query",prefix,"size",3):
                Map.of("prefix",prefix,"locale","zh","limit",limit);
            var response=http.perform(request.contentType("application/json").content(JSON.writeValueAsBytes(body)))
                .andReturn().getResponse();
            int code=response.getStatus();
            if(code!=200) return new Reply(code,List.of(),"",0,0,0);
            var json=JSON.readTree(response.getContentAsByteArray());
            var values=json.path(issue?"items":"suggestions");
            var kinds=new ArrayList<String>();
            var seen=new HashSet<String>();
            int exact=0,invalid=0;
            if(!values.isArray() || !"no-store".equals(response.getHeader("Cache-Control"))) invalid++;
            for(var value:values) {
                String label=value.path(issue?"itemId":"text").asText();
                if(!issue) {
                    kinds.add(value.path("kind").asText());
                    if(value.size()!=2 || label.contains("私密") || !seen.add(label)) invalid++;
                }
                if(label.equals(expected)) exact=issue?1:seen.size();
            }
            return new Reply(code,kinds,json.path("dictionaryVersion").asText(),values.size(),exact,invalid);
        } finally { SecurityContextHolder.clearContext(); }
    }

    int suggestStatus() throws Exception {
        return call("海上",6,false,"").status();
    }

    Map<String,Object> counts() {
        return db.queryForMap("""
            SELECT (SELECT count(*) FROM personal_delivery_v1.delivery) AS deliveries,
                   (SELECT count(*) FROM personal_delivery_v1.delivery_snapshot) AS snapshots,
                   (SELECT count(*) FROM personal_delivery_v1.search_attempt) AS attempts
            """);
    }

    Map<String,Object> suggestions() throws Exception {
        var rows=new LinkedHashMap<String,Object>();
        rows.put("before",counts());
        var cases=JSON.readTree(root.resolve("prefixes.json").toFile());
        for(var entry:cases) rows.put(entry.get("group").asText(),
            call(entry.get("prefix").asText(),6,false,entry.get("target").asText()));
        Thread.sleep(1050);
        rows.put("blank",call(" ",6,false,""));
        rows.put("long",call("海".repeat(65),6,false,""));
        rows.put("small",call("海",0,false,""));
        rows.put("large",call("海",11,false,""));
        rows.put("duplicate",call("海上",10,false,"海上灯塔"));
        rows.put("short",call("海错",6,false,""));
        rows.put("correction",call("海上灯错",6,false,"海上灯塔"));
        rows.put("private",call("私密",6,false,""));
        db.update("UPDATE personal_delivery_v1.content_grant SET enabled=false WHERE item_id=10");
        rows.put("denied",call("海上",6,false,""));
        db.update("UPDATE personal_delivery_v1.content_grant SET enabled=true WHERE item_id=10");
        db.update("""
            INSERT INTO preferences_v1.preference_rule(scope,subject,rule_id,kind,target_type,target_id,active,permille,version)
            VALUES('test',?,?,'BLOCK_ITEM','ITEM','10',true,0,1)
            """,subject.subject(),UUID.randomUUID());
        db.update("UPDATE preferences_v1.preference_head SET revision=revision+1");
        rows.put("blocked",call("海上",6,false,""));
        db.update("UPDATE preferences_v1.preference_rule SET active=false");
        db.update("UPDATE preferences_v1.preference_head SET revision=revision+1");
        db.update("UPDATE personal_delivery_v1.content_grant SET valid_until=now() WHERE item_id=10");
        rows.put("expired",call("海上",6,false,""));
        db.update("UPDATE personal_delivery_v1.content_grant SET valid_until=now()+interval '1 hour' WHERE item_id=10");
        db.update("UPDATE personal_delivery_v1.policy SET active=false,revoked=true");
        rows.put("revoked",suggestStatus());
        renewPolicy();
        rows.put("after",counts());
        rows.put("corrected",call("海上灯塔",3,true,"10"));
        rows.put("empty",call("无对应片名",3,true,""));
        rows.put("afterSubmit",counts());
        return rows;
    }

    /** 使用真实 Redis 的过期窗。跨窗观测保留并另起一次，禁止预写限额计数。 */
    List<Object> window(boolean issue,int max) throws Exception {
        String key="me:search:"+PersonalIdentity.reference("search-limit","test",subject.source(),subject.subject(),
                issue?"delivery":"suggest");
        var runs=new ArrayList<Object>();
        for(int trial=0;trial<3;trial++) {
            Thread.sleep(1050);
            var statuses=new ArrayList<Integer>();
            long start=System.nanoTime();
            for(int i=0;i<=max;i++) statuses.add(call("海上",6,issue,"").status());
            String end=limiter.opsForValue().get(key);
            long ms=(System.nanoTime()-start)/1000000;
            runs.add(Map.of("statuses",statuses,"elapsed",ms,"counter",String.valueOf(end)));
            if(ms<1000 && String.valueOf(max+1).equals(end)) break;
        }
        return runs;
    }

    Map<String,Object> races(LettuceConnectionFactory connection) throws Exception {
        var trace=new LinkedHashMap<String,Object>();
        var states=new LinkedHashMap<String,Object>();
        states.put("initial",suggestStatus());
        duringLookup.set(()->db.update("UPDATE search_v2.dictionary SET active=false"));
        states.put("switched",suggestStatus());
        db.update("UPDATE search_v2.dictionary SET active=true");
        duringLookup.set(()->db.update("UPDATE personal_delivery_v1.content_grant SET enabled=false WHERE item_id=10"));
        states.put("withdrawn",suggestStatus());
        db.update("UPDATE personal_delivery_v1.content_grant SET enabled=true");
        duringLookup.set(()->db.update("UPDATE preferences_v1.preference_head SET revision=revision+1"));
        states.put("preference",suggestStatus());
        duringLookup.set(()->db.update("UPDATE personal_delivery_v1.policy SET active=false,revoked=true"));
        states.put("inFlight",suggestStatus());
        states.put("revoked",suggestStatus());
        renewPolicy();
        states.put("afterRace",counts());
        Thread.sleep(1050);
        pause=true;
        try(var threads=Executors.newFixedThreadPool(2)) {
            long start=System.nanoTime();
            var first=threads.submit(this::suggestStatus);
            var second=threads.submit(this::suggestStatus);
            long deadline=start+TimeUnit.SECONDS.toNanos(2);
            while(delayed.get()<2 && System.nanoTime()<deadline) Thread.sleep(3);
            states.put("slots",delayed.get());
            states.put("exhausted",suggestStatus());
            states.put("timeout",List.of(first.get(),second.get()));
            states.put("timeoutMs",(System.nanoTime()-start)/1000000);
            states.put("stillBusy",delayed.get());
        } finally { pause=false; }
        states.put("suggestionWindow",window(false,8));
        states.put("deliveryWindow",window(true,4));
        Thread.sleep(1050);
        states.put("reset",suggestStatus());
        trace.put("ready",states);
        connection.stop();
        trace.put("fault",Map.of("fault","REDIS_DISCONNECTED","effective",!connection.isRunning(),
                "clientRunning",connection.isRunning()));
        trace.put("observed",Map.of("status",suggestStatus()));
        connection.start();
        trace.put("disabled",Map.of("effective",!connection.isRunning(),"clientRunning",connection.isRunning()));
        int status=suggestStatus();
        trace.put("recovered",Map.of("healthy",status==200,"status",status));
        return trace;
    }

    void personal(String scenario) throws Exception {
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(8);
        var metrics=new SimpleMeterRegistry();
        var redis=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("REDIS_PORT")));
        redis.afterPropertiesSet();
        limiter=new StringRedisTemplate(redis);
        try(var ds=new HikariDataSource(config)) {
            var sql=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/*/primary/**/*.xml"));
            preparePool(sql);
            personalSetup();
            var users=new PreferenceService(sql.getMapper(PreferenceMapper.class),ds,"test",true);
            var store=new PersonalDeliveryStore(sql);
            var experiment=mock(ExperimentService.class);
            when(experiment.freeze(null)).thenReturn(experiment);
            when(experiment.pinnedVersion()).thenReturn("version-1");
            var delivery=new VerifiedNaturalDeliveryService(store,users,experiment,null,this::lookup,true,false);
            var secrets=new AuthProperties();
            secrets.setInternalSecret(UUID.randomUUID().toString());
            var access=new PersonalAccess(secrets,"test");
            try(var pilot=new PersonalSearchService(sql,store,users,this::lookup,limiter,metrics,null,"test","g1",
                    inputs.get("snapshot"),"db",false,true,true,false,.64,false,"","")) {
                delivery.configureSearch(pilot);
                http=MockMvcBuilders.standaloneSetup(new PersonalSearchController(access,pilot),
                    new PersonalDeliveryController(access,delivery,users)).setControllerAdvice(new GlobalExceptionHandler()).build();
                suggestStatus();
                Thread.sleep(1050);
                JSON.writeValue(root.resolve("suggestions.json").toFile(),
                    "suggest".equals(scenario)?suggestions():races(redis));
            }
        } finally { redis.destroy(); metrics.close(); }
    }

    /** 专用合成视图不冒充 MovieLens。发布步骤使用真实 V002、离线编码器和画像作业。 */
    PublishedVectorIndex publish(HikariDataSource ds,LocalBgeEmbeddingClient encoder,EmbeddingProperties props)
            throws Exception {
        String pin=inputs.get("snapshot");
        if(titles.keySet().stream().anyMatch(id->id<73000001 || id>74000360))
            throw new IllegalArgumentException("向量仅限合成目录");
        db.execute("""
            CREATE SCHEMA training_v1;
            CREATE TABLE training_v1.dataset_batch(dataset_id text PRIMARY KEY, scope text, state text,
              movie_count integer, cutoff_seconds bigint);
            COMMENT ON TABLE training_v1.dataset_batch IS '隔离合成向量源';
            COMMENT ON COLUMN training_v1.dataset_batch.dataset_id IS '目录摘要';
            COMMENT ON COLUMN training_v1.dataset_batch.scope IS '隔离范围';
            COMMENT ON COLUMN training_v1.dataset_batch.state IS '合成目录冻结状态';
            COMMENT ON COLUMN training_v1.dataset_batch.movie_count IS '冻结目录总量';
            COMMENT ON COLUMN training_v1.dataset_batch.cutoff_seconds IS '测试截点';
            CREATE VIEW training_v1.published_movie AS
              SELECT dataset_id,(row_number() over(order by item_id))::integer row_no,item_id,title,category genres
                FROM item CROSS JOIN training_v1.dataset_batch WHERE state='PUBLISHED';
            CREATE VIEW training_v1.published_rating AS
              SELECT dataset_id,1::bigint user_id, item_id,4.5 rating,1::bigint event_seconds
                FROM training_v1.published_movie WHERE row_no=1;
            """);
        db.update("INSERT INTO training_v1.dataset_batch VALUES(?,'test','PUBLISHED',?,1537799250)",pin,titles.size());
        db.execute(new ClassPathResource("db/dataset/V002__vectors.sql").getContentAsString(StandardCharsets.UTF_8));
        new DatasetVectorsJob(url,user,password,encoder,props).run(new DefaultApplicationArguments(
            "--scope=test","--dataset-id="+pin,"--cutoff-seconds=1537799250","--item-budget="+titles.size()));
        var sql=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/recall/derived/PublishedVectorMapper.xml"));
        String version=db.queryForObject("SELECT version FROM training_v1.vector_release WHERE published_at IS NOT NULL",String.class);
        return new PublishedVectorIndex(sql.getMapper(PublishedVectorMapper.class),encoder,"test",pin,1537799250L,version);
    }

    /** 同一分母内五臂只改变检索路与精排，独立计时，失败仍占据原位置。 */
    Map<String,Object> measure(String arm,String q,String id,TitleDictionary index,ItemCatalogMapper original,
            SearchPipeline.Semantic semantic,SearchPipeline pipeline,boolean cold,boolean diagnostic) {
        var row=new LinkedHashMap<String,Object>();
        row.put("arm",arm);
        row.put("queryId",id);
        row.put("cold",cold);
        long start=System.nanoTime();
        var ids=List.<Long>of();
        String status="ok";
        try {
            if("english".equals(arm) || "semantic".equals(arm)) {
                var candidates="english".equals(arm)?original.lexicalSearch(CatalogTable.OWNED,q,100)
                        .stream().map(i->i.itemId()).toList():semantic.reader().apply(q,100);
                ids=filtered(q,candidates,index);
                row.put("routes",List.of(arm));
                if((System.nanoTime()-start)>(diagnostic?2000000000L:500000000L)) { status="timeout"; ids=List.of(); }
            } else {
                var d=pipeline.search(q,10,"sandbox",person,null);
                pipeline.confirm(d);
                row.put("routes",List.of(d.lexical(),d.semantic(),d.rerank()));
                row.put("model",d.modelVersion()!=null);
                row.put("wanted",d.result().scoring().requested());
                row.put("served",d.result().scoring().served());
                if(!d.result().scoring().requested().equals(d.result().scoring().served())) status="fallback";
                ids=d.result().response().items().stream().map(i->i.itemId()).toList();
                row.put("ranks",ids.stream().map(item->{
                    var c=d.ranks().get(item);
                    return List.of(c.lexicalRank(),c.semanticRank());
                }).toList());
            }
        } catch(RuntimeException failure) {
            status=System.nanoTime()-start>=500000000L?"timeout":"error";
            row.put("failure",failure.getClass().getSimpleName());
            ids=List.of();
        }
        row.put("us",(System.nanoTime()-start)/1000);
        row.put("status",status);
        row.put("items",ids.stream().map(String::valueOf).toList());
        return row;
    }

    SearchPipeline pipeline(TitleDictionary index,SearchExecution workers,SearchPipeline.Semantic semantic,
                            SearchPipeline.Reranker reranker,boolean diagnostic) {
        var weights=new SearchFusion.Policy(60,1,semantic==null?0:.8,1,100,reranker==null?0:32);
        var budget=diagnostic?new SearchPipeline.Policy(weights,2500,2000,300):
                new SearchPipeline.Policy(weights,700,500,75);
        return new SearchPipeline(index,workers,semantic,reranker,ids->titles,budget);
    }

    void ablation() throws Exception {
        var settings=new EmbeddingProperties();
        settings.setProvider("local");
        settings.getLocal().setModelPath(System.getenv("BGE_MODEL"));
        settings.getLocal().setVocabPath(System.getenv("BGE_VOCAB"));
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(5);
        var metrics=new SimpleMeterRegistry();
        try(var ds=new HikariDataSource(config);var workers=new SearchExecution(metrics);
            var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext();
            var model=CrossEncoderReranker.load(root.resolve("pair"),inputs.get("model"),"test",inputs.get("snapshot"))) {
            // 条件注解在注册阶段求值，必须先绑定本地提供者。
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "isolated",Map.of("recsys.embedding.provider","local")));
            context.registerBean(EmbeddingProperties.class,()->settings);
            context.registerBean("encoder",LocalBgeEmbeddingClient.class,()->new LocalBgeEmbeddingClient(settings));
            context.refresh();
            var encoder=context.getBean(LocalBgeEmbeddingClient.class);
            if(!encoder.isReady() || !encoder.localOnly()) throw new IllegalStateException();
            var sql=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/content/primary/**/*.xml"));
            var dictionary=preparePool(sql);
            var head=dictionary.current();
            var vectors=publish(ds,encoder,settings);
            var original=sql.getMapper(ItemCatalogMapper.class);
            String revision=vectors.revision().version();
            var semantic=new SearchPipeline.Semantic(revision,(q,k)->vectors.byLocalQuery(q,k,"test",
                    head.dataset(),.64).stream().map(i->i.itemId()).toList());
            var reranker=new SearchPipeline.Reranker(model.pin(),model::predict);
            var result=new LinkedHashMap<String,Object>();
            result.put("head",head);
            result.put("space",encoder.indexSpace());
            result.put("vector",revision);
            result.put("model",model.pin());
            result.put("coverage",db.queryForObject("SELECT count(*) FROM training_v1.item_vector_v2",Integer.class));
            var families=new LinkedHashMap<String,Integer>();
            for(boolean diagnostic:List.of(false,true)) {
                var arms=Map.of("lexical",pipeline(dictionary,workers,null,null,diagnostic),
                    "fusion",pipeline(dictionary,workers,semantic,null,diagnostic),
                    "rerank",pipeline(dictionary,workers,semantic,reranker,diagnostic));
                var rows=new ArrayList<Object>();
                for(String line:Files.readAllLines(root.resolve("queries.jsonl"))) {
                    var query=JSON.readTree(line);
                    String family=query.get("familyId").asText();
                    int shift=families.computeIfAbsent(family,f->families.size())%5;
                    var order=new ArrayList<>(List.of("english","lexical","semantic","fusion","rerank"));
                    Collections.rotate(order,-shift);
                    for(String arm:order)
                        rows.add(measure(arm,query.get("query").asText(),query.get("queryId").asText(),dictionary,
                            original,semantic,arms.get(arm),!diagnostic && rows.size()<5,diagnostic));
                }
                result.put(diagnostic?"diagnostic":"normal",rows);
            }
            if(!head.equals(dictionary.current())) throw new IllegalStateException();
            JSON.writeValue(root.resolve("arms.json").toFile(),result);
        } finally { metrics.close(); }
    }

    /** 冻结真值来自独立测试物品。故障刻意晚于预算完成，核实工作线程真实占用。 */
    void budget() throws Exception {
        var trace=new LinkedHashMap<String,Object>();
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(6);
        var metrics=new SimpleMeterRegistry();
        var working=new AtomicInteger();
        var hold=new CountDownLatch(1);
        var broken=new AtomicBoolean(false);
        try(var ds=new HikariDataSource(config);var workers=new SearchExecution(metrics)) {
            var sql=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/content/primary/**/*.xml"));
            var index=preparePool(sql);
            var source=new SearchPipeline.Semantic("b".repeat(64),(q,k)->{
                if(broken.get()) {
                    working.incrementAndGet();
                    long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
                    try {
                        while(hold.getCount()>0 && System.nanoTime()<end) {
                            try { hold.await(20,TimeUnit.MILLISECONDS); }
                            catch(InterruptedException ignored) { /* 模拟不可取消的本机推理 */ }
                        }
                    } finally { working.decrementAndGet(); }
                }
                return List.of(12L,11L,10L,12L);
            });
            var fusion=pipeline(index,workers,source,null,false);
            var original=sql.getMapper(ItemCatalogMapper.class);
            java.util.function.Function<SearchPipeline,Map<String,Object>> sample=p->
                measure("fusion","海上","gold",index,original,source,p,false,false);
            trace.put("ready",sample.apply(fusion));
            broken.set(true);
            var a=sample.apply(fusion);
            var b=sample.apply(fusion);
            int active=working.get();
            trace.put("fault",Map.of("fault","SEMANTIC_TIMEOUT","active",active,"effective",active==2,
                "first",a,"second",b));
            var observed=new LinkedHashMap<String,Object>();
            observed.put("saturated",sample.apply(fusion));
            db.update("UPDATE search_v2.dictionary SET active=false");
            observed.put("both",sample.apply(fusion));
            broken.set(false);
            hold.countDown();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(working.get()>0 && System.nanoTime()<deadline) Thread.sleep(5);
            observed.put("year",measure("fusion","海上 (2020)","year",index,original,source,fusion,false,false));
            db.update("UPDATE search_v2.dictionary SET active=true");
            var wrong=new TitleDictionary(sql,CatalogTable.OWNED,new TitleDictionary.Key("test","g1"),"0".repeat(64));
            observed.put("version",sample.apply(pipeline(wrong,workers,source,null,false)));
            for(String failure:List.of("nan","short")) {
                var corrupt=new SearchPipeline.Reranker("a".repeat(64),(q,t)->"nan".equals(failure)?
                        Collections.nCopies(t.size(),Double.NaN):List.of(.2));
                observed.put(failure,sample.apply(pipeline(index,workers,source,corrupt,false)));
            }
            trace.put("observed",observed);
            trace.put("disabled",Map.of("active",working.get(),"effective",broken.get()));
            var restored=sample.apply(fusion);
            trace.put("recovered",Map.of("healthy","ok".equals(restored.get("status")),"result",restored));
            JSON.writeValue(root.resolve("budget.json").toFile(),trace);
        } finally { hold.countDown(); metrics.close(); }
    }

    /** 固定允许的本地场景，拒绝由外部指定宿主类。 */
    public static void main(String[] args) throws Exception {
        var host=new Batch2SearchHost(Path.of(args[1]));
        if("dictionary".equals(args[0])) host.experiment();
        else if("holdout".equals(args[0])) host.holdout();
        else if("ablation".equals(args[0])) host.ablation();
        else if("budget".equals(args[0])) host.budget();
        else if(Set.of("suggest","race").contains(args[0])) host.personal(args[0]);
        else throw new IllegalArgumentException();
    }
}
