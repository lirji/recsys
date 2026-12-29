package com.recsys.user;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.common.personal.Preferences.*;
import com.recsys.user.persistence.config.UserPersistenceConfiguration;
import com.recsys.user.persistence.mapper.PreferenceMapper;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

@Testcontainers
class PreferencePostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    static final PersonalIdentity A=person("user-a","mobile");
    static final PersonalIdentity B=person("user-b","mobile");
    private AnnotationConfigApplicationContext context;
    private PreferenceService service;
    private JdbcTemplate db;

    private static PersonalIdentity person(String name,String client) {
        return PersonalIdentity.fromClaims("isolated","https://test.invalid","test",name,client,"session");
    }

    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        db=new JdbcTemplate(source);
        db.execute("DROP SCHEMA IF EXISTS preferences_v1 CASCADE");
        db.execute("CREATE TABLE IF NOT EXISTS app_user(user_id bigint PRIMARY KEY)");
        db.execute("INSERT INTO app_user VALUES (42),(43) ON CONFLICT DO NOTHING");
        db.execute(new ClassPathResource("db/preferences/V001__preference.sql").getContentAsString(StandardCharsets.UTF_8));
        for(var p:List.of(A,B))db.update("""
            INSERT INTO preferences_v1.preference_head(scope,subject,source,user_id,approval,enabled,write_rules,
                    measure,sessions,valid_until,soft_ttl_seconds,block_ttl_seconds,soft_permille)
            VALUES (?,?,?,?,'test',true,true,true,false,now()+interval '1 day',3600,0,350)
            """,p.scope(),p.subject(),p.source(),p==A?42:43);
        context=new AnnotationConfigApplicationContext();
        context.registerBean("dataSource",DataSource.class,()->source);
        context.register(UserPersistenceConfiguration.class);
        context.refresh();
        service=new PreferenceService(context.getBean(PreferenceMapper.class),source,"isolated",true);
    }
    @AfterEach void close() { if(context!=null)context.close(); }

    private Change command(long version,Kind kind,long item) {
        return new Change(UUID.randomUUID(),version,kind,UUID.randomUUID(),item,kind==Kind.LESS_CATEGORY?"Adventure":null,null);
    }
    private void rejected(ErrorCode code,org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(PublicErrorException.class,e->assertThat(e.errorCode()).isEqualTo(code));
    }

    @Test void scopeSourceExpiryAndRevocationAreCheckedOnEveryAccess() {
        assertThat(service.read(A).userId()).isEqualTo(42);
        var wrong=person("user-a","other-app");
        rejected(ErrorCode.FORBIDDEN,()->service.read(wrong));
        rejected(ErrorCode.FORBIDDEN,()->service.read(person("unbound","mobile")));
        var c=command(0,Kind.BLOCK_ITEM,8);
        var receipt=service.change(A,c);
        assertThat(service.change(A,c)).isEqualTo(receipt);
        assertThat(service.find(B,c.commandId())).isEmpty();
        assertThat(service.read(B).blocked(8)).isFalse();
        var other=new Change(c.commandId(),0,Kind.BLOCK_ITEM,c.deliveryId(),9L,null,null);
        rejected(ErrorCode.CONFLICT,()->service.change(A,other));
        db.update("UPDATE preferences_v1.preference_head SET enabled=false WHERE user_id=42");
        rejected(ErrorCode.FORBIDDEN,()->service.find(A,c.commandId()));
        rejected(ErrorCode.FORBIDDEN,()->service.change(A,c));
        db.update("UPDATE preferences_v1.preference_head SET enabled=true,valid_until=now()-interval '1 second'");
        rejected(ErrorCode.FORBIDDEN,()->service.read(A));
        assertThat(db.queryForObject("SELECT count(*) FROM preferences_v1.preference_access WHERE NOT allowed",Integer.class)).isEqualTo(5);
    }

    @Test void hardRulesSurviveStopWritesSoftRulesExpireAndRevocationRestores() {
        var soft=service.change(A,command(0,Kind.LESS_CATEGORY,7));
        assertThat(service.read(A).weight(12,"Adventure")).isEqualTo(350);
        assertThat(service.read(A).weight(12,"Comedy")).isEqualTo(1000);
        var renewed=service.change(A,command(1,Kind.LESS_CATEGORY,8));
        assertThat(soft.ruleId()).isEqualTo(renewed.ruleId());
        var hard=command(2,Kind.BLOCK_ITEM,8);
        var receipt=service.change(A,hard);
        db.update("UPDATE preferences_v1.preference_rule SET expires_at=now()-interval '1 second' WHERE kind='LESS_CATEGORY'");
        var paused=new PreferenceService(context.getBean(PreferenceMapper.class),context.getBean(DataSource.class),"isolated",false);
        assertThat(paused.change(A,hard)).isEqualTo(receipt);
        assertThat(paused.read(A).blocked(8)).isTrue();
        assertThat(paused.read(A).weight(12,"Adventure")).isEqualTo(1000);
        rejected(ErrorCode.FORBIDDEN,()->paused.change(A,command(3,Kind.BLOCK_ITEM,7)));
        var revoke=new Change(UUID.randomUUID(),3,Kind.REVOKE,null,null,null,receipt.ruleId());
        service.change(A,revoke);
        assertThat(service.read(A).rules()).isEmpty();
        assertThat(service.read(A).revision()).isEqualTo(4);
    }

    @Test void devicesCannotOverwriteEachOther() throws Exception {
        var start=new CyclicBarrier(2);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var results=List.of(7L,8L).stream().map(item->pool.submit(()->{
                var c=command(0,Kind.BLOCK_ITEM,item);
                start.await(5,TimeUnit.SECONDS);
                try { service.change(A,c);return "ok"; }
                catch(PublicErrorException ex) { return ex.errorCode().name(); }
            })).toList();
            assertThat(List.of(results.get(0).get(8,TimeUnit.SECONDS),results.get(1).get(8,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("ok","CONFLICT");
        }
        assertThat(service.read(A).rules()).hasSize(1);
        assertThat(db.queryForObject("SELECT count(*) FROM preferences_v1.preference_outbox",Integer.class)).isOne();
    }

    @Test void notificationFailureRollsBackRuleVersionAndReceipt() {
        var c=command(0,Kind.NOT_INTERESTED,1);
        db.execute("ALTER TABLE preferences_v1.preference_outbox ADD CONSTRAINT reject CHECK (version<0)");
        assertThatThrownBy(()->service.change(A,c)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(service.find(A,c.commandId())).isEmpty();
        assertThat(service.read(A).revision()).isZero();
        assertThat(service.read(A).rules()).isEmpty();
        db.execute("ALTER TABLE preferences_v1.preference_outbox DROP CONSTRAINT reject");
        assertThat(service.change(A,c).version()).isOne();
    }
}
