package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.content.TitleDictionary.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TitleDictionaryJobTest {
    @Test void pinsActualBytesAndRejectsMalformedDelivery(@TempDir Path dir) throws Exception {
        var change=new Change(new Key("lab","g1"),"d".repeat(64),"approved",1,"0".repeat(64),
                List.of(new Document(1,false,List.of(new Word("zh","title","桥头","lab",true)))));
        byte[] bytes=ReleaseAuditPlan.JSON.writeValueAsBytes(change);
        String digest=JobRunService.hash(bytes);
        Path f=Files.write(dir.resolve("batch.json"),bytes);
        assertEquals(change,TitleDictionaryJob.read(f,digest));
        Path link=Files.createSymbolicLink(dir.resolve("link"),f);
        assertThrows(PublicErrorException.class,()->TitleDictionaryJob.read(link,digest));
        assertThrows(PublicErrorException.class,()->TitleDictionaryJob.read(f,"0".repeat(64)));
        String good=Files.readString(f);
        for(String invalid:List.of(good+"{}",good.replace("\"suggest\":true","\"suggest\":\"true\""),
                good.replace("\"deleted\":false","\"deleted\":false,\"deleted\":true"),"null")) {
            Files.writeString(f,invalid);
            String hash=JobRunService.hash(Files.readAllBytes(f));
            assertThrows(PublicErrorException.class,()->TitleDictionaryJob.read(f,hash));
        }
    }
}
