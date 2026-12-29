package com.recsys.content;

import com.recsys.common.error.PublicErrorException;
import com.recsys.content.TitleDictionary.*;
import com.recsys.content.persistence.model.CatalogTable;
import com.recsys.persistence.spring.SpringSqlSessions;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class TitleDictionaryPostgresTest {
    @Container static final PostgreSQLContainer<?> PG=new PostgreSQLContainer<>("postgres:16-alpine");
    static final String DATA="d".repeat(64),ZERO="0".repeat(64),A="a".repeat(64),B="b".repeat(64);
    static final Key KEY=new Key("scope","v1");
    TitleDictionary dictionary;
    JdbcTemplate sql;

    @BeforeEach void setup() throws Exception {
        var db=new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        sql=new JdbcTemplate(db);
        sql.execute("DROP SCHEMA IF EXISTS search_v2 CASCADE; DROP TABLE IF EXISTS item, search_alias");
        sql.execute("""
                CREATE TABLE item(item_id bigint PRIMARY KEY,title text,category text);
                COMMENT ON TABLE item IS '隔离标题测试目录';
                COMMENT ON COLUMN item.item_id IS '目录物品';
                COMMENT ON COLUMN item.title IS '当前标题';
                COMMENT ON COLUMN item.category IS '目录分类';
                INSERT INTO item VALUES(1,'蓝色灯塔 (2021)','旅行'),(2,'蓝色灯塔 (2002)','历史'),(3,'星河书屋','文化');
                """);
        for(String name:List.of("V001__aliases.sql","V002__title_dictionary.sql")) {
            sql.execute(new ClassPathResource("db/search/"+name).getContentAsString(StandardCharsets.UTF_8));
        }
        sql.update("""
                INSERT INTO search_v2.dictionary(scope,generation,dataset,approval,tokenizer,digest,valid_until)
                VALUES('scope','v1',?,'approved','title-grams-v1',?,now()+interval '2 hours')
                """,DATA,ZERO);
        var sessions=new SqlSessionTemplate(SpringSqlSessions.create(db,"classpath*:mapper/content/primary/**/*.xml"));
        dictionary=new TitleDictionary(sessions,CatalogTable.OWNED,KEY,DATA);
    }

    private Word word(String kind,String label,boolean allowed) {
        return new Word("zh",kind,label,"license-1",allowed);
    }
    private Change initial() {
        return new Change(KEY,DATA,"approved",1,ZERO,List.of(
                new Document(1,false,List.of(word("title","蓝色灯塔 (2021)",true),word("alias","海边灯塔",false),
                        word("pinyin","Lan Se Deng Ta",true),word("initials","LSDT",true))),
                new Document(2,false,List.of(word("title","蓝色灯塔 (2002)",true))),
                new Document(3,false,List.of(word("title","星河书屋",true)))));
    }

    @Test void replayIncrementalDeletionAndSourceRevocation() {
        assertThrows(IllegalStateException.class,dictionary::current);
        var batch=initial();
        assertEquals(0,dictionary.checkpoint("approved",List.of(A,B)));
        assertTrue(dictionary.synchronize(batch,A));
        assertEquals(1,dictionary.checkpoint("approved",List.of(A,B)));
        assertThrows(PublicErrorException.class,()->dictionary.checkpoint("approved",List.of(B)));
        assertThrows(PublicErrorException.class,()->dictionary.checkpoint("unapproved",List.of(A,B)));
        assertFalse(dictionary.synchronize(batch,A));
        assertThrows(PublicErrorException.class,()->dictionary.synchronize(batch,B));
        assertThrows(IllegalStateException.class,dictionary::current);
        sql.update("UPDATE search_v2.dictionary SET active=true");
        assertEquals(2,dictionary.candidates("蓝色","zh",true,10).matches().size());
        var exact=dictionary.candidates("蓝色灯塔 ２０２１","zh",false,20).matches().getFirst();
        assertEquals(1,exact.itemId());assertEquals(1,exact.coverage(),1e-8);
        assertEquals("Lan Se Deng Ta",dictionary.candidates("ＬＡＮＳＥ","zh",true,10).matches().getFirst().display());
        assertEquals("lsdt",dictionary.candidates("lsd","zh",true,10).matches().getFirst().norm());
        assertTrue(dictionary.candidates("海边","zh",true,20).matches().isEmpty());
        assertEquals(1,dictionary.candidates("海边","zh",false,20).matches().getFirst().itemId());
        assertThrows(PublicErrorException.class,()->dictionary.synchronize(new Change(KEY,DATA,"approved",3,A,batch.documents()),B));
        var update=new Change(KEY,DATA,"approved",2,A,List.of(new Document(1,true,List.of()),
                new Document(2,false,List.of(word("translation","蓝岸往事",true)))));
        assertTrue(dictionary.synchronize(update,B));
        assertThrows(PublicErrorException.class,()->dictionary.synchronize(batch,A));
        assertTrue(dictionary.candidates("蓝色","zh",true,10).matches().isEmpty());
        assertTrue(dictionary.candidates("lsdt","zh",false,10).matches().isEmpty());
        assertEquals(1,dictionary.candidates("蓝岸","zh",true,10).matches().size());
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM search_v2.gram WHERE item_id=1",Integer.class));
        sql.update("DELETE FROM item WHERE item_id=2");
        assertTrue(dictionary.candidates("蓝岸","zh",true,10).matches().isEmpty());
        sql.update("UPDATE search_v2.dictionary SET valid_until=clock_timestamp()");
        assertThrows(IllegalStateException.class,()->dictionary.candidates("星河","zh",true,1));
    }

    @Test void concurrentReplayAndPartialBatchRollback() throws Exception {
        var input=initial();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var results=new ArrayList<Future<Boolean>>();
            for(int n=0;n<6;n++) results.add(pool.submit(()->dictionary.synchronize(input,A)));
            int advanced=0;
            for(var r:results) if(r.get(12,TimeUnit.SECONDS)) advanced++;
            assertEquals(1,advanced);
        }
        sql.update("UPDATE search_v2.dictionary SET active=true");
        sql.execute("ALTER TABLE search_alias ADD CONSTRAINT reject_change CHECK (display_name IS DISTINCT FROM '冲突词')");
        var failed=new Change(KEY,DATA,"approved",2,A,List.of(new Document(1,true,List.of()),
                new Document(2,false,List.of(word("title","冲突词",true)))));
        assertThrows(org.springframework.dao.DataAccessException.class,()->dictionary.synchronize(failed,B));
        assertEquals(1,dictionary.current().revision());
        assertEquals(2,dictionary.candidates("蓝色","zh",true,10).matches().size());
    }
}
