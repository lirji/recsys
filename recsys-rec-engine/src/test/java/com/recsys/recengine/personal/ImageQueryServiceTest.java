package com.recsys.recengine.personal;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.personal.PersonalIdentity;
import com.recsys.platform.web.PublicHttpException;
import com.recsys.recall.LocalPaletteEncoder;
import com.recsys.recall.SyntheticPosterIndex;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.recsys.platform.web.PersonalRequests.denied;

class ImageQueryServiceTest {
    @TempDir Path dir;
    private static final PersonalIdentity P=PersonalIdentity.fromClaims("test","issuer","org","person","client","a");
    private static final PersonalIdentity B=PersonalIdentity.fromClaims("test","issuer","org","other","client","a");
    private static final PersonalIdentity C=PersonalIdentity.fromClaims("test","issuer","org","person","client","b");
    final PersonalSearchService gate=mock(PersonalSearchService.class);
    final AtomicLong now=new AtomicLong(100000);
    ImageQueryService images;
    SyntheticPosterIndex index;

    static SyntheticPosterIndex index(Path dir,long time) throws Exception {
        var f=Files.writeString(dir.resolve("samples.json"),"""
                {"schema":1,"source":"SYNTHETIC_ONLY","scope":"test","dataset":"%s","space":"lab-rgb-16x16-l2-v1",
                 "expiresAt":%d,"intended":2,"catalogSize":3,
                 "slots":[{"itemId":10,"pattern":"SEA"},{"itemId":11,"pattern":"SUN"}]}
                """.formatted("d".repeat(64),time+100000));
        var pin=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)));
        return SyntheticPosterIndex.load(f,pin,"test","d".repeat(64),time);
    }

    @BeforeEach void setup() throws Exception {
        index=index(dir,now.get());
        images=new ImageQueryService(gate,index,10,now::get);
    }
    @AfterEach void close() { images.close(); }

    private ImageQueryService.View submit(UUID id,int pos) {
        var example=index.examples().get(pos);
        byte[] data=Base64.getDecoder().decode(example.data());
        return images.put(P,id,example.mediaType(),data.length,new ByteArrayInputStream(data));
    }
    @Test void idempotentReferencesAreDeviceAndUserBoundAndExpire() throws Exception {
        UUID id=UUID.randomUUID();
        var receipt=submit(id,0);
        assertThat(receipt).isEqualTo(submit(id,0)).isEqualTo(images.read(P,id));
        assertThatThrownBy(()->submit(id,1)).isInstanceOf(PublicHttpException.class);
        UUID ref=UUID.fromString(receipt.imageRef());
        assertThat(ref).isNotEqualTo(id);
        assertThatThrownBy(()->images.resolve(B,ref)).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->images.resolve(C,ref)).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->images.read(B,id)).isInstanceOf(PublicHttpException.class);
        images.remove(B,id);
        var visual=images.resolve(P,ref);
        assertThat(visual.reader().call()).containsExactly(10L);
        now.addAndGet(10_001);
        images.sweep();
        assertThat(images.storedVectors()).isZero();
        assertThat(images.read(P,id).state()).isEqualTo("EXPIRED");
        assertThat(submit(id,0).imageRef()).isNull();
        assertThatThrownBy(visual.check()::run).isInstanceOf(PublicHttpException.class);
    }

    @Test void rejectUnknownPayloadBoundTwoConcurrentOwnersAndCleanOnRevocation() {
        byte[] bad=new byte[500];
        UUID id=UUID.randomUUID();
        assertThatThrownBy(()->images.put(P,id,"image/png",-1,new ByteArrayInputStream(bad))).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->images.put(P,id,"image/jpeg",LocalPaletteEncoder.MAX_BYTES+1,InputStream.nullInputStream()))
                .isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->images.put(P,id,"image/svg+xml",0,InputStream.nullInputStream())).isInstanceOf(PublicHttpException.class);
        var ref=UUID.fromString(submit(id,0).imageRef());
        var second=UUID.randomUUID();
        submit(second,1);
        assertThatThrownBy(()->submit(UUID.randomUUID(),0)).isInstanceOf(PublicHttpException.class);
        assertThat(images.storedVectors()).isEqualTo(2);
        var visual=images.resolve(P,ref);
        doThrow(denied()).when(gate).imagesAllowed(P);
        images.sweep();
        assertThat(images.storedVectors()).isZero();
        assertThatThrownBy(visual.check()::run).isInstanceOf(PublicHttpException.class);
        assertThat(images.remove(P,id).state()).isEqualTo("DELETED");
        assertThat(images.remove(P,id)).isEqualTo(images.remove(P,id));
    }

    @Test void tombstonesCannotExhaustOtherUsersAndCleanupDoesNotNeedReadService() {
        var original=UUID.randomUUID();
        submit(original,0);
        for(int i=0;i<31;i++) images.remove(P,UUID.randomUUID());
        assertThatThrownBy(()->images.remove(P,UUID.randomUUID())).isInstanceOf(PublicHttpException.class);
        assertThat(images.remove(B,UUID.randomUUID()).state()).isEqualTo("DELETED");
        assertThat(images.remove(P,original).state()).isEqualTo("DELETED");
        now.addAndGet(620000);
        images.sweep();
        assertThat(images.storedVectors()).isZero();
        assertThat(images.remove(P,UUID.randomUUID()).state()).isEqualTo("DELETED");
    }

    @Test void cancellationBeforeStartAndWhileInferenceFinishesNeverRepublishes() throws Exception {
        UUID first=UUID.randomUUID();
        images.remove(P,first);
        assertThat(submit(first,0).state()).isEqualTo("DELETED");
        var arrived=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        var count=new AtomicInteger();
        doAnswer(call->{
            if(count.incrementAndGet()==2) {
                arrived.countDown();
                assertThat(resume.await(4,TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(gate).imagesAllowed(P);
        UUID command=UUID.randomUUID();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var pending=pool.submit(()->submit(command,0));
            try {
                assertThat(arrived.await(3,TimeUnit.SECONDS)).isTrue();
                assertThat(images.read(P,command).state()).isEqualTo("PENDING");
                images.remove(P,command);
            } finally { resume.countDown(); }
            assertThatThrownBy(()->pending.get(3,TimeUnit.SECONDS)).hasCauseInstanceOf(PublicHttpException.class);
            assertThat(images.read(P,command).state()).isEqualTo("DELETED");
            assertThat(images.storedVectors()).isZero();
        }
    }

    @Test void invalidLengthNeverReservesCommandAndDeletedReferenceStaysDead() {
        var id=UUID.randomUUID();
        var sample=index.examples().getFirst();
        byte[] bytes=Base64.getDecoder().decode(sample.data());
        // 这里验证服务层流式读取上限。网关另有更小的 192 KiB 请求限制。
        var oversized=new ByteArrayInputStream(new byte[LocalPaletteEncoder.MAX_BYTES+2]);
        assertThatThrownBy(()->images.put(P,id,sample.mediaType(),-1,oversized))
                .isInstanceOfSatisfying(PublicHttpException.class,e->assertThat(e.errorCode()).isEqualTo(ErrorCode.PAYLOAD_TOO_LARGE));
        assertThat(oversized.available()).isOne();
        assertThatThrownBy(()->images.put(P,id,sample.mediaType(),bytes.length+1,new ByteArrayInputStream(bytes)))
                .isInstanceOfSatisfying(PublicHttpException.class,e->assertThat(e.errorCode()).isEqualTo(ErrorCode.BAD_REQUEST));
        var accepted=images.put(P,id,sample.mediaType(),-1,new ByteArrayInputStream(bytes));
        var ref=UUID.fromString(accepted.imageRef());
        var selected=images.resolve(P,ref);
        var removed=images.remove(P,id);
        assertThat(removed.state()).isEqualTo("DELETED");
        assertThat(removed.imageRef()).isNull();
        assertThat(submit(id,0)).isEqualTo(removed);
        assertThatThrownBy(selected.check()::run).isInstanceOf(PublicHttpException.class);
        assertThatThrownBy(()->images.resolve(P,ref)).isInstanceOf(PublicHttpException.class);
        assertThat(images.storedVectors()).isZero();
    }
}
