package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.common.error.ErrorCode;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.bandit.BanditModelDto;
import com.recsys.common.bandit.LinUcbModel;
import com.recsys.feature.RedisFeatureService;
import com.recsys.offline.persistence.mapper.primary.FeatureStatsMapper;
import com.recsys.common.constant.RedisKeys;
import com.recsys.common.feature.FeatureService;
import com.recsys.content.ContentService;
import com.recsys.offline.persistence.mapper.primary.PositiveFeedbackMapper;
import com.recsys.offline.persistence.mapper.primary.BanditImpressionMapper;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.rank.FeatureAssembler;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 真实PG/Redis保护曝光输入及模型矩阵；特征服务替身只固定输入，不替代SQL验证。 */
@Testcontainers
class BanditStatsPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static JdbcTemplate admin,db;
    static TrackedDriverDataSource source;
    static StringRedisTemplate redis;
    static LettuceConnectionFactory redisFactory;
    static FeatureService features;
    static ContentService content;
    static BanditStatsJob job;
    final ListAppender<ILoggingEvent> logs=new ListAppender<>();
    static final ObjectMapper JSON=new ObjectMapper();

    @BeforeAll static void prepare() throws Exception {
        admin=new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()));
        source=new TrackedDriverDataSource(PG.getJdbcUrl()+(PG.getJdbcUrl().contains("?")?"&":"?")+"ApplicationName=bandit-stats-reader",PG.getUsername(),PG.getPassword());
        db=new JdbcTemplate(source);
        for(String table:List.of("user_behavior","behavior_log")){
            db.execute("CREATE TABLE "+table+"(user_id BIGINT,item_id BIGINT,action TEXT,value DOUBLE PRECISION,ts TIMESTAMPTZ)");
            db.execute("COMMENT ON TABLE "+table+" IS 'Bandit模型独占行为源'");
            for(String column:List.of("user_id","item_id","action","value","ts"))db.execute("COMMENT ON COLUMN "+table+"."+column+" IS '原行为字段'");
        }
        redisFactory=new LettuceConnectionFactory(REDIS.getHost(),REDIS.getMappedPort(6379));
        redisFactory.afterPropertiesSet();redisFactory.start();redis=new StringRedisTemplate(redisFactory);
        features=mock(FeatureService.class);content=mock(ContentService.class);
        // 固定x=(1,0,0,0,0)，可独立逐项校验A与b，避免复用训练算法生成期望。
        when(features.itemFeatures(anyCollection())).thenAnswer(call->{
            java.util.Collection<Long> ids=call.getArgument(0);
            return ids.stream().collect(Collectors.toMap(id->id,id->Map.of("item_pop_norm",1.0,"item_avg_rating",0.0)));
        });
        when(features.userFeatures(anyLong())).thenReturn(Map.of("user_act_norm",0.0,"user_avg_rating",0.0));
        when(content.findByIds(anyList())).thenReturn(Map.of());
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(source,"classpath*:mapper/offline/primary/**/*.xml"));
        job=new BanditStatsJob(sessions.getMapper(PositiveFeedbackMapper.class),sessions.getMapper(BanditImpressionMapper.class),redis,features,content);
    }
    @AfterAll static void close(){if(redisFactory!=null)redisFactory.destroy();}
    @BeforeEach void reset(){logs.start();((Logger)LoggerFactory.getLogger(BanditStatsJob.class)).addAppender(logs);db.execute("TRUNCATE user_behavior,behavior_log");redis.delete(RedisKeys.BANDIT_MODEL);clearInvocations(features,content);}

    @AfterEach void closeLogAndConnections(){
        ((Logger)LoggerFactory.getLogger(BanditStatsJob.class)).detachAppender(logs);logs.stop();
        source.assertClosed(admin,"bandit-stats-reader");
    }

    /** 真实评分物化后再训练，防止因 Redis 全缺失造成全候选同分。 */
    @Test void materializedFeaturesSeparateFixedCandidates() throws Exception {
        db.execute("CREATE TABLE item(item_id BIGINT PRIMARY KEY,category TEXT)");
        db.execute("COMMENT ON TABLE item IS '区分度独占测试目录'");
        db.execute("COMMENT ON COLUMN item.item_id IS '物品号'");
        db.execute("COMMENT ON COLUMN item.category IS '类目'");
        db.execute("INSERT INTO item VALUES(10,'books'),(20,'books')");
        db.execute("""
                INSERT INTO user_behavior VALUES
                (1,10,'RATING',5,now()),(2,10,'RATING',5,now()),(1,20,'RATING',1,now()),
                (1,10,'IMPRESSION',1,now()),(1,20,'IMPRESSION',1,now()),(1,10,'CLICK',1,now())
                """);
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(source,"classpath*:mapper/offline/primary/**/*.xml"));
        var actual=new RedisFeatureService(redis);
        new BuildFeaturesJob(sessions.getMapper(FeatureStatsMapper.class),actual).run(new DefaultApplicationArguments());
        var user=actual.userFeatures(1L);
        var items=actual.itemFeatures(List.of(10L,20L));
        assertFalse(user.isEmpty());
        assertEquals(2,items.size());
        assertNotEquals(items.get(10L),items.get(20L));
        new BanditStatsJob(sessions.getMapper(PositiveFeedbackMapper.class),
                sessions.getMapper(BanditImpressionMapper.class),redis,actual,content)
                .run(new DefaultApplicationArguments("--days=0"));
        var dto=JSON.readValue(redis.opsForValue().get(RedisKeys.BANDIT_MODEL),BanditModelDto.class);
        var model=dto.toModel();
        var inverse=model.inverseA();
        var theta=model.theta(inverse);
        var scores=List.of(10L,20L).stream().map(id -> {
            var x=FeatureAssembler.assemble(user,items.get(id),null);
            return LinUcbModel.dot(theta,x)+.2*Math.sqrt(LinUcbModel.quadForm(x,inverse));
        }).toList();
        assertTrue(scores.get(0)>scores.get(1),scores.toString());
    }

    @Test void repeatedImpressionsAndNullableIdentitiesKeepOriginalRewards() throws Exception {
        db.execute("INSERT INTO user_behavior VALUES(1,10,'IMPRESSION',NULL,NULL),(1,10,'IMPRESSION',NULL,NULL),(2,20,'IMPRESSION',NULL,NULL),(NULL,NULL,'IMPRESSION',NULL,NULL),(9223372036854775807,9223372036854775807,'IMPRESSION',NULL,NULL),(1,10,'CLICK',1,NULL),(NULL,NULL,'LIKE',1,NULL),(2,20,'RATING',3.9,NULL)");
        job.run(new DefaultApplicationArguments("--days=0"));assertModel(5,3,1);
        verify(features,times(1)).userFeatures(1L);verify(features).userFeatures(0L);verify(features).userFeatures(Long.MAX_VALUE);
        source.assertClosed(admin,"bandit-stats-reader");
    }

    @Test void replicaAndStrictCutoffFilterImpressionsAndRewards() throws Exception {
        db.execute("INSERT INTO user_behavior VALUES(99,99,'IMPRESSION',1,to_timestamp(1))");
        db.execute("INSERT INTO behavior_log VALUES(1,10,'IMPRESSION',NULL,to_timestamp(99.999999)),(2,20,'IMPRESSION',NULL,to_timestamp(100)),(3,30,'IMPRESSION',NULL,to_timestamp(100.000001)),(1,10,'RATING',3,to_timestamp(100)),(2,20,'CLICK',1,to_timestamp(100.000001))");
        job.run(new DefaultApplicationArguments("--days=0","--behavior-table=behavior_log","--max-ts=100","--min-rating=3"));
        assertModel(2,1,1);source.assertClosed(admin,"bandit-stats-reader");
    }

    @Test void defaultThirtyDaysOnlyLimitsImpressionsAndStillIncludesFutureRows() throws Exception {
        db.execute("INSERT INTO user_behavior VALUES(9,9,'IMPRESSION',1,now()-interval '40 days'),(1,10,'IMPRESSION',1,now()-interval '12 hours'),(2,20,'IMPRESSION',1,now()+interval '1 day'),(1,10,'CLICK',1,now()-interval '40 days')");
        job.run(new DefaultApplicationArguments());assertModel(2,1,1);
        job.run(new DefaultApplicationArguments("--days=0"));assertModel(3,1,1);source.assertClosed(admin,"bandit-stats-reader");
    }

    @Test void incrementalKeepsLoadedLambdaAndMalformedOrWrongDimensionStartsFresh() throws Exception {
        db.execute("INSERT INTO user_behavior VALUES(1,10,'IMPRESSION',1,NULL),(2,20,'IMPRESSION',1,NULL),(1,10,'CLICK',1,NULL)");
        job.run(new DefaultApplicationArguments("--days=0","--lambda=2"));assertModel(2,1,2);
        job.run(new DefaultApplicationArguments("--days=0","--incremental","--lambda=99"));assertModel(4,2,2);
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,"invalid-json");
        job.run(new DefaultApplicationArguments("--days=0","--incremental","--lambda=3"));assertModel(2,1,3);
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,JSON.writeValueAsString(new BanditModelDto(List.of("one"),1,99,new double[][]{{100}},new double[]{1})));
        job.run(new DefaultApplicationArguments("--days=0","--incremental","--lambda=4"));assertModel(2,1,4);
        source.assertClosed(admin,"bandit-stats-reader");
    }

    @Test void emptyInputAndInvalidSourceKeepExistingModel() {
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,"keep");
        rejected(job,ErrorCode.JOB_BANDIT_NO_INPUT);
        assertThrows(PublicErrorException.class,()->job.run(new DefaultApplicationArguments("--behavior-table=user_behavior;DROP TABLE behavior_log")));
        assertEquals("keep",redis.opsForValue().get(RedisKeys.BANDIT_MODEL));verifyNoInteractions(features,content);
        source.assertClosed(admin,"bandit-stats-reader");
    }

    @Test void missingSourcePropagatesBeforeReplacingExistingModel() {
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,"keep");db.execute("ALTER TABLE user_behavior RENAME TO hidden_behavior");
        try{
            assertInstanceOf(BadSqlGrammarException.class,rejected(job,ErrorCode.JOB_BANDIT_FAILED).getCause());
            assertEquals("keep",redis.opsForValue().get(RedisKeys.BANDIT_MODEL));source.assertClosed(admin,"bandit-stats-reader");
        }finally{db.execute("ALTER TABLE hidden_behavior RENAME TO user_behavior");}
    }

    @Test void damagedOrIncompatibleModelsFallBackWithSafeCode() throws Exception {
        db.execute("INSERT INTO user_behavior VALUES(1,10,'IMPRESSION',1,NULL)");
        for(String value:List.of("PRIVATE_BAD_JSON", "null", "{}",
                "{\"order\":[\"x\"],\"lambda\":1,\"n\":0,\"a\":[[1]],\"b\":[0]}")) {
            redis.opsForValue().set(RedisKeys.BANDIT_MODEL,value);logs.list.clear();
            job.run(new DefaultApplicationArguments("--days=0","--incremental"));assertModel(1,0,1);
            assertTrue(logs.list.stream().anyMatch(e->e.getFormattedMessage().contains("[JOB_BANDIT_MODEL_FALLBACK]")));
            assertFalse(logs.list.stream().anyMatch(e->e.getFormattedMessage().contains("PRIVATE_")));
        }
        var dto=JSON.readValue(redis.opsForValue().get(RedisKeys.BANDIT_MODEL),BanditModelDto.class);
        var order=new java.util.ArrayList<>(dto.order());java.util.Collections.swap(order,0,1);
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,JSON.writeValueAsString(new BanditModelDto(order,1,99,dto.a(),dto.b())));
        job.run(new DefaultApplicationArguments("--days=0","--incremental"));assertModel(1,0,1);
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,JSON.writeValueAsString(new BanditModelDto(dto.order(),1,Long.MAX_VALUE,dto.a(),dto.b())));
        rejected(job,ErrorCode.JOB_BANDIT_MODEL_INVALID,"--days=0","--incremental");
    }
    @Test void invalidArgumentsAndNonfiniteFeaturesPreserveModel() {
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,"keep");
        for(String option:List.of("--days","--lambda=0","--lambda=-1","--lambda=NaN","--min-rating=Infinity")) {
            rejected(job,ErrorCode.JOB_INVALID_ARGUMENT,option);
        }
        db.execute("INSERT INTO user_behavior VALUES(1,10,'IMPRESSION',1,NULL)");
        try {
            for(double value:new double[]{Double.NaN,Double.MAX_VALUE}) {
                when(features.userFeatures(anyLong())).thenReturn(Map.of("user_act_norm",value,"user_avg_rating",0.0));
                rejected(job,ErrorCode.JOB_BANDIT_MODEL_INVALID,"--days=0");
                assertEquals("keep",redis.opsForValue().get(RedisKeys.BANDIT_MODEL));
            }
        } finally {when(features.userFeatures(anyLong())).thenReturn(Map.of("user_act_norm",0.0,"user_avg_rating",0.0));}
    }
    @Test void redisReadAndWriteFaultsCannotPretendFreshOrPublished() throws Exception {
        db.execute("INSERT INTO user_behavior VALUES(1,10,'IMPRESSION',1,NULL)");
        redis.opsForValue().set(RedisKeys.BANDIT_MODEL,"keep");
        for(String command:List.of("get","set")) {
            String user="bandit-"+command;
            assertEquals(0,REDIS.execInContainer("redis-cli","ACL","SETUSER",user,"on",">test-password","resetkeys","~*","+@all","-"+command).getExitCode());
            var config=new RedisStandaloneConfiguration(REDIS.getHost(),REDIS.getMappedPort(6379));config.setUsername(user);config.setPassword("test-password");
            var denied=new LettuceConnectionFactory(config);denied.afterPropertiesSet();denied.start();
            try {
                var sessions=new SqlSessionTemplate(SpringSqlSessions.create(source,"classpath*:mapper/offline/primary/**/*.xml"));
                var restricted=new BanditStatsJob(sessions.getMapper(PositiveFeedbackMapper.class),sessions.getMapper(BanditImpressionMapper.class),new StringRedisTemplate(denied),features,content);
                var failure=rejected(restricted,ErrorCode.JOB_BANDIT_FAILED,"--days=0","--incremental");
                assertInstanceOf(DataAccessException.class,failure.getCause());
                assertEquals("keep",redis.opsForValue().get(RedisKeys.BANDIT_MODEL));
            } finally {denied.destroy();}
        }
        job.run(new DefaultApplicationArguments("--days=0"));assertModel(1,0,1);
    }
    private PublicErrorException rejected(BanditStatsJob target,ErrorCode expected,String... args) {
        logs.list.clear();var failure=assertThrows(PublicErrorException.class,()->target.run(new DefaultApplicationArguments(args)));
        assertEquals(expected,failure.errorCode());assertEquals(expected.message(),failure.getMessage());
        assertFalse(logs.list.stream().anyMatch(e->e.getFormattedMessage().contains("bandit-stats 完成")));
        assertFalse(logs.list.stream().anyMatch(e->e.getFormattedMessage().contains("PRIVATE_")));
        return failure;
    }

    private static void assertModel(long samples,long positives,double lambda) throws Exception {
        var model=JSON.readValue(redis.opsForValue().get(RedisKeys.BANDIT_MODEL),BanditModelDto.class);
        assertEquals(FeatureAssembler.FEATURE_ORDER,model.order());assertEquals(samples,model.n());assertEquals(lambda,model.lambda());
        for(int row=0;row<5;row++){
            assertEquals(row==0?positives:0,model.b()[row],1e-12);
            for(int col=0;col<5;col++)assertEquals((row==col?lambda:0)+(row==0&&col==0?samples:0),model.a()[row][col],1e-12);
        }
    }
}
