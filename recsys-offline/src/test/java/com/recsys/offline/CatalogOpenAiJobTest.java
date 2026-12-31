package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.embedding.OpenAiCatalogClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CatalogOpenAiJobTest {
    @Test void refusesUnpinnedCatalogBeforeCallingEitherModel() {
        var model = mock(OpenAiCatalogClient.class);
        var other = new DatasetPreflightJob.Summary(1, 1, 1, 1, "e".repeat(64));
        var snapshot = new DatasetPreflightJob.Snapshot(other, List.of(), List.of());
        assertThrows(PublicErrorException.class, () -> CatalogOpenAiJob.rank(snapshot, 1, model));
        verifyNoInteractions(model);
    }

    @Test void rejectsArbitraryTextAndAmbiguousJobsBeforeReadingCredentials() {
        var job = new CatalogOpenAiJob(new MockEnvironment());
        for (var args : List.of("--query=private", "--item-id=2", "--job=hot", "--api-key=ignored")) {
            var cli = new DefaultApplicationArguments("--job=catalog-openai", "--item-id=1", args);
            assertThrows(PublicErrorException.class, () -> job.run(cli));
        }
    }
}
