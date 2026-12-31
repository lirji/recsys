package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetTimeline.Candidate;
import com.recsys.offline.DatasetTimeline.Event;
import com.recsys.rank.FeatureAssembler;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.StringJoiner;

import static com.recsys.offline.DatasetTimeline.MAX_HISTORY;
import static com.recsys.offline.DatasetTimeline.NEGATIVES;

/** 从冻结的事件特征还原评分代理样本，保持两种 v2 表头、标签与全局时间切分。 */
final class DatasetSampleCsv {
    private DatasetSampleCsv() {}

    /** 行数不含表头，主目标正例按交互或高分分别计数。 */
    record Page(byte[] bytes, int rows, int train, int positive, int excluded, int shortfall) {}

    /** 每片独立带表头。低星事件所在的片可能没有单目标样本，仍保留排除计数。 */
    static Page render(List<Event> events, boolean multi, int dimensions, long split) {
        check(events != null && split > 0);
        var dense = dimensions == FeatureAssembler.FEATURE_ORDER.size()
                ? FeatureAssembler.FEATURE_ORDER : FeatureAssembler.EXTENDED_ORDER;
        check(dimensions == dense.size());
        var csv = new StringBuilder(multi ? "label_click,label_like" : "label");
        csv.append(",user_id,item_id,category,").append(String.join(",", dense));
        if (multi) csv.append(",seq_items,seq_cats,seq_len,position");
        csv.append(",split\n");

        int rows = 0, train = 0, positive = 0, excluded = 0, shortfall = 0;
        Event previous = null;
        var rowNumbers = new HashSet<Integer>();
        for (var event : events) {
            if (Thread.currentThread().isInterrupted()) throw new PublicErrorException(ErrorCode.JOB_INTERRUPTED);
            validate(event, dimensions);
            check(rowNumbers.add(event.row()) && (previous == null || previous.seconds() < event.seconds()
                    || previous.seconds() == event.seconds() && previous.row() < event.row()));
            previous = event;
            if (!multi && !event.liked()) {
                excluded++;
                continue;
            }
            // 同一事件的正负样本共享历史与分区。保留最近项在末尾，填充交给训练端。
            String suffix = event.seconds() < split ? ",train\n" : ",valid\n";
            if (multi) {
                var items = new StringJoiner("|");
                for (long id : event.history()) items.add(Long.toString(id));
                suffix = "," + items + "," + String.join("|", event.categories()) + ","
                        + event.history().size() + ",0" + suffix;
            }
            var negatives = multi ? event.multiNegatives() : event.singleNegatives();
            emit(csv, event, event.target(), true, multi, suffix);
            for (var candidate : negatives) emit(csv, event, candidate, false, multi, suffix);
            positive++;
            shortfall += NEGATIVES - negatives.size();
            rows += negatives.size() + 1;
            if (event.seconds() < split) train += negatives.size() + 1;
        }
        return new Page(csv.toString().getBytes(StandardCharsets.UTF_8), rows, train, positive, excluded, shortfall);
    }

    private static void emit(StringBuilder csv, Event event, Candidate candidate, boolean positive,
                             boolean multi, String suffix) {
        csv.append(positive ? '1' : '0');
        if (multi) csv.append(',').append(positive && event.liked() ? '1' : '0');
        csv.append(',').append(event.user()).append(',').append(candidate.item()).append(',').append(candidate.category());
        for (double value : candidate.dense()) csv.append(',').append(value);
        csv.append(suffix);
    }

    /** 两路都消费同一份事件。任一路损坏时均拒绝使用该片。 */
    private static void validate(Event event, int dimensions) {
        check(event != null && event.row() > 0 && event.seconds() > 0 && event.user() > 0);
        candidate(event.target(), dimensions);
        check(event.history() != null && event.categories() != null && event.history().size() <= MAX_HISTORY
                && event.history().size() == event.categories().size());
        var history = new HashSet<Long>();
        for (Long id : event.history()) check(id != null && id > 0 && id != event.target().item() && history.add(id));
        for (var category : event.categories()) category(category);
        negatives(event, event.singleNegatives(), dimensions);
        negatives(event, event.multiNegatives(), dimensions);
        check(event.liked() || event.singleNegatives().isEmpty());
    }

    private static void negatives(Event event, List<Candidate> values, int dimensions) {
        check(values != null && values.size() <= NEGATIVES);
        var unique = new HashSet<Long>();
        for (var value : values) {
            candidate(value, dimensions);
            check(value.item() != event.target().item() && !event.history().contains(value.item()) && unique.add(value.item()));
        }
    }

    private static void candidate(Candidate value, int dimensions) {
        check(value != null && value.item() > 0 && value.dense() != null && value.dense().size() == dimensions);
        category(value.category());
        for (var v : value.dense()) check(v != null && Double.isFinite(v));
    }

    private static void category(String value) {
        check(value != null && !value.isBlank() && value.chars().noneMatch(c -> ",|\r\n\"".indexOf(c) >= 0));
    }

    private static void check(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
