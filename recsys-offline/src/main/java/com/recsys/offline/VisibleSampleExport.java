package com.recsys.offline;

import java.io.IOException;
import java.util.*;

/** 只使用冻结归因的五维上下文，禁止从旧交互反推点击。 */
final class VisibleSampleExport {
    static void write(FeedbackSampleManifest m, FrozenFeedback frozen) throws IOException {
        FeedbackSampleManifest.require(m.dense.size() == 5 && frozen.plan().watermark() <= m.cutoff);
        frozen.countSampleReplays(m);
        var rows = new ArrayList<>(frozen.trainingRowsMs(m.scope, m.dataset, m.cutoff));
        rows.sort(Comparator.comparingLong((FrozenFeedback.TrainingRow r) -> r.fact().at())
                .thenComparing(r -> r.fact().id()));
        var columns = new ArrayList<>(List.of("label_click"));
        columns.addAll(m.dense);
        columns.add("split");
        m.publish(frozen.plan().source(), "VISIBLE_CLICK", columns, frozen.hash(), () -> {
            for (var row : rows) {
                long at = row.fact().at();
                if (at < m.split && Math.addExact(at, frozen.plan().horizon()) > m.split) {
                    m.counts(at).excluded++;
                    continue;
                }
                boolean clicked = row.firstClick() != null;
                var fields = new StringJoiner(",").add(clicked ? "1" : "0");
                row.dense().forEach(v -> fields.add(v.toString()));
                m.row(at, clicked, fields);
            }
        });
    }
}
