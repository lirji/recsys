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
}
