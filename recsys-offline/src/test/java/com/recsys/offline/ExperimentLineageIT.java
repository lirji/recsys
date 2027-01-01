package com.recsys.offline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** 12 在完全隔离的合成试验目录调用实际作业。非法输入不允许落报告，重开时核对逐字节一致。 */
class ExperimentLineageIT {
    @Test void sealedTrials() throws Exception {
        var root=Path.of(System.getenv("BATCH2_TRIALS"));
        var mapper=new ObjectMapper();
        var outputs=new TreeMap<String,Object>();
        var job=new VerifiedExperimentJob();
        try(var directories=Files.list(root)) {
            // 先逐个故障，再重新读取未破坏的同一批，恢复观察必须位于最后。
            var order=Comparator.comparing((Path dir)->dir.getFileName().toString().equals("healthy"))
                    .thenComparing(Path::toString);
            for(var dir:directories.sorted(order).toList()) {
                String key=dir.getFileName().toString();
                assertTrue(Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS));
                var pin=ExperimentReportBinding.digest(Files.readAllBytes(dir.resolve("trial.json")));
                var args=new DefaultApplicationArguments("--trial-dir="+dir,"--trial-sha256="+pin);
                var report=dir.resolve("report.json");
                assertFalse(Files.exists(report));
                if(Set.of("source","duplicate").contains(key)) {
                    assertThrows(PublicErrorException.class,()->job.run(args));
                    assertFalse(Files.exists(report));
                    outputs.put(key,Map.of("trial",pin,"rejected",true));
                } else {
                    job.run(args);
                    var result=Files.readAllBytes(report);
                    job.run(args);
                    assertArrayEquals(result,Files.readAllBytes(report));
                    outputs.put(key,mapper.readTree(result));
                }
            }
        }
        assertTrue(outputs.containsKey("healthy"));
        Files.write(root.resolveSibling("readouts.json"),mapper.writeValueAsBytes(outputs),StandardOpenOption.CREATE_NEW);
    }
}
