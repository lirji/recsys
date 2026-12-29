package com.recsys.recengine.personal;

import com.recsys.common.dto.*;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.query.QueryUnderstandingService;
import com.recsys.common.rank.RankedItem;
import com.recsys.common.recall.*;
import com.recsys.content.Item;
import com.recsys.content.TitleDictionary;
import com.recsys.content.persistence.model.CatalogTable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.nio.file.*;
import java.security.MessageDigest;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.rank.*;
import com.recsys.recengine.*;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.coldstart.ColdStartDetector;
import com.recsys.recengine.experiment.*;
import com.recsys.recengine.filter.SeenItemsFilter;
import com.recsys.recengine.rerank.RerankRouter;
import com.recsys.user.PreferenceService;
import com.recsys.user.persistence.mapper.PreferenceMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.mockito.Mockito.*;

/** 固定候选与排序端口，其余走实际编排、权限、签发和冻结。仅在本次容器的空库中建实例。 */
public record AuthorizedEngineFixture(PreferenceService users,VerifiedNaturalDeliveryService service,
                                      PersonalSearchService search, ImageQueryService images) {
    /** 同一主体和应用的来源指纹进入用户、内容与可见政策，禁止全局测试豁免。 */
    public static AuthorizedEngineFixture prepare(PostgreSQLContainer<?> pg,PersonalIdentity p,
            LettuceConnectionFactory connection,Path dir) throws Exception {
        var ds=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        var db=new JdbcTemplate(ds);
        db.execute("""
                CREATE TABLE app_user(user_id bigint PRIMARY KEY);
                COMMENT ON TABLE app_user IS '隔离的已授权用户';
                COMMENT ON COLUMN app_user.user_id IS '内部用户号';
                INSERT INTO app_user VALUES(7);
                CREATE TABLE item (item_id bigint PRIMARY KEY,title text NOT NULL,category text);
                COMMENT ON TABLE item IS '隔离内容';
                COMMENT ON COLUMN item.item_id IS '物品';
                COMMENT ON COLUMN item.title IS '目录原名';
                COMMENT ON COLUMN item.category IS '类别';
                INSERT INTO item VALUES (42,'Night train','Travel'),(43,'Morning flight','Travel')
                """);
        for(String path:List.of("db/preferences/V001__preference.sql","db/personal-delivery/V001__personal_delivery.sql",
                "db/search/V001__aliases.sql","db/search/V002__title_dictionary.sql","db/personal-delivery/V004__search_decision.sql")) {
            db.execute(new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
        }
        var session=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/*/primary/**/*.xml"));
        var users=new PreferenceService(session.getMapper(PreferenceMapper.class),ds,p.scope(),true);
        db.update("""
                INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,write_rules,measure,
                           valid_until,soft_ttl_seconds,block_ttl_seconds,soft_permille)
                VALUES(?,?,?,7,'test-only',true,true,true,now()+interval '30 minutes',3600,0,500)
                """,p.scope(),p.subject(),p.source());
        db.update("""
                INSERT INTO personal_delivery_v1.policy(scope,source,version,traffic,approval,ratio,duration_ms,ttl_ms,active,allow_search)
                VALUES(?,?,'natural-text-v1','ISOLATED','test-only',5000,1000,300000,true,true)
                """,p.scope(),p.source());
        db.update("""
                INSERT INTO personal_delivery_v1.content_grant(scope,source,item_id,approval,valid_until,enabled)
                VALUES(?,?,42,'test-only',now()+interval '30 minutes',true)
                """,p.scope(),p.source());
        var experiments=mock(ExperimentService.class);
        when(experiments.freeze(null)).thenReturn(experiments);
        when(experiments.freeze("v1")).thenReturn(experiments);
        when(experiments.pinnedVersion()).thenReturn("v1");
        when(experiments.assign(7,"feed")).thenReturn(new ExperimentDecision());
        var content=mock(ContentGateway.class);
        var ids=List.of(42L);
        when(content.requiredItems(ids)).thenReturn(Map.of(42L,new Item(42,"Night train","Travel",List.of(),"A test journey",1)));
        var recall=mock(RecallService.class);
        when(recall.recall(any())).thenReturn(List.of(new RecallItem(42,1,RecallChannel.HOT)));
        var pre=mock(PreRankService.class);
        when(pre.preRank(eq(7L),eq(ids),anyMap(),eq("feed"))).thenReturn(ids);
        var ranks=mock(RankRouter.class);
        when(ranks.rankWithEvidence(7,ids,"feed",null)).thenReturn(new RankRouter.Decision(
                List.of(new RankedItem(42,.5,Map.of())),"rule","rule","ok","v1"));
        var reranks=mock(RerankRouter.class);
        when(reranks.rerank(anyString(),anyList(),any())).thenReturn(List.of(new RecommendItem(42,.5,List.of("HOT"),"reason")));
        var trace=mock(TraceIds.class);
        when(trace.current()).thenReturn("browser");
        var rank=new RecommendOrchestrator(recall,ranks,pre,mock(ShadowRankRunner.class),content,mock(RecCache.class),
                new RecEngineProperties(),experiments,reranks,mock(ExposureLogger.class),mock(ColdStartDetector.class),
                mock(SeenItemsFilter.class),mock(QueryUnderstandingService.class),mock(PersonalizationScorer.class),
                mock(RecScoreCalibrator.class),mock(FtrlScorer.class),mock(BanditScorer.class),mock(DynamicTuningService.class),
                trace,new SimpleMeterRegistry());
        // 字典与图片索引复用本次主体范围。第二个物品没有分发授权，不能因图像命中越权。
        String data="d".repeat(64);
        db.update("""
                INSERT INTO search_v2.dictionary(scope,generation,dataset,approval,tokenizer,digest,valid_until)
                VALUES(?,'lab',?,'test-only','title-grams-v1',?,now()+interval '30 minutes')
                """,p.scope(),data,"0".repeat(64));
        var key=new TitleDictionary.Key(p.scope(),"lab");
        var writer=new TitleDictionary(session,CatalogTable.OWNED,key,data);
        var word=new TitleDictionary.Word("zh","translation","夜间列车","test-only",true);
        writer.synchronize(new TitleDictionary.Change(key,data,"test-only",1,"0".repeat(64),
                List.of(new TitleDictionary.Document(42,false,List.of(word)))),"1".repeat(64));
        db.update("UPDATE search_v2.dictionary SET active=true WHERE scope=?",p.scope());
        var store=new PersonalDeliveryStore(session);
        var search=new PersonalSearchService(session,store,users,content,new StringRedisTemplate(connection),
                new SimpleMeterRegistry(),null,p.scope(),"lab",data,"db",false,true,true,false,.64,false,"","");
        var samples=Files.writeString(dir.resolve("samples.json"),"""
                {"schema":1,"source":"SYNTHETIC_ONLY","scope":"%s","dataset":"%s","space":"lab-rgb-16x16-l2-v1",
                 "expiresAt":%d,"intended":2,"catalogSize":2,
                 "slots":[{"itemId":42,"pattern":"SEA"},{"itemId":43,"pattern":"SUN"}]}
                """.formatted(p.scope(),data,System.currentTimeMillis()+600000));
        var pin=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(samples)));
        var images=new ImageQueryService(search,p.scope(),data,samples.toString(),pin,90);
        return new AuthorizedEngineFixture(users,new VerifiedNaturalDeliveryService(
                store,users,experiments,rank,content,true,false),search,images);
    }
}
