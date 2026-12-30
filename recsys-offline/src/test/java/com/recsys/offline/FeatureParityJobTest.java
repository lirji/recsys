package com.recsys.offline;

import com.recsys.common.feature.FeatureSchema;
import com.recsys.common.feature.FeatureSchema.Field;
import com.recsys.offline.FeatureParityJob.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FeatureParityJobTest {
    private static final String KEY = FeatureSchema.BASIC.getFirst();

    private FeatureSchema schema(List<String> order, boolean cycle) {
        return new FeatureSchema(order.stream().map(c -> new Field(c,"item","FLOAT",0,0.001,100,10,50,
                "stats","v1","public",cycle ? List.of(KEY) : List.of())).toList());
    }

    @Test void rejectsCyclesAndReorderedColumns() {
        assertThrows(IllegalArgumentException.class,()->schema(FeatureSchema.BASIC,true));
        assertThrows(IllegalArgumentException.class,()->schema(FeatureSchema.BASIC.reversed(),false));
        assertEquals(8,schema(FeatureSchema.EXTENDED,false).fields().size());
        assertFalse(new Field("n","item","INT",0,0,50,5,10,"db","v1","public",List.of()).accepts(1.1));
    }

    @Test void lateRevisionMaskExpiryAndDeletionSurviveGenerationRollback() {
        var schema = schema(FeatureSchema.BASIC,false);
        var history = List.of(new Revision(KEY,10,15,1,0),new Revision(KEY,10,25,2,3),
                new Revision(KEY,30,30,1,4));
        var missing = new HashMap<String,Cell>();
        FeatureSchema.BASIC.forEach(k -> missing.put(k,new Cell(0,true)));
        var zero = new HashMap<>(missing);
        zero.put(KEY,new Cell(0,false));
        var updated = new HashMap<>(missing);
        updated.put(KEY,new Cell(3.0005,false));
        assertTrue(FeatureParityJob.compare(schema,List.of(
                new Sample(20,history,List.of(),zero),new Sample(25,history,List.of(),updated),
                new Sample(25,history,List.of(21L),missing),new Sample(80,history,List.of(),missing))).passed());
        assertEquals(2L,FeatureParityJob.compare(schema,List.of(new Sample(20,history,List.of(),missing),
                new Sample(25,history,List.of(21L),updated))).mismatches().get(KEY));
        assertFalse(FeatureParityJob.compare(schema,List.of()).passed());
    }
    @Test void pinnedAuditBindsGenerationAndRetainsLegacyIdentity(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var codec=ReleaseAuditPlan.JSON;
        var sha="a".repeat(64);
        var release="lab:"+UUID.randomUUID();
        var plan=new ReleaseAuditPlan(1,"RELEASE_AUDIT","lab","test",30,1,"release-v1",
                sha,20,release,sha,"none","none","none","none","none");
        var raw=codec.valueToTree(plan);
        var node=(com.fasterxml.jackson.databind.node.ObjectNode)raw;
        node.remove("paritySha");
        byte[] old=codec.writeValueAsBytes(node);
        String oldPin=JobRunService.hash(old);
        java.nio.file.Files.write(dir.resolve(oldPin+".json"),old);
        assertEquals(plan,ReleaseAuditPlan.read(dir,oldPin));
        var cells=new HashMap<String,Cell>();
        FeatureSchema.BASIC.forEach(k -> cells.put(k,new Cell(0,true)));
        cells.put(KEY,new Cell(0,false));
        var sample=new Sample(20000,List.of(new Revision(KEY,19000,19999,1,0)),List.of(),cells);
        var golden=new Golden("lab",sha,release,sha,schema(FeatureSchema.BASIC,false),List.of(sample));
        byte[] input=codec.writeValueAsBytes(golden);
        String pin=JobRunService.hash(input);
        var file=java.nio.file.Files.write(dir.resolve(pin+".json"),input);
        node.put("schemaVersion",2).put("paritySha",pin);
        byte[] updated=codec.writeValueAsBytes(node);
        String id=JobRunService.hash(updated);
        java.nio.file.Files.write(dir.resolve(id+".json"),updated);
        var v2=ReleaseAuditPlan.read(dir,id);
        assertNotEquals(plan.key(id),v2.key(id));
        assertFalse(FeatureParityJob.verify(dir,v2).passed()); // 事件已越出窗口
        var job=new ReleaseAuditJob(new org.springframework.mock.env.MockEnvironment()
                .withProperty("JOBS_PLAN_DIR",dir.toString()).withProperty("JOBS_SCOPE","lab"));
        assertThrows(com.recsys.common.error.PublicErrorException.class,()->job.execute("VALIDATE",id,0,"cli"));
        cells.put(KEY,new Cell(0,true));
        byte[] corrected=codec.writeValueAsBytes(golden);
        String fixed=JobRunService.hash(corrected);
        java.nio.file.Files.write(dir.resolve(fixed+".json"),corrected);
        node.put("paritySha",fixed);
        byte[] correctPlan=codec.writeValueAsBytes(node);
        String correctedId=JobRunService.hash(correctPlan);
        java.nio.file.Files.write(dir.resolve(correctedId+".json"),correctPlan);
        assertEquals("VALIDATED",job.execute("VALIDATE",correctedId,0,"cli").state());
        java.nio.file.Files.writeString(file,"{}");
        assertThrows(com.recsys.common.error.PublicErrorException.class,()->FeatureParityJob.verify(dir,v2));
    }
}
