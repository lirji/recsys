package com.recsys.offline;

import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetCfParts.Score;
import com.recsys.offline.persistence.mapper.dataset.DatasetMapper.Rating;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DatasetIndexBuildTest {
    @TempDir Path directory;

    /** 跨片同分取小编号，截点后的行为和低星行为不能进榜。 */
    @Test void hotRanksAfterMergingAllContributions() {
        var ratings = new ArrayList<Rating>();
        for (int i = 130; i > 0; i--) ratings.add(new Rating(131 - i, 1, i, 8, 100));
        ratings.add(new Rating(131, 2, 130, 8, 100));
        ratings.add(new Rating(132, 2, 129, 10, 101));
        ratings.add(new Rating(133, 2, 131, 7, 100));
        var hot = new DatasetHotParts(new DatasetPreflightJob.Snapshot(null, List.of(), ratings), 100);
        assertEquals(130, hot.rows());
        assertEquals(2, hot.count());
        assertEquals(130, hot.page(0).getFirst().id());
        assertEquals(2 * hot.page(0).get(1).score(), hot.page(0).getFirst().score());
        assertEquals(List.of(128L, 129L), hot.page(1).stream().map(Score::id).toList());
        assertThrows(PublicErrorException.class, () -> hot.page(2));
    }

    /** 即使摘要匹配，交换片号或计划也不能复用文件。 */
    @Test void indexEnvelopeBindsPartitionAndPlan() throws Exception {
        var root = directory.toRealPath();
        String plan = "a".repeat(64);
        var store = new IndexPartStore(root, plan);
        var scores = List.of(new Score(10, 1.5));
        String sha = store.writeHot(0, scores);
        assertEquals(scores, store.hot(0, sha));
        var files = new BuildPartFiles(root, plan, BuildPartFiles.Kind.INDEX);
        byte[] content = files.read("HOT", 0, sha, 4096);
        files.write("HOT", 1, content);
        assertThrows(PublicErrorException.class, () -> store.hot(1, sha));
        var other = "b".repeat(64);
        new BuildPartFiles(root, other, BuildPartFiles.Kind.INDEX).write("HOT", 0, content);
        assertThrows(PublicErrorException.class, () -> new IndexPartStore(root, other).hot(0, sha));
        var snapshot = new IdfJob.IdfSnapshot(1, Map.of("词", "1.000000"), Map.of("词", "1.000000"));
        assertEquals(snapshot, store.idf(store.writeIdf(snapshot)));
    }

    @Test void indexIdentityRequiresTheExactDictionary() {
        var plan = new DatasetBuildPlan(4, "INDEX_BUILD", "scope", 100, 100, "a".repeat(64), 1, "none", 0, "none", "none", "none", 0, 0);
        String id = "b".repeat(64);
        assertThrows(PublicErrorException.class, () -> plan.key(id));
        assertNotEquals(plan.key(id, "c".repeat(64)), plan.key(id, "d".repeat(64)));
    }
}
