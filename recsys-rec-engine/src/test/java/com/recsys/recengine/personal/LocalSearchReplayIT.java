package com.recsys.recengine.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.personal.Preferences;
import com.recsys.content.Item;
import com.recsys.content.TitleDictionary;
import com.recsys.content.persistence.mapper.ItemCatalogMapper;
import com.recsys.content.persistence.model.CatalogTable;
import com.recsys.embedding.EmbeddingProperties;
import com.recsys.embedding.LocalBgeEmbeddingClient;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.recall.*;
import com.recsys.recall.execution.SearchExecution;
import com.recsys.recall.persistence.mapper.derived.PublishedVectorMapper;
import com.recsys.recengine.content.ContentGateway;
import com.zaxxer.hikari.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;

/** 显式指定时才运行。只读隔离快照和本机 BGE，输出不带原词的分组结果。 */
class LocalSearchReplayIT {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String DATA="30475b0983e793953d9cc179b3d1898509f5d43bea59a42acb01e19963810bf8";
    private static final String SCOPE="local48";
    private static final int K=100;
    record Case(String group,String query,List<Long> truth,String family) {}
    record Measurement(List<Long> ids,long us) {}
    record Row(String group,String family,List<Long> truth,Measurement english,Measurement lexical,
               Measurement semantic,Measurement fusion,Measurement rerank) {}

    @Test void sameQueriesAndApprovedArtifactsAcrossArms() throws Exception {
        Path dir=Path.of(System.getenv("PROBE_PAIR_DIR"));
        String pin=System.getenv("PROBE_PAIR_SHA");
        assertThatThrownBy(()->CrossEncoderReranker.load(dir,"0".repeat(64),SCOPE,DATA)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->CrossEncoderReranker.load(dir,pin,"foreign",DATA)).isInstanceOf(IllegalArgumentException.class);
        var config=new HikariConfig();
        config.setJdbcUrl(System.getenv("DATASET_JDBC_URL"));
        config.setUsername(System.getenv("DATASET_DB_USER"));
        config.setPassword(System.getenv("DATASET_DB_PASSWORD"));
        config.setReadOnly(true);
        config.setMaximumPoolSize(4);
        config.setConnectionInitSql("SET hnsw.ef_search=200; SET statement_timeout=2000");
        try(var db=new HikariDataSource(config);var model=CrossEncoderReranker.load(dir,pin,SCOPE,DATA)) {
            var sql=new SqlSessionTemplate(SpringSqlSessions.create(db,"classpath*:mapper/content/primary/**/*.xml"));
            var derived=new SqlSessionTemplate(SpringSqlSessions.create(db,"classpath*:mapper/recall/derived/PublishedVectorMapper.xml"));
            var dictionary=new TitleDictionary(sql,CatalogTable.OWNED,new TitleDictionary.Key(SCOPE,"searchlab1"),DATA);
            var head=dictionary.current();
            assertThat(head.digest()).isEqualTo(System.getenv("PROBE_SEARCH_FINAL"));
            var titles=new HashMap<Long,Item>();
            new JdbcTemplate(db).query("SELECT item_id,title,category FROM search_lab.item",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs->{
                        long id=rs.getLong(1);
                        titles.put(id,new Item(id,rs.getString(2),rs.getString(3),List.of(),"",1));
                    });
            assertThat(titles).hasSize(9742);
            String labels=System.getenv("PROBE_SEARCH_LABELS");
            assertThat(labels).matches("[0-9a-f]{64}");
            var bytes=Files.readAllBytes(Path.of(System.getenv("PROBE_DICTIONARY"),labels+".json"));
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))).isEqualTo(labels);
            var cases=JSON.readValue(bytes,Case[].class);
            assertThat(cases).hasSize(79);
            new ApplicationContextRunner().withUserConfiguration(LocalBgeEmbeddingClient.class)
                    .withBean(EmbeddingProperties.class,EmbeddingProperties::new)
                    .withPropertyValues("recsys.embedding.provider=local")
                    .run(ctx->{
                        var client=ctx.getBean(LocalBgeEmbeddingClient.class);
                        assertThat(client.localOnly() && client.isReady()).isTrue();
                        var index=new PublishedVectorIndex(derived.getMapper(PublishedVectorMapper.class),client,SCOPE,DATA,
                                1537799250L,System.getenv("PROBE_VECTOR_SHA256"));
                        replay(cases,titles,sql.getMapper(ItemCatalogMapper.class),dictionary,index,model);
                    });
            assertThat(dictionary.current()).isEqualTo(head);
        }
    }

    private void replay(Case[] cases,Map<Long,Item> titles,ItemCatalogMapper original,TitleDictionary dictionary,
                        PublishedVectorIndex index,CrossEncoderReranker model) throws Exception {
        var meters=new SimpleMeterRegistry();
        var all=new ArrayList<Row>();
        var person=new PersonalRanking(new Preferences.Snapshot(1,0,false,false,false,List.of()),Set::copyOf);
        var source=new SearchPipeline.Semantic(index.revision().version(),(q,k)->
                index.byLocalQuery(q,k,SCOPE,DATA,.64).stream().map(i->i.itemId()).toList());
        var pair=new SearchPipeline.Reranker(model.pin(),model::predict);
        ContentGateway content=ids->titles;
        try(var workers=new SearchExecution(meters)) {
            var lexical=new SearchPipeline(dictionary,workers,null,null,content,policy(0,0));
            var fusion=new SearchPipeline(dictionary,workers,source,null,content,policy(.8,0));
            var rerank=new SearchPipeline(dictionary,workers,source,pair,content,policy(.8,32));
            // 四种策略先使用不计入样本的独立查询初始化模型、预编译和连接。
            query("预热词",rerank,person);
            for(Case c:cases) {
                String q=c.query;
                var english=measure(()->original.lexicalSearch(CatalogTable.OWNED,q,K).stream().map(i->i.itemId()).toList());
                var word=measure(()->query(q,lexical,person));
                var semantic=measure(()->source.reader().apply(q,K));
                var combined=measure(()->query(q,fusion,person));
                var ordered=measure(()->query(q,rerank,person));
                if(Set.of("en-exact","zh-title","zh-variant","pinyin","initials").contains(c.group)) {
                    for(var arm:List.of(word,combined,ordered))
                        assertThat(arm.ids).as(c.family).startsWith(c.truth.getFirst());
                }
                if(c.group.equals("negative"))
                    for(var arm:List.of(word,combined,ordered)) assertThat(arm.ids).isEmpty();
                all.add(new Row(c.group,c.family,c.truth,english,word,semantic,combined,ordered));
            }
        } finally { meters.close(); }
        Files.write(Path.of("target","local-search-replay.json"),JSON.writeValueAsBytes(all));
    }

    private static SearchPipeline.Policy policy(double semantic,int n) {
        return new SearchPipeline.Policy(new SearchFusion.Policy(60,1,semantic,1,K,n),2500,2000,300);
    }
    private static List<Long> query(String text,SearchPipeline pipeline,PersonalRanking person) {
        var d=pipeline.search(text,50,"lab",person,null);
        pipeline.confirm(d);
        assertThat(d.result().scoring().served()).as("不得把通道降级当作完整消融结果，词法 %s，语义 %s，精排 %s",
                d.lexical(),d.semantic(),d.rerank()).isEqualTo(d.result().scoring().requested());
        return d.result().response().items().stream().map(i->i.itemId()).toList();
    }
    private static Measurement measure(Supplier<List<Long>> work) {
        long start=System.nanoTime();
        var ids=work.get();
        return new Measurement(ids,(System.nanoTime()-start)/1000);
    }
}
