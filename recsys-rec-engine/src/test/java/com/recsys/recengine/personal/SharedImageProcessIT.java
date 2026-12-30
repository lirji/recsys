package com.recsys.recengine.personal;

import com.recsys.common.personal.PersonalIdentity;
import com.recsys.persistence.spring.SpringSqlSessions;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recall.SyntheticPosterIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 41 两个独立 JVM 不共享内存、缓存或连接。只验证服务与共享库边界，身份由合成夹具提供。 */
class SharedImageProcessIT {
    @TempDir Path temp;

    @Test void crossProcessDeleteFencesOriginalWriterAfterRestart() throws Exception {
        try(var pg=new PostgreSQLContainer<>("postgres:16-alpine")) {
            pg.start();
            var db=new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()));
            db.execute(new ClassPathResource("db/personal-images/V001__temporary.sql")
                    .getContentAsString(StandardCharsets.UTF_8));
            ImageQueryServiceTest.index(temp,System.currentTimeMillis());
            Path source=temp.resolve("samples.json");
            var pin=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source)));
            String id=UUID.randomUUID().toString();
            for(String stage:List.of("submit","read-delete","restart")) {
                var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin/java").toString(),
                        "-XX:ActiveProcessorCount=2","-Xmx384m","-cp",System.getProperty("surefire.test.class.path"),
                        SharedImageProcessIT.class.getName(),stage,id,source.toString(),pin);
                builder.environment().clear();
                builder.environment().putAll(Map.of("IMAGE_DB",pg.getJdbcUrl(),"IMAGE_USER",pg.getUsername(),
                        "IMAGE_PASSWORD",pg.getPassword()));
                var child=builder.redirectErrorStream(true).redirectOutput(temp.resolve(stage+".log").toFile()).start();
                try {
                    assertThat(child.waitFor(30,TimeUnit.SECONDS)).as(stage).isTrue();
                    assertThat(child.exitValue()).as(stage).isZero();
                } finally {
                    if(child.isAlive()) child.destroyForcibly().waitFor();
                }
                assertThat(db.queryForObject("SELECT count(*) FROM personal_image_command",Integer.class)).isEqualTo(1);
                int stored=db.queryForObject("SELECT count(*) FROM personal_image_command WHERE pattern_hash!=''",Integer.class);
                assertThat(stored).isEqualTo(stage.equals("submit")?1:0);
            }
        }
    }

    /** 每轮均重新加载同一份签准样板，断开前一进程后再读取或重放。 */
    public static void main(String[] args) throws Exception {
        var db=new DriverManagerDataSource(System.getenv("IMAGE_DB"),System.getenv("IMAGE_USER"),
                System.getenv("IMAGE_PASSWORD"));
        var session=new SqlSessionTemplate(SpringSqlSessions.create(db,"classpath*:mapper/*/primary/**/*.xml"));
        var user=PersonalIdentity.fromClaims("test","issuer","org","a","client",null);
        var other=PersonalIdentity.fromClaims("test","issuer","org","b","client",null);
        UUID id=UUID.fromString(args[1]);
        var index=SyntheticPosterIndex.load(Path.of(args[2]),args[3],"test","d".repeat(64),System.currentTimeMillis());
        try(var service=new ImageQueryService(mock(PersonalSearchService.class),index,90,
                new SharedImageCommands(session,"test"))) {
            if(args[0].equals("read-delete")) {
                var view=service.read(user,id);
                assertThatThrownBy(()->service.read(other,id)).isInstanceOf(PublicHttpException.class);
                var visual=service.resolve(user,UUID.fromString(view.imageRef()));
                assertThat(visual.reader().call()).containsExactly(10L);
                service.remove(user,id);
                assertThatThrownBy(visual.check()::run).isInstanceOf(PublicHttpException.class);
            } else {
                var example=index.examples().getFirst();
                byte[] bytes=Base64.getDecoder().decode(example.data());
                var result=service.put(user,id,example.mediaType(),bytes.length,new ByteArrayInputStream(bytes));
                if(args[0].equals("submit")) assertThat(result.imageRef()).isNotNull();
                else {
                    assertThat(result.state()).isEqualTo("DELETED");
                    assertThat(result.imageRef()).isNull();
                }
            }
        }
    }
}
