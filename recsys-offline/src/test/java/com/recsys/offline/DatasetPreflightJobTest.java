package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 合成输入只读预检，独立于旧导入作业的删除与批次提交。 */
class DatasetPreflightJobTest {
    @TempDir Path dir;
    private static final String HEADER = "userId,movieId,rating,timestamp\n";

    private DatasetPreflightJob prepare(String rows) throws Exception {
        Files.writeString(dir.resolve("movies.csv"), "movieId,title,genres\n10,\"A, B\",Drama\n11,C,Comedy\n");
        Files.writeString(dir.resolve("ratings.csv"), HEADER + rows);
        return new DatasetPreflightJob(dir.toString());
    }

    @Test void deterministicCutoffAndUnorderedRows() throws Exception {
        String rows = "1,10,4.5,200\n2,11,1,100\n";
        var job = prepare(rows);
        new JobRunner(List.of(job)).run(new DefaultApplicationArguments("--job=dataset-preflight", "--cutoff-seconds=200"));
        var result = job.inspect(200);
        assertEquals(2, result.movies());
        assertEquals(2, result.ratings());
        assertEquals(100, result.start());
        assertEquals(200, result.end());
        assertEquals(result, job.inspect(200));
        assertNotEquals(result.digest(), job.inspect(201).digest());
        assertEquals(HEADER + rows, Files.readString(dir.resolve("ratings.csv")));
        assertNotEquals(result.digest(), prepare(rows.replace("4.5", "3.5")).inspect(200).digest());
    }

    @Test void rejectsBadRatingsBeforeAnyImport() throws Exception {
        for (String rows : List.of("", "1,12,4,100", "1,10,4,100\n1,10,3,101", "0,10,4,100",
                "1,10,NaN,100", "1,10,4.1,100", "1,10,4,201", "1,10,4,1700000000000", "malformed")) {
            var job = prepare(rows);
            assertEquals(ErrorCode.JOB_INPUT_INVALID,
                    assertThrows(PublicErrorException.class, () -> job.inspect(200)).errorCode());
            assertEquals(HEADER + rows, Files.readString(dir.resolve("ratings.csv")));
        }
    }

    @Test void refusesMixedJobsBeforeStartingSpring() {
        assertEquals(ErrorCode.JOB_INVALID_ARGUMENT, assertThrows(PublicErrorException.class,
                () -> OfflineApplication.main(new String[]{"--job=import-behavior", "--job=dataset-preflight"})).errorCode());
    }

    @Test void missingInputsNeverDownloadOrClear() throws Exception {
        var job = new DatasetPreflightJob(dir.toString());
        assertEquals(ErrorCode.JOB_INVALID_ARGUMENT, assertThrows(PublicErrorException.class,
                () -> job.run(new DefaultApplicationArguments())).errorCode());
        assertEquals(ErrorCode.JOB_INPUT_UNAVAILABLE, assertThrows(PublicErrorException.class,
                () -> job.inspect(200)).errorCode());
        assertFalse(Files.exists(dir.resolve("movies.csv")));
    }
}
