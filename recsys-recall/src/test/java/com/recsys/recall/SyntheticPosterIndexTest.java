package com.recsys.recall;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SyntheticPosterIndexTest {
    @TempDir Path temp;
    String dataset="d".repeat(64);
    private static final long NOW=100000L;
    private String manifest() {
        return """
                {"schema":1,"source":"SYNTHETIC_ONLY","scope":"lab","dataset":"%s","space":"lab-rgb-16x16-l2-v1",
                 "expiresAt":500000,"intended":4,"catalogSize":18,
                 "slots":[{"itemId":12,"pattern":"SEA"},{"itemId":2,"pattern":"SUN"},
                          {"itemId":3,"pattern":"HILL"},{"itemId":5,"pattern":"DUSK"}]}
                """.formatted(dataset);
    }
    private SyntheticPosterIndex load(String content,long now) throws Exception {
        var file=Files.writeString(temp.resolve("index.json"),content);
        var pin=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        return SyntheticPosterIndex.load(file,pin,"lab",dataset,now);
    }

    @Test void verifiesEverySyntheticImageCrossSizeAndRejectsForeignData() throws Exception {
        var index=load(manifest(),NOW);
        assertEquals(4,index.size());
        assertEquals(18,index.catalogSize());
        int i=0;
        for(var sample:index.examples()) {
            byte[] bytes=Base64.getDecoder().decode(sample.data());
            var query=index.encode(sample.mediaType(),bytes);
            assertEquals(List.of(List.of(12L,2L,3L,5L).get(i++)),index.nearest(query,100));
            assertThrows(IllegalArgumentException.class,()->index.encode("image/webp",bytes));
            assertThrows(IllegalArgumentException.class,()->index.encode(sample.mediaType(),Arrays.copyOf(bytes,bytes.length+1)));
        }
        assertThrows(IllegalArgumentException.class,()->index.nearest(new float[768],10));
        assertThrows(IllegalArgumentException.class,()->load(manifest().replace("16x16","32x32"),NOW));
        assertThrows(IllegalArgumentException.class,()->load(manifest().replace("SEA","SUN"),NOW));
        assertThrows(IllegalArgumentException.class,()->load(manifest().replace("\"intended\":4","\"intended\":3"),NOW));
        assertThrows(IllegalArgumentException.class,()->load(manifest(),500000));
        assertThrows(IllegalArgumentException.class,()->load(manifest().replace("SYNTHETIC_ONLY","REMOTE"),NOW));
    }

    @Test void rejectsCorruptBytesOversizedPixelsAndOpaqueDataBeforeEmbedding() throws Exception {
        var encoder=new LocalPaletteEncoder();
        var sample=load(manifest(),NOW).examples().getFirst();
        var png=Base64.getDecoder().decode(sample.data());
        assertTrue(encoder.localOnly());
        assertThrows(IllegalArgumentException.class,()->encoder.embedImage(new byte[LocalPaletteEncoder.MAX_BYTES+1]));
        assertThrows(IllegalArgumentException.class,()->encoder.embedImage(Arrays.copyOf(png,30)));
        assertThrows(IllegalArgumentException.class,()->encoder.embedText("未定义色词"));
        // 修改 IHDR 并重算 CRC，形成能通过签名和头部读取、但应在申请像素内存前被拒绝的输入。
        var buffer=java.nio.ByteBuffer.wrap(png);
        buffer.putInt(16,10000).putInt(20,10000);
        var crc=new CRC32();
        crc.update(png,12,17);
        buffer.putInt(29,(int)crc.getValue());
        assertThrows(IllegalArgumentException.class,()->encoder.embedImage(png));
        var blank=new BufferedImage(64,64,BufferedImage.TYPE_INT_ARGB);
        var out=new ByteArrayOutputStream();
        ImageIO.write(blank,"png",out);
        assertThrows(IllegalArgumentException.class,()->encoder.embedImage(out.toByteArray()));
    }
}
