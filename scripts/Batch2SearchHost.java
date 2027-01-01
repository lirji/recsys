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

    Batch2SearchHost(Path directory) throws Exception {
        root=directory;
        String port=System.getenv("PGPORT");
        if(!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException();
        url="jdbc:postgresql://127.0.0.1:"+port+"/postgres?connectTimeout=3&socketTimeout=30";
        user=System.getenv("PGUSER");
        password=System.getenv("PGPASSWORD");
        var source=new DriverManagerDataSource(url,user,password);
        db=new JdbcTemplate(source);
        sessions=new SqlSessionTemplate(SpringSqlSessions.create(source,"classpath*:mapper/content/primary/**/*.xml"));
        db.execute("""
            CREATE TABLE item(item_id bigint PRIMARY KEY,title text NOT NULL,category text NOT NULL);
            COMMENT ON TABLE item IS '隔离合成目录';
            COMMENT ON COLUMN item.item_id IS '测试物品编号';
            COMMENT ON COLUMN item.title IS '目录标题';
            COMMENT ON COLUMN item.category IS '目录分类';
            """);
        for(var script:List.of("V001__aliases.sql","V002__title_dictionary.sql"))
            db.execute(new ClassPathResource("db/search/"+script).getContentAsString(StandardCharsets.UTF_8));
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
        var allowed=person.eligible(candidates);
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

    /** 固定允许的本地场景，拒绝由外部指定宿主类。 */
    public static void main(String[] args) throws Exception {
        var host=new Batch2SearchHost(Path.of(args[1]));
        if("dictionary".equals(args[0])) host.experiment();
        else if("holdout".equals(args[0])) host.holdout();
        else throw new IllegalArgumentException();
    }
}
