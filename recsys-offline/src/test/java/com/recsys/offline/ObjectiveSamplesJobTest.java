package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.ObjectiveSamplesJob.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static com.recsys.offline.FrozenFeedbackTest.*;
import static org.junit.jupiter.api.Assertions.*;

class ObjectiveSamplesJobTest {
    @TempDir Path dir;
    final long day=86_400_000L;

    private Targets targets(String pin,List<Observation> observations,long watermark,long split) {
        return new Targets(1,pin,"scope",DATA,"release-1","SANDBOX","approved",T+split,T+70,watermark,
                true,observations,List.of(new Retention("u0",T,true,T+7*day),new Retention("u1",T+1,true,null)));
    }
    private DefaultApplicationArguments prepare(List<Observation> observations,long watermark,long split) throws Exception {
        Path input=dir.resolve("snapshot.json"),side=dir.resolve("side.json");
        String pin=write(input,sample("scope",DATA,"SANDBOX",T,120,4));
        byte[] data=JSON.writeValueAsBytes(targets(pin,observations,watermark,split));
        Files.write(side,data);
        return new DefaultApplicationArguments("--observations="+input,"--observations-sha256="+pin,
                "--targets="+side,"--targets-sha256="+ExperimentReportBinding.digest(data),
                "--output="+dir.resolve("out.json"),"--cutoff=1000000");
    }
    private Samples result() throws Exception {
        String raw=Files.readString(dir.resolve("out.json"));
        for(var v:List.of("e0","u0","item","qualified","event-1")) assertFalse(raw.contains("\""+v+"\""));
        return JSON.readValue(raw,Samples.class);
    }

    @Test void replaySeekMaturityAndConditionalMasking() throws Exception {
        var a=new Play("event-1",T+3,0,60);
        var b=new Play("event-2",T+4,50,140);
        var obs=new Observation("e0","u0","item",true,100L,List.of(b,a,a),true,T+2);
        var args=prepare(List.of(obs,obs),T+8*day+1,50);
        var job=new ObjectiveSamplesJob();
        job.run(args);
        var s=result();
        assertEquals(4,s.rows().size());
        Row row=s.rows().getFirst();
        assertEquals(new Row("train",row.dense(),"SHORT",1,1,1.0,1,1),row);
        assertEquals(2,s.retentionUsers()); assertEquals(1,s.retained());
        for(var r:s.rows().subList(1,4)) {
            assertEquals(0,r.click());assertNull(r.play());assertNull(r.watched());assertNull(r.favorite());
        }
        assertThrows(PublicErrorException.class,()->job.run(args));
    }

    @Test void unavailableDurationAndUnclosedRetentionAreNotZeros() throws Exception {
        var obs=new Observation("e0","u0","item",true,null,List.of(new Play("p",T+3,10,22)),false,null);
        new ObjectiveSamplesJob().run(prepare(List.of(obs),T+7*day+1,50));
        var data=result();
        var row=data.rows().getFirst();
        assertEquals(1,row.play());assertNull(row.watched());assertNull(row.completed());assertNull(row.favorite());
        assertEquals(0,data.retentionUsers());
    }

    @Test void embargoAndPlaybackUnion() throws Exception {
        var obs=new Observation("e0","u0","item",true,100L,
                List.of(new Play("p",T+2,0,30),new Play("q",T+4,20,40),new Play("r",T+5,60,80)),true,null);
        new ObjectiveSamplesJob().run(prepare(List.of(obs),T+8*day,20));
        var data=result();
        assertEquals(3,data.embargoed());
        var row=data.rows().getFirst();
        assertEquals(.6,row.watched());assertEquals(0,row.completed());assertEquals(0,row.favorite());
    }

    @Test void excludesOtherSubjectsClocksConflictsAndUnpinnedPayload() throws Exception {
        var p=new Play("p",T+3,0,30);
        var job=new ObjectiveSamplesJob();
        for(var invalid:List.of(
                new Observation("e0","u1","item",true,100L,List.of(p),true,null),
                new Observation("e1","u1","item",true,100L,List.of(p),true,null),
                new Observation("e0","u0","item",true,100L,List.of(p,new Play("p",T+4,0,30)),true,null),
                new Observation("e0","u0","item",true,100L,List.of(new Play("p",T+20,0,30)),true,null),
                new Observation("e0","u0","item",true,100L,List.of(p),true,T))) {
            var args=prepare(List.of(invalid),T+8*day,50);
            assertThrows(PublicErrorException.class,()->job.run(args));
        }
        var args=prepare(List.of(),T+8*day,50);
        Files.writeString(dir.resolve("side.json"),"{}");
        assertThrows(PublicErrorException.class,()->job.run(args));
        assertFalse(Files.exists(dir.resolve("out.json")));
    }
}
