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
        return new Targets(1,pin,"scope",DATA,"release-1","SANDBOX","approved",T+split,null,T+70,watermark,
                true,observations,List.of(new Retention("u0",T,true,T+7*day),new Retention("u1",T+1,true,null)));
    }
    private DefaultApplicationArguments prepare(List<Observation> observations,long watermark,long split) throws Exception {
        Path input=dir.resolve("snapshot.json"),side=dir.resolve("side.json");
        String pin=write(input,sample("scope",DATA,"SANDBOX",T,120,4));
        var target=JSON.valueToTree(targets(pin,observations,watermark,split));
        ((com.fasterxml.jackson.databind.node.ObjectNode)target).remove("fitUntil");
        byte[] data=JSON.writeValueAsBytes(target);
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

    @Test void fourWindowsFollowVisibleTimeAndCountCrossings() throws Exception {
        var snapshot=JSON.valueToTree(sample("scope",DATA,"SANDBOX",T,120,7));
        int[] times={0,1,20,21,40,41,60};
        for(var v:snapshot.get("visible")) {
            var fact=(com.fasterxml.jackson.databind.node.ObjectNode)v.get("fact");
            fact.put("at",T+times[Integer.parseInt(fact.path("id").asText().substring(1))]);
        }
        var input=dir.resolve("snapshot.json");
        var bytes=JSON.writeValueAsBytes(snapshot);
        Files.write(input,bytes);
        String pin=ExperimentReportBinding.digest(bytes);
        var args=new DefaultApplicationArguments("--observations="+input,"--observations-sha256="+pin,"--cutoff=1000000");
        var frozen=FrozenFeedback.read(args,null);
        for(long boundary:List.of(T+20,T+40,T+60)) {
            var targets=new Targets(2,pin,"scope",DATA,"release-1","SANDBOX","approved",T+20,boundary,T+60,
                    T+8*day,true,List.of(),List.of());
            if(boundary!=T+40) {
                assertThrows(PublicErrorException.class,()->ObjectiveSamplesJob.build(frozen,targets,DATA,1000000));
                continue;
            }
            var rows=ObjectiveSamplesJob.build(frozen,targets,DATA,1000000);
            assertEquals(List.of("train","calibration_fit","calibration_select","test"),
                    rows.rows().stream().map(Row::split).toList());
            assertEquals(List.of(1,1,1),rows.windows().skipped());
            assertEquals(3,rows.embargoed());
        }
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
