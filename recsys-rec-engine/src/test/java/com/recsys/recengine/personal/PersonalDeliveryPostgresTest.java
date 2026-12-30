package com.recsys.recengine.personal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.dto.RecommendItem;
import com.recsys.common.dto.RecommendResponse;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.PersonalSession;
import com.recsys.common.personal.PersonalProof;
import com.recsys.common.personal.Preferences.*;
import com.recsys.content.Item;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.security.AuthProperties;
import com.recsys.platform.security.PersonalAccess;
import com.recsys.platform.web.GlobalExceptionHandler;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.rank.RankRouter;
import com.recsys.recengine.RecommendOrchestrator;
import com.recsys.recengine.content.ContentGateway;
import com.recsys.recengine.experiment.ExperimentService;
import com.recsys.recengine.rerank.RerankCandidate;
import com.recsys.user.PreferenceService;
import com.recsys.user.persistence.mapper.PreferenceMapper;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
public class PersonalDeliveryPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    private static final PersonalIdentity PERSON=PersonalIdentity.fromClaims("test","issuer","org","a","client",null);
    private static final PersonalIdentity OTHER=PersonalIdentity.fromClaims("test","issuer","org","b","client",null);
    private static final String PATH="/api/me/";
    private final UUID id=UUID.randomUUID();
    private final VerifiedNaturalDeliveryService.Request req=new VerifiedNaturalDeliveryService.Request(id,"FEED",2,null);
    private final RecommendOrchestrator rank=mock(RecommendOrchestrator.class);
    private final ExperimentService experiment=mock(ExperimentService.class);
    private final ContentGateway content=mock(ContentGateway.class);
    private final AtomicInteger computes=new AtomicInteger();
    private final Map<Long,Item> items=new HashMap<>();
    private final ObjectMapper json=new ObjectMapper();
    private JdbcTemplate db;
    private PreferenceService users;
    private PersonalDeliveryStore store;
    private SqlSessionTemplate session;
    private VerifiedNaturalDeliveryService service;
    private MockMvc http;

    private HikariDataSource ds;

    @BeforeEach void init() throws Exception { init(PG); }

    private void init(PostgreSQLContainer<?> database) throws Exception {
        // 联想会在同一预算内多次核验内容及身份，按宿主方式复用物理连接，保留原请求时限。
        ds=new HikariDataSource();
        ds.setJdbcUrl(database.getJdbcUrl());
        ds.setUsername(database.getUsername());
        ds.setPassword(database.getPassword());
        ds.setMaximumPoolSize(8);
        ds.setMinimumIdle(1);
        db=new JdbcTemplate(ds);
        db.execute("DROP SCHEMA IF EXISTS personal_delivery_v1 CASCADE");
        db.execute("DROP SCHEMA IF EXISTS preferences_v1 CASCADE");
        db.execute("CREATE TABLE IF NOT EXISTS app_user(user_id bigint PRIMARY KEY)");
        db.execute("INSERT INTO app_user VALUES(1),(2) ON CONFLICT DO NOTHING");
        for(String path:List.of("db/preferences/V001__preference.sql","db/personal-delivery/V001__personal_delivery.sql")) {
            db.execute(new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
        }
        session=new SqlSessionTemplate(SpringSqlSessions.create(ds,"classpath*:mapper/*/primary/**/*.xml"));
        users=new PreferenceService(session.getMapper(PreferenceMapper.class),ds,"test",true);
        store=new PersonalDeliveryStore(session);
        for(var p:List.of(PERSON,OTHER)) db.update("""
                INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,write_rules,measure,
                           valid_until,soft_ttl_seconds,block_ttl_seconds,soft_permille)
                VALUES('test',?,?,?,'approved',true,true,true,now()+interval '1 day',3600,0,500)
                """,p.subject(),p.source(),p==PERSON?1:2);
        addPolicy("natural-text-v1",1000);
        for(long n:List.of(10L,11L)) {
            items.put(n,new Item(n,"Title "+n,"Comedy",List.of(),"",1));
            db.update("""
                    INSERT INTO personal_delivery_v1.content_grant(scope,source,item_id,approval,valid_until,enabled)
                    VALUES('test',?,?,'approved',now()+interval '1 day',true)
                    """,PERSON.source(),n);
        }
        when(experiment.freeze(null)).thenReturn(experiment);
        when(experiment.pinnedVersion()).thenReturn("version-1");
        when(content.requiredItems(anyList())).thenReturn(items);
        when(rank.personalCandidates(any(),anyString(),any())).thenAnswer(call->result());
        service=service(true);
        var properties=new AuthProperties();
        properties.setInternalSecret(UUID.randomUUID().toString());
        http=MockMvcBuilders.standaloneSetup(new PersonalDeliveryController(new PersonalAccess(properties,"test"),service,users))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        actor(PERSON);
    }

    private void addPolicy(String version,int duration) {
        db.update("""
                INSERT INTO personal_delivery_v1.policy(scope,source,version,traffic,approval,ratio,duration_ms,ttl_ms,active,allow_search)
                VALUES('test',?,?,'ISOLATED','test-only',5000,?,300000,true,true)
                """,PERSON.source(),version,duration);
    }

    private void actor(PersonalIdentity p) {
        var auth=UsernamePasswordAuthenticationToken.authenticated(p.subject(),null,List.of(new SimpleGrantedAuthority("ROLE_PERSONAL")));
        auth.setDetails(p.scene());
        SecurityContextHolder.getContext().setAuthentication(auth);
    }
    @AfterEach void close(){SecurityContextHolder.clearContext(); if(ds!=null) ds.close();}

    private VerifiedNaturalDeliveryService service(boolean enabled) {
        return new VerifiedNaturalDeliveryService(store,users,experiment,rank,content,enabled,false);
    }
    private RecommendOrchestrator.NaturalCandidates result() {
        computes.incrementAndGet();
        return new RecommendOrchestrator.NaturalCandidates(new RecommendResponse(1,"feed",List.of(
                new RecommendItem(10,.7,List.of("HOT"),"private"),
                new RecommendItem(11,.5,List.of("I2I"),"private")),"trace"),
                "rank:trial","version-1",new RankRouter.Decision(List.of(),"onnx","rule","not_ready","build1"));
    }
    private static PersonalProof.Request proof(PersonalViews.Item item) {
        return new PersonalProof.Request(PERSON,UUID.fromString(item.exposureId()),UUID.fromString(item.receiptRef()));
    }

    /** 仅供 08 显式探针复用。词典与交付放入另一份专属 PG，不在推荐库执行夹具 DDL。 */
    public static void withMixedSearch(org.springframework.data.redis.core.StringRedisTemplate redis,
                                       MixedWork work) throws Exception {
        var fixture=new PersonalDeliveryPostgresTest();
        var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try(var isolated=new PostgreSQLContainer<>("postgres:16-alpine")) {
            isolated.start();
            try {
                fixture.init(isolated);
                fixture.dictionary();
                SecurityContextHolder.clearContext();
                try(var pilot=new PersonalSearchService(fixture.session,fixture.store,fixture.users,fixture.content,
                        redis,meters,null,"test","g1","d".repeat(64),"db",false,true,false,false,.7,false,"","")) {
                    fixture.service.configureSearch(pilot);
                    fixture.preflightSearch();
                    work.run(fixture::issueSearch);
                }
            } finally { fixture.close(); }
        } finally { meters.close(); }
    }

    @FunctionalInterface public interface MixedWork {
        void run(java.util.function.Consumer<UUID> search) throws Exception;
    }

    /** 拒绝路径和同号重放都不得多写交付。 */
    private void preflightSearch() {
        db.update("UPDATE personal_delivery_v1.policy SET active=false");
        db.update("""
                INSERT INTO personal_delivery_v1.policy(scope,source,version,traffic,approval,ratio,duration_ms,ttl_ms,active)
                VALUES('test',?,'deny-search','ISOLATED','test-only',5000,1000,300000,true)
                """,PERSON.source());
        assertThatThrownBy(()->issueSearch(UUID.randomUUID())).isInstanceOf(PublicHttpException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.delivery",Long.class)).isZero();
        db.update("UPDATE personal_delivery_v1.policy SET active=false WHERE active");
        addPolicy("mixed-search",1000);
        issueSearch(id);
        issueSearch(id);
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.delivery",Long.class)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.search_attempt",Long.class)).isOne();
    }

    private void issueSearch(UUID op) {
        var page=service.issue(PERSON,new VerifiedNaturalDeliveryService.Request(op,"SEARCH",3,"海上"));
        assertThat(page.operationId()).isEqualTo(op.toString());
        assertThat(page.items()).extracting(PersonalViews.Item::itemId).containsExactly("10","11");
        assertThat(db.queryForObject("""
                SELECT count(*) FROM personal_delivery_v1.search_attempt a
                JOIN personal_delivery_v1.search_rank r USING(delivery_id)
                JOIN search_v2.dictionary d ON d.digest=a.dictionary_digest AND d.active
                WHERE a.delivery_id=? AND a.lexical='OK' AND a.semantic='OFF' AND d.generation='g1'
                """,Long.class,UUID.fromString(page.deliveryId()))).isEqualTo(2);
    }

    private void dictionary() throws Exception {
        db.execute("DROP SCHEMA IF EXISTS search_v2 CASCADE; DROP TABLE IF EXISTS item,search_alias");
        db.execute("""
                CREATE TABLE item (item_id bigint PRIMARY KEY,title text NOT NULL,category text);
                COMMENT ON TABLE item IS '隔离内容';
                COMMENT ON COLUMN item.item_id IS '物品';
                COMMENT ON COLUMN item.title IS '目录原名';
                COMMENT ON COLUMN item.category IS '类别';
                INSERT INTO item VALUES (10,'Title 10','Comedy'),(11,'Title 11','Comedy');
                """);
        for(var path:List.of("db/search/V001__aliases.sql","db/search/V002__title_dictionary.sql",
                "db/personal-delivery/V004__search_decision.sql")) {
            db.execute(new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
        }
        db.update("""
                INSERT INTO search_v2.dictionary(scope,generation,dataset,approval,tokenizer,digest,valid_until)
                VALUES('test','g1',?,'lab','title-grams-v1',?,now()+interval '1 day')
                ""","d".repeat(64),"0".repeat(64));
        var key=new com.recsys.content.TitleDictionary.Key("test","g1");
        var writer=new com.recsys.content.TitleDictionary(session,
                com.recsys.content.persistence.model.CatalogTable.OWNED,key,"d".repeat(64));
        var a=new com.recsys.content.TitleDictionary.Word("zh","translation","海上灯塔","lab",true);
        var b=new com.recsys.content.TitleDictionary.Word("zh","alias","海上旅行","lab",true);
        var c=new com.recsys.content.TitleDictionary.Word("zh","alias","海岛私词","lab",false);
        var doc1=new com.recsys.content.TitleDictionary.Document(10,false,List.of(a));
        var doc2=new com.recsys.content.TitleDictionary.Document(11,false,List.of(b,c));
        writer.synchronize(new com.recsys.content.TitleDictionary.Change(key,"d".repeat(64),"lab",1,"0".repeat(64),
                List.of(doc1,doc2)),"1".repeat(64));
        db.update("UPDATE search_v2.dictionary SET active=true");
    }

    @Test void personalSearchOnlyApprovedTermsRateAndAtomicRanks(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        dictionary();
        var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try(var redis=new org.testcontainers.containers.GenericContainer<>("redis:7-alpine").withExposedPorts(6379)) {
            redis.start();
            var connection=new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(redis.getHost(),redis.getMappedPort(6379));
            connection.afterPropertiesSet();
            var template=new org.springframework.data.redis.core.StringRedisTemplate(connection);
            try(var pilot=new PersonalSearchService(session,store,users,content,template,meters,null,"test","g1",
                    "d".repeat(64),"db",false,true,true,false,.7,false,"","")) {
                service.configureSearch(pilot);
                var props=new AuthProperties();
                props.setInternalSecret(UUID.randomUUID().toString());
                var access=new PersonalAccess(props,"test");
                http=MockMvcBuilders.standaloneSetup(new PersonalSearchController(access,pilot),
                        new PersonalDeliveryController(access,service,users)).setControllerAdvice(new GlobalExceptionHandler()).build();
                String payload="{\"prefix\":\"海上\",\"locale\":\"zh\",\"limit\":5}";
                var response=http.perform(post(PATH+"suggestions").contentType("application/json").content(payload))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(response).contains("海上灯塔","海上旅行","g1/1").doesNotContain("海岛私词","itemId","subject","Title");
                http.perform(post(PATH+"suggestions?prefix=a").contentType("application/json").content(payload))
                        .andExpect(status().isBadRequest());
                http.perform(post(PATH+"suggestions").contentType("application/json").content("{\"userId\":1,"+payload.substring(1)))
                        .andExpect(status().isBadRequest());
                assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.delivery",Long.class)).isZero();
                var query=new VerifiedNaturalDeliveryService.Request(id,"SEARCH",3,"海上");
                var v=service.issue(PERSON,query);
                assertThat(v.items()).extracting(PersonalViews.Item::itemId).containsExactly("10","11");
                assertThat(v.degraded()).isFalse();
                assertThat(service.issue(PERSON,query)).isEqualTo(v);
                assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.search_rank",Long.class)).isEqualTo(2);
                assertThat(db.queryForObject("SELECT semantic FROM personal_delivery_v1.search_attempt",String.class)).isEqualTo("OFF");
                assertThatThrownBy(()->service.issue(PERSON,new VerifiedNaturalDeliveryService.Request(id,"SEARCH",3,"海岛")))
                        .isInstanceOf(PublicHttpException.class);
                db.update("UPDATE personal_delivery_v1.content_grant SET enabled=false WHERE item_id=11");
                assertThat(service.read(PERSON,id).items()).hasSize(1);
                assertThat(pilot.suggest(PERSON,"海","zh",10).suggestions()).extracting("text").containsExactly("海上灯塔");
                var empty=service.issue(PERSON,new VerifiedNaturalDeliveryService.Request(UUID.randomUUID(),"SEARCH",3,"无对应片名"));
                assertThat(empty.items()).isEmpty();
                assertThat(empty.emptyReason()).isNotBlank();
                verifyImageDelivery(pilot,access,temp);
                var key="me:search:"+PersonalIdentity.reference("search-limit","test",PERSON.source(),PERSON.subject(),"suggest");
                template.opsForValue().set(key,"8",java.time.Duration.ofSeconds(3));
                http.perform(post(PATH+"suggestions").contentType("application/json").content(payload))
                        .andExpect(status().isTooManyRequests());
                assertThat(pilot.suggest(OTHER,"海","zh",10).suggestions()).hasSize(1);
                db.update("UPDATE personal_delivery_v1.policy SET active=false");
                http.perform(post(PATH+"suggestions").contentType("application/json").content(payload)).andExpect(status().isForbidden());
                verify(rank,never()).personalCandidates(any(),anyString(),any());
            } finally { connection.destroy(); }
        } finally { meters.close(); }
    }

    private void verifyImageDelivery(PersonalSearchService pilot,PersonalAccess access,java.nio.file.Path temp) throws Exception {
        var index=ImageQueryServiceTest.index(temp,System.currentTimeMillis());
        try(var images=new ImageQueryService(pilot,index,90,System::currentTimeMillis)) {
            service.configureImages(images);
            var web=MockMvcBuilders.standaloneSetup(new PersonalImageController(access,images),
                    new PersonalDeliveryController(access,service,users)).setControllerAdvice(new GlobalExceptionHandler()).build();
            var sample=json.readTree(web.perform(get(PATH+"image-examples")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray()).get(0);
            String path=PATH+"images/"+UUID.randomUUID();
            var bytes=Base64.getDecoder().decode(sample.get("data").asText());
            String type=sample.get("mediaType").asText();
            web.perform(put(path).contentType(type).header("Content-Disposition","name=ignored").content(bytes))
                    .andExpect(status().isBadRequest());
            var stored=web.perform(put(path).contentType(type).content(bytes))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(stored).doesNotContain("vector","data","digest").contains("READY");
            var ref=json.readTree(stored).get("imageRef").asText();
            web.perform(get(path)).andExpect(status().isOk()).andExpect(content().json(stored));
            String imageOnly=json.writeValueAsString(Map.of("scene","SEARCH","size",5,"imageRef",ref));
            String original=PATH+"deliveries/"+UUID.randomUUID();
            web.perform(put(original).contentType("application/json").content(imageOnly)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].itemId").value("10")).andExpect(jsonPath("$.items.length()").value(1));
            var combined=service.issue(PERSON,new VerifiedNaturalDeliveryService.Request(UUID.randomUUID(),
                    "SEARCH",3,"海上",null,UUID.fromString(ref)));
            assertThat(combined.items()).extracting(PersonalViews.Item::itemId).containsExactly("10");
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM personal_delivery_v1.search_rank r
                    JOIN personal_delivery_v1.search_attempt a USING(delivery_id)
                    WHERE r.visual_rank=1 AND r.item_id=10 AND a.image='OK' AND a.image_version=?
                    """,Integer.class,index.version())).isEqualTo(2);
            web.perform(delete(path)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DELETED"));
            web.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.imageRef").doesNotExist());
            web.perform(put(PATH+"deliveries/"+UUID.randomUUID()).contentType("application/json").content(imageOnly))
                    .andExpect(status().isNotFound());
            web.perform(put(original).contentType("application/json").content(imageOnly)).andExpect(status().isOk());
            assertThat(images.storedVectors()).isZero();
        }
    }

    @Test void objectiveScopeFenceAndContributionAreAtomic() throws Exception {
        db.execute(new ClassPathResource("db/personal-delivery/V003__objectives.sql").getContentAsString(StandardCharsets.UTF_8));
        var pin="a".repeat(64);
        var pilot=mock(ObjectivePilot.class);
        when(pilot.pin()).thenReturn(pin);
        var target=new ObjectivePilot.Target(pin,null,null,Map.of(),new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        when(pilot.target(eq(PERSON),isNull(),anyLong())).thenReturn(target);
        service.configureObjectives(pilot);
        db.update("""
                INSERT INTO personal_delivery_v1.objective_release(scope,source,policy,experiment,manifest,approval,enabled,valid_until)
                VALUES('test',?,'natural-text-v1','version-1',?,'isolated',true,now()+interval '1 day')
                """,PERSON.source(),pin);
        var s=new com.recsys.rank.MultiObjectivePolicy.Score(.2,.15,.1,.05,0,.01);
        var choice=new ObjectivePilot.Decision(pin,"APPLIED",Map.of(10L,s,11L,s,12L,s));
        var once=new AtomicInteger();
        doAnswer(call->{
            assertThat(call.<PersonalRanking>getArgument(2).objectives()).isSameAs(target);
            if(once.getAndIncrement()==0) db.update("UPDATE personal_delivery_v1.objective_release SET enabled=false");
            var baseline=result();
            return new RecommendOrchestrator.NaturalCandidates(baseline.response(),baseline.bucket(),baseline.version(),
                    baseline.scoring(),choice);
        }).when(rank).personalCandidates(any(),anyString(),any());
        assertThatThrownBy(()->service.issue(PERSON,req)).isInstanceOf(PublicHttpException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.delivery_snapshot",Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.objective_attempt",Integer.class)).isZero();
        db.update("UPDATE personal_delivery_v1.objective_release SET enabled=true");
        var first=service.issue(PERSON,req);
        assertThat(first.items()).hasSize(2);
        assertThat(service.issue(PERSON,req)).isEqualTo(first);
        assertThat(once.get()).isEqualTo(2);
        assertThat(db.queryForObject("SELECT outcome FROM personal_delivery_v1.objective_attempt",String.class)).isEqualTo("APPLIED");
        assertThat(db.queryForList("SELECT item_id FROM personal_delivery_v1.objective_score ORDER BY item_id",Long.class))
                .containsExactly(10L,11L);
        assertThat(db.queryForObject("SELECT sum(click+watched+completed+favorite-repeat_penalty-fatigue_penalty) FROM personal_delivery_v1.objective_score",Double.class))
                .isCloseTo(.98,within(1e-8));
    }

    @Test void issuedSessionBelongsToOneDeviceAndActiveGenerationMustSurviveScoring() throws Exception {
        db.execute(new ClassPathResource("db/personal-delivery/V002__session_usage.sql").getContentAsString(StandardCharsets.UTF_8));
        var p=PersonalIdentity.fromClaims("test","issuer","org","a","client","device-id");
        var second=PersonalIdentity.fromClaims("test","issuer","org","a","client","device-2");
        UUID sid=UUID.randomUUID();
        var r=new VerifiedNaturalDeliveryService.Request(id,"FEED",2,null,sid);
        var session=mock(SessionInterestClient.class);
        service.configureSessions(session,true);
        assertThatThrownBy(()->service.issue(p,r)).isInstanceOf(PublicHttpException.class);
        db.update("UPDATE preferences_v1.preference_head SET sessions=true WHERE user_id=1");
        long now=store.sql.now();
        var owner=new PersonalSession.Owner(p,sid);
        var signal=new PersonalSession.Point("51",PersonalSession.category("Comedy"),now-100,true,0,0);
        var view=new PersonalSession.Snapshot(PersonalSession.VERSION,"ISOLATED",sid,2,now-5000,now+200000,
                now-5000+PersonalSession.MAX_MS,true,List.of(signal));
        var accepted=new PersonalSession.Context(owner,1,view,true);
        when(session.read(owner)).thenReturn(accepted,new PersonalSession.Context(owner,1,
                new PersonalSession.Snapshot(PersonalSession.VERSION,"ISOLATED",sid,3,view.openedAt(),view.expiresAt(),
                        view.hardExpiresAt(),true,List.of(signal)),true),accepted);
        assertThatThrownBy(()->service.issue(p,r)).isInstanceOf(PublicHttpException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.session_usage",Integer.class)).isZero();
        var first=service.issue(p,r);
        assertThat(first.items()).hasSize(2);
        assertThat(db.queryForObject("SELECT outcome FROM personal_delivery_v1.session_usage",String.class)).isEqualTo("ACTIVE");
        assertThatThrownBy(()->service.read(second,id)).isInstanceOf(PublicHttpException.class);
        var target=new PersonalSession.Target(p,sid,UUID.fromString(first.deliveryId()),10L);
        assertThat(service.permit(target).categoryKey()).isEqualTo(PersonalSession.category("Comedy"));
        assertThatThrownBy(()->service.permit(new PersonalSession.Target(second,sid,target.deliveryId(),10L))).isInstanceOf(PublicHttpException.class);
        db.update("UPDATE preferences_v1.preference_head SET sessions=false WHERE user_id=1");
        assertThatThrownBy(()->service.permit(target)).isInstanceOf(PublicHttpException.class);
    }

    @Test void frozenPolicyAfterRotationCrossSubjectAndContentRevocation() {
        var first=service.issue(PERSON,req);
        assertThat(first.items()).hasSize(2);
        assertThat(first.degraded()).isTrue();
        var ref=proof(first.items().getFirst());
        var confirmation=service.proof(ref);
        assertThat(confirmation.policy().minDurationMs()).isEqualTo(1000);
        assertThat(confirmation.requested()).isEqualTo("onnx");
        assertThat(confirmation.served()).isEqualTo("rule");
        assertThat(confirmation.artifact()).isEqualTo("build1");
        assertThatThrownBy(()->db.execute("UPDATE personal_delivery_v1.policy SET duration_ms=10")).isInstanceOf(RuntimeException.class);
        db.execute("UPDATE personal_delivery_v1.policy SET active=false");
        addPolicy("natural-text-v2",2000);
        assertThat(service.proof(ref)).isEqualTo(confirmation);
        assertThat(service(false).issue(PERSON,req)).isEqualTo(first);
        assertThatThrownBy(()->service.proof(new PersonalProof.Request(OTHER,ref.exposureId(),ref.receiptRef())))
                .isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->service.proof(new PersonalProof.Request(PERSON,ref.exposureId(),UUID.randomUUID())))
                .isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->service.issue(PERSON,new VerifiedNaturalDeliveryService.Request(id,"FEED",1,null)))
                .isInstanceOf(PublicHttpException.class);
        items.put(10L,new Item(10,"Changed","Other",List.of(),"",1));
        assertThat(service.read(PERSON,id).items()).containsExactly(first.items().getLast());
        assertThatThrownBy(()->service.proof(ref)).isInstanceOf(PublicHttpException.class);
        db.execute("UPDATE personal_delivery_v1.content_grant SET enabled=false");
        assertThat(service.read(PERSON,id).items()).isEmpty();
        assertThat(computes).hasValue(1);
    }

    @Test void oneLeaseOnlyAndLostResponseDoesNotRecompute() throws Exception {
        var entered=new CountDownLatch(1);
        var finish=new CountDownLatch(1);
        doAnswer(invocation->{entered.countDown();assertThat(finish.await(8,TimeUnit.SECONDS)).isTrue();return result();})
                .when(rank).personalCandidates(any(),anyString(),any());
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var pending=executor.submit(()->service.issue(PERSON,req));
            try {
                assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
                assertThat(service.issue(PERSON,req).state()).isEqualTo("PENDING");
                assertThat(service.read(PERSON,id).items()).isEmpty();
            } finally { finish.countDown(); }
            var delivered=pending.get(5,TimeUnit.SECONDS);
            assertThat(service.issue(PERSON,req)).isEqualTo(delivered);
            assertThat(computes).hasValue(1);
        }
    }

    @Test void failureOnSecondSlotLeavesNoQualifyingRows() {
        db.execute("ALTER TABLE personal_delivery_v1.delivery_snapshot ADD CONSTRAINT refuse CHECK (position<2)");
        assertThatThrownBy(()->service.issue(PERSON,req)).isInstanceOf(RuntimeException.class);
        assertThat(service.read(PERSON,id).state()).isEqualTo("PAUSED");
        assertThat(db.queryForObject("SELECT count(*) FROM personal_delivery_v1.delivery_snapshot",Long.class)).isZero();
        db.execute("ALTER TABLE personal_delivery_v1.delivery_snapshot DROP CONSTRAINT refuse");
        assertThat(service.issue(PERSON,req).items()).hasSize(2);
        assertThat(db.queryForObject("SELECT fence FROM personal_delivery_v1.delivery",Long.class)).isEqualTo(2);
        assertThatThrownBy(()->db.execute("UPDATE personal_delivery_v1.delivery SET bucket='forged'")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(()->db.execute("UPDATE personal_delivery_v1.delivery_snapshot SET position=3")).isInstanceOf(RuntimeException.class);
    }

    @Test void routesNeverExposeInternalSignalsAndBlockingAppliesToHistory() throws Exception {
        String url=PATH+"deliveries/"+id;
        for(String invalid:List.of("{\"scene\":\"FEED\",\"size\":2,\"actor\":\"other\"}",
                "{\"scene\":\"FEED\",\"size\":2,\"size\":1}","{\"scene\":\"FEED\",\"size\":2,\"userId\":1}")) {
            http.perform(put(url).contentType("application/json").content(invalid)).andExpect(status().isBadRequest());
        }
        var data=http.perform(put(url).contentType("application/json").content("{\"scene\":\"FEED\",\"size\":2}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.items.length()").value(2)).andReturn().getResponse().getContentAsString();
        assertThat(data).doesNotContain("rank:trial","private","version-1","userId","score","served","bucket");
        var delivery=json.readTree(data).get("deliveryId").asText();
        var action=PATH+"preference-commands/"+UUID.randomUUID();
        String block="{\"kind\":\"BLOCK_ITEM\",\"expectedVersion\":\"0\",\"deliveryId\":\""+delivery+"\",\"itemId\":\"10\"}";
        http.perform(get(PATH+"deliveries/"+delivery+"/reasons/10")).andExpect(jsonPath("$.templateCode").value("TRENDING"));
        http.perform(get(PATH+"deliveries/"+delivery+"/reasons/11")).andExpect(jsonPath("$.safeLabel").doesNotExist());
        http.perform(put(action).contentType("application/json").content(block.replace("\"10\"","\"990\"")))
                .andExpect(status().isNotFound());
        for(int n=0;n<2;n++) http.perform(put(action).contentType("application/json").content(block))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value("1"));
        http.perform(get(url)).andExpect(jsonPath("$.items[0].itemId").value("11")).andExpect(jsonPath("$.items.length()").value(1));
        http.perform(get(PATH+"deliveries/"+delivery+"/reasons/10")).andExpect(status().isNotFound());
        http.perform(get(PATH+"preferences?userId=1")).andExpect(status().isBadRequest());
        http.perform(get(PATH+"preferences")).andExpect(jsonPath("$.items[0].target").value("10"));
        actor(OTHER);
        http.perform(get(url)).andExpect(status().isNotFound());
        http.perform(get(action)).andExpect(status().isNotFound());
        actor(PERSON);
        db.update("UPDATE preferences_v1.preference_head SET enabled=false");
        http.perform(get(url)).andExpect(status().isForbidden());
        http.perform(get(action)).andExpect(status().isForbidden());
    }

    @Test void weightsNeverIncreaseNegativeScoresAndPrivateReasonsStayHidden() {
        var soft=new Rule(UUID.randomUUID(),Kind.LESS_CATEGORY,"Comedy",500,null,1);
        var model=new PersonalRanking(new Snapshot(1,1,false,false,false,List.of(soft)),Set::copyOf);
        var ordered=model.apply(List.of(new RerankCandidate(10,-1),new RerankCandidate(11,1)),items);
        assertThat(ordered).extracting(RerankCandidate::score).containsExactly(.5,-1.5);
        assertThat(PublicReasonProjector.project(List.of("I2I","U2U"))).isNull();
        assertThat(PublicReasonProjector.display("wrong","TRENDING")).isNull();
    }
    @Test void sharedSyntheticReferencesRespectDeletionExpiryAndRevocation(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        db.execute(new ClassPathResource("db/personal-images/V001__temporary.sql").getContentAsString(StandardCharsets.UTF_8));
        var index=ImageQueryServiceTest.index(temp,System.currentTimeMillis());
        var gate=mock(PersonalSearchService.class);
        var example=index.examples().getFirst();
        var data=Base64.getDecoder().decode(example.data());
        try(var a=new ImageQueryService(gate,index,90,new SharedImageCommands(session,"test"));
            var b=new ImageQueryService(gate,index,90,new SharedImageCommands(session,"test"))) {
            java.util.function.Function<UUID,ImageQueryService.View> submit=command ->
                    a.put(PERSON,command,example.mediaType(),data.length,new java.io.ByteArrayInputStream(data));
            var view=submit.apply(id);
            assertThat(b.read(PERSON,id)).isEqualTo(view);
            assertThatThrownBy(()->b.read(OTHER,id)).isInstanceOf(com.recsys.platform.web.PublicHttpException.class);
            var visual=b.resolve(PERSON,UUID.fromString(view.imageRef()));
            assertThat(visual.reader().call()).containsExactly(10L);
            b.remove(PERSON,id);
            assertThatThrownBy(visual.check()::run).isInstanceOf(com.recsys.platform.web.PublicHttpException.class);
            assertThat(submit.apply(id).state()).isEqualTo("DELETED");
            UUID early=UUID.randomUUID();
            b.remove(PERSON,early);
            assertThat(submit.apply(early).imageRef()).isNull();
            UUID stale=UUID.randomUUID();
            submit.apply(stale);
            db.update("UPDATE personal_image_command SET expires_ms=expires_ms-100000 WHERE command_id=?",stale);
            b.sweep();
            assertThat(a.read(PERSON,stale).state()).isEqualTo("EXPIRED");
            UUID revoked=UUID.randomUUID();
            submit.apply(revoked);
            doThrow(com.recsys.platform.web.PersonalRequests.denied()).when(gate).imagesAllowed(PERSON);
            b.sweep();
            assertThat(db.queryForObject("SELECT count(*) FROM personal_image_command WHERE pattern_hash!=''",Integer.class)).isZero();
            assertThat(a.storedVectors()+b.storedVectors()).isZero();
        }
    }
}
