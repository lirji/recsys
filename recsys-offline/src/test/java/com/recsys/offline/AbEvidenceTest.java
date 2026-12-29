package com.recsys.offline;

import com.recsys.offline.AbEvidenceJob.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 固定逐用户真值，避免用同一算法生成期望。 */
class AbEvidenceTest {
    static final long T = 100000000L;
    static final String SHA = "a".repeat(64);
    static Plan plan(long offset) {
        return new Plan("isolated","SYNTHETIC","home","v3","b3",SHA,T,T+100,1,20,T+offset,
                true,5,2,0.05,0.8,0.01,0.1,0.1);
    }
    static Exposure e(String id,String user,long offset,String arm) {
        boolean model=arm.equals("onnx") && !id.equals("f");
        return new Exposure(id,user,"item",T+offset,"SYNTHETIC",true,arm,"v3",arm,model?"onnx":"rule",
                id.equals("f")?"not_ready":"ok",model?SHA:"b3");
    }
    static Click c(String id,Exposure e,long offset) {
        return new Click(id,e.id(),e.user(),e.item(),e.at()+offset,"SYNTHETIC",true,e.arm());
    }

    @Test void sameIdentityRecoveryFirstAssignmentAndUserCovariate() {
        var a=e("a","1",0,"v1"); var f=e("f","1",1,"onnx");
        var p=e("p","1",-30,"v1"); var q=e("q","2",-20,"v1");
        var t=e("t","3",99,"onnx");
        var rows=List.of(f,a,p,q,a,e("x","2",1,"v1"),t,e("u","4",0,"onnx"));
        var clicks=List.of(c("pa",p,0),c("ca",a,3),c("ca",a,3),c("again",a,1),c("late",t,19),
                c("closed",f,20), new Click("bad","a","3","item",T,"SYNTHETIC",true,"v1"),
                new Click("fake","a","1","item",T,"SYNTHETIC",true,"onnx"));
        var result=AbEvidenceJob.calculate(new Input(plan(119),rows,clicks));
        assertEquals(new Unit("v1",2,1,1.0,true),result.units().get("1"));
        assertEquals(new Unit("v1",1,0,0.0,false),result.units().get("2"));
        assertEquals(new Unit("onnx",1,1,null,false),result.units().get("3"));
        var m=result.metrics();
        assertEquals(1.0/3,m.get("v1_ctr")); assertEquals(0.5,m.get("onnx_ctr"));
        assertEquals(1.0/3,m.get("fallback_rate")); assertEquals(0.25,m.get("contamination"));
        assertEquals(2.0/3,(double)m.get("theta"),1e-10);
        assertEquals("CONTAMINATION|FALLBACK",m.get("blockers"));
        for (String key:List.of("wrong_arm","wrong_subject_or_item","repeat_click","duplicate_exposure",
                "duplicate_click_event","outside_horizon")) assertEquals(1,m.get(key));
        assertEquals(result,AbEvidenceJob.calculate(new Input(plan(119),rows.reversed(),clicks.reversed())));
        var before=AbEvidenceJob.calculate(new Input(plan(110),rows,clicks)).metrics();
        assertTrue(before.get("blockers").toString().contains("IMMATURE"));
        assertEquals(0.0,before.get("onnx_ctr")); assertEquals(1,before.get("late_click"));
    }

    @Test void reportIsImmutableAndContainsNoIdentity(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var snapshot=dir.resolve("data.json");
        var output=dir.resolve("out");
        var input=new Input(plan(120),List.of(e("private_id","private_user",0,"v1")),List.of());
        byte[] bytes=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(input);
        java.nio.file.Files.write(snapshot,bytes);
        var args=new org.springframework.boot.DefaultApplicationArguments("--snapshot="+snapshot,
                "--sha256="+ExperimentReportBinding.digest(bytes));
        var job=new AbEvidenceJob();
        job.generate(args,output); job.generate(args,output);
        try(var files=java.nio.file.Files.list(output)) {
            var paths=files.toList();
            assertEquals(2,paths.size());
            assertEquals(-1,java.nio.file.Files.mismatch(paths.getFirst(),paths.getLast()));
            var csv=java.nio.file.Files.readString(paths.getFirst());
            assertFalse(csv.contains("private_"));
            assertTrue(csv.startsWith("bucket,impressions,clicks,ctr,users,input_sha256,"));
            assertTrue(csv.contains("\nonnx,0,0,,0,"));
            assertEquals(1,csv.lines().map(s -> s.split(",",-1).length).distinct().count());
        }
        java.nio.file.Files.writeString(snapshot,"changed");
        assertThrows(IllegalArgumentException.class,()->job.generate(args,output));
    }

    @Test void unauditableExposureIsRetainedButShadowAndUnverifiedClicksAreExcluded() {
        var unknown=new Exposure("unknown","u","1",T,"SYNTHETIC",true,"onnx",null,null,null,null,null);
        var shadow=new Exposure("shadow","u","1",T,"SHADOW",true,"v1",null,null,null,null,null);
        var clicks=List.of(new Click("c","unknown","u","1",T,"SYNTHETIC",false,"onnx"),
                new Click("s","shadow","u","1",T,"SHADOW",true,"v1"));
        var result=AbEvidenceJob.calculate(new Input(plan(120),List.of(unknown,shadow),clicks));
        assertEquals(new Unit("onnx",1,0,null,false),result.units().get("u"));
        assertEquals(1.0,result.metrics().get("missing_rate"));
        for (var key:List.of("excluded_traffic","excluded_click_traffic","unverified"))
            assertEquals(1,result.metrics().get(key));
        assertTrue(result.metrics().get("blockers").toString().contains("MISSING_EVIDENCE"));
    }

    @Test void missingAndZeroBaselineNeverSelectLargestArm() {
        var t=e("t","1",0,"onnx");
        var absent=AbEvidenceJob.calculate(new Input(plan(120),List.of(t),List.of())).metrics();
        assertNull(absent.get("v1_ctr")); assertTrue(absent.get("blockers").toString().contains("NO_BASELINE"));
        var zero=AbEvidenceJob.calculate(new Input(plan(120),List.of(t,e("v","2",1,"v1")),List.of())).metrics();
        assertNull(zero.get("raw_lift"));
        assertThrows(IllegalArgumentException.class,()->AbEvidenceJob.calculate(new Input(plan(120),
                List.of(t,e("t","2",1,"onnx")),List.of())));
    }
}
