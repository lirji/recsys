package com.recsys.offline;

import com.recsys.common.constant.ActionType;
import com.recsys.common.constant.FeedbackPolicy;
import com.recsys.offline.persistence.mapper.primary.TrainingSampleMapper;
import com.recsys.offline.persistence.mapper.primary.TrainingSampleMapper.FeedbackEvent;
import com.recsys.rank.FeatureAssembler;
import org.springframework.boot.ApplicationArguments;

import java.io.IOException;
import java.util.*;

import static com.recsys.offline.FeedbackSampleManifest.require;

/** 评分事件不含可见归因，只允许导出代理目标。 */
final class RatingSampleExport {
    private static final Set<String> ACTIONS = Set.of("CLICK", "LIKE", "PLAY", "IMPRESSION", "RATING");
    private final FeedbackSampleManifest manifest;
    private final boolean multi;
    private final int negatives, length;
    private final Random random;
    private final Map<Long,String> categories;
    private final List<Long> items;
    private final Map<Long,Set<Long>> seen = new HashMap<>();
    private final Map<Long,Deque<Long>> history = new HashMap<>();
    // 固定归一化上界，避免从验证集获取最大计数。
    private final AsOfFeatureBuilder features = new AsOfFeatureBuilder(Math.log1p(Integer.MAX_VALUE),
            Math.log1p(Integer.MAX_VALUE));

    private RatingSampleExport(ApplicationArguments args, boolean multi, Map<Long,String> categories) {
        this.multi = multi;
        this.categories = categories;
        items = List.copyOf(categories.keySet());
        manifest = new FeedbackSampleManifest(args);
        negatives = JobArguments.integer(args, "neg-ratio", 2);
        length = JobArguments.integer(args, "seq-len", 20);
        require(negatives >= 0 && negatives <= 1000 && length >= 0 && length <= 1000);
        random = new Random(manifest.seed);
    }

    /** 目录必须由调用方固定为截点前快照。按物品号排序消除数据库返回顺序影响。 */
    static void write(ApplicationArguments args, TrainingSampleMapper inputs, boolean multi) throws IOException {
        var table = ItemQuery.source(args);
        var source = BehaviorQuery.source(args);
        var categories = new TreeMap<Long,String>();
        inputs.scanCategories(table, context -> {
            var c = context.getResultObject();
            String category = c.category();
            require(c.itemId() > 0 && category != null && !category.isBlank()
                    && category.chars().noneMatch(v -> ",|\r\n\"".indexOf(v) >= 0)
                    && categories.putIfAbsent(c.itemId(), category) == null);
        });
        var export = new RatingSampleExport(args, multi, categories);
        export.generate(source.code(), inputs.feedback(source, export.manifest.cutoff));
    }

    private void generate(String source, List<FeedbackEvent> events) throws IOException {
        var unique = new HashMap<Long,FeedbackEvent>();
        for (var event : events) {
            require(event.eventId() > 0 && event.userId() > 0 && event.ms() > 0 && event.ms() < manifest.cutoff
                    && categories.containsKey(event.itemId()) && event.action() != null
                    && ACTIONS.contains(event.action())
                    && (event.value() == null || Double.isFinite(event.value())));
            var prior = unique.putIfAbsent(event.eventId(), event);
            if (prior != null) {
                require(prior.equals(event));
                manifest.counts(event.ms()).duplicates++;
            }
        }
        var ordered = new ArrayList<>(unique.values());
        ordered.sort(Comparator.comparingLong(FeedbackEvent::ms).thenComparingLong(FeedbackEvent::eventId));
        var columns = new ArrayList<>(multi ? List.of("label_click", "label_like") : List.of("label"));
        columns.addAll(List.of("user_id", "item_id", "category"));
        columns.addAll(manifest.dense);
        if (multi) columns.addAll(List.of("seq_items", "seq_cats", "seq_len", "position"));
        columns.add("split");
        manifest.publish(source, multi ? "INTERACTION_PROXY" : "RATING_PROXY", columns, null, () -> {
            for (int i = 0; i < ordered.size();) {
                long ms = ordered.get(i).ms();
                int end = i;
                while (end < ordered.size() && ordered.get(end).ms() == ms) {
                    var e = ordered.get(end++);
                    if (!"RATING".equals(e.action())) continue;
                    require(e.value() != null && e.value() >= 0.5 && e.value() <= 5);
                    if (multi || liked(e)) sample(e, ms);
                    else manifest.counts(ms).excluded++;
                }
                // 同时刻的全部样本都使用该时刻之前的状态。
                while (i < end) apply(ordered.get(i++));
            }
        });
    }

    private static boolean liked(FeedbackEvent e) {
        return FeedbackPolicy.interestWeight(ActionType.valueOf(e.action()), e.value()) > 0;
    }

    private void apply(FeedbackEvent e) {
        var action = ActionType.valueOf(e.action());
        if (!FeedbackPolicy.interacted(action)) return;
        if (action == ActionType.RATING)
            features.apply(e.userId(), e.itemId(), e.value(), categories.get(e.itemId()));
        seen.computeIfAbsent(e.userId(), ignored -> new HashSet<>()).add(e.itemId());
        if (multi && liked(e) && length > 0) {
            var queue = history.computeIfAbsent(e.userId(), ignored -> new ArrayDeque<>());
            queue.addLast(e.itemId());
            if (queue.size() > length) queue.removeFirst();
        }
    }

    private void sample(FeedbackEvent e, long ms) throws IOException {
        emit(e, ms, e.itemId(), true);
        if (negatives == 0) return;
        var prior = seen.getOrDefault(e.userId(), Set.of());
        int selected = 0;
        // 随机起点后有限扫描，候选耗尽时记录实际缺额。
        int index = random.nextInt(items.size());
        for (int i = 0; i < items.size() && selected < negatives; i++) {
            long candidate = items.get(index);
            index = (index + 1) % items.size();
            if (candidate == e.itemId() || prior.contains(candidate)) continue;
            emit(e, ms, candidate, false);
            selected++;
        }
        manifest.counts(ms).shortfall += negatives - selected;
    }

    private void emit(FeedbackEvent e, long ms, long item, boolean positive) throws IOException {
        var fields = new StringJoiner(",").add(positive ? "1" : "0");
        if (multi) fields.add(positive && liked(e) ? "1" : "0");
        fields.add(Long.toString(e.userId())).add(Long.toString(item)).add(categories.get(item));
        for (double value : FeatureAssembler.assemble(features.snapshotUser(e.userId()),
                features.snapshotItem(item), categories.get(item), manifest.dense)) {
            require(Double.isFinite(value));
            fields.add(Double.toString(value));
        }
        if (multi) {
            var ids = new StringJoiner("|");
            var cats = new StringJoiner("|");
            var queue = history.get(e.userId());
            if (queue != null) for (long id : queue) {
                ids.add(Long.toString(id));
                cats.add(categories.get(id));
            }
            fields.add(ids.toString()).add(cats.toString()).add(Integer.toString(queue == null ? 0 : queue.size())).add("0");
        }
        manifest.row(ms, positive, fields);
    }
}
