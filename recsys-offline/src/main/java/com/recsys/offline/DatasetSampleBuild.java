package com.recsys.offline;

import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.DatasetTimeline.Event;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Part;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Step;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** 同一次领取内两路样本只消费已提交的同版特征片，运行账不含用户、序列或特征值。 */
final class DatasetSampleBuild implements DatasetArtifact {
    static final String FEATURES = "FEATURES", SINGLE = "SAMPLES", MULTI = "SAMPLES_MT";
    static final int MAX_BYTES = 16 * 1024 * 1024;
    record Evidence(int schema, int dimensions, long split, String partSha, int rows,
                    int train, int positive, int excluded, int shortfall) {}
    record Frame(String plan, int part, int dimensions, long split, List<Event> events) {}

    private final String plan;
    private final int dimensions;
    private final DatasetTimeline timeline;
    private final BuildPartFiles features, samples;
    private final String[] hashes;
    private long expected;
    private long positives;

    DatasetSampleBuild(Path root, String plan, DatasetTimeline timeline, int dimensions) throws IOException {
        this.plan = plan;
        this.timeline = timeline;
        this.dimensions = dimensions;
        features = new BuildPartFiles(root, plan, BuildPartFiles.Kind.FEATURES);
        samples = new BuildPartFiles(root, plan, BuildPartFiles.Kind.SAMPLES);
        hashes = new String[timeline.count()];
    }

    @Override public List<Step> steps() {
        return List.of(new Step(FEATURES, hashes.length), new Step(SINGLE, hashes.length), new Step(MULTI, hashes.length));
    }

    /** 按特征片的实际负例数独立核对样本总量。单目标无正例时禁止生成训练清单。 */
    @Override public long rows() {
        check(positives > 0);
        return timeline.rows() + expected;
    }

    @Override public String compute(String step, int part) throws Exception {
        Evidence evidence;
        if (FEATURES.equals(step)) {
            var events = timeline.next(part);
            byte[] bytes = ReleaseAuditPlan.JSON.writeValueAsBytes(new Frame(plan, part, dimensions, timeline.split(), events));
            check(bytes.length <= MAX_BYTES);
            var sha = features.write(step, part, bytes);
            evidence = new Evidence(5, dimensions, timeline.split(), sha, events.size(), 0, 0, 0, 0);
            remember(part, sha, events);
        } else {
            check(SINGLE.equals(step) || MULTI.equals(step));
            var events = frame(features, plan, part, hashes[part], dimensions, timeline.split());
            var page = DatasetSampleCsv.render(events, MULTI.equals(step), dimensions, timeline.split());
            check(page.bytes().length <= MAX_BYTES);
            var sha = samples.write(step, part, page.bytes());
            evidence = new Evidence(5, dimensions, timeline.split(), sha, page.rows(), page.train(),
                    page.positive(), page.excluded(), page.shortfall());
        }
        return ReleaseAuditPlan.JSON.writeValueAsString(evidence);
    }

    /** 接管时以原始评分重放历史和随机流，仅从已签名文件恢复下游引用。 */
    @Override public void restore(Part part) throws Exception {
        if (!FEATURES.equals(part.step())) {
            verify(part);
            return;
        }
        var evidence = evidence(part);
        var events = frame(features, plan, part.part(), evidence.partSha(), dimensions, timeline.split());
        remember(part.part(), evidence.partSha(), events);
        timeline.skip(part.part());
    }

    @Override public void verify(Part part) throws Exception {
        var evidence = evidence(part);
        var files = FEATURES.equals(part.step()) ? features : samples;
        files.read(part.step(), part.part(), evidence.partSha(), MAX_BYTES);
    }

    private Evidence evidence(Part part) throws IOException {
        var result = ReleaseAuditPlan.JSON.readValue(part.payload(), Evidence.class);
        check(result.schema() == 5 && result.dimensions() == dimensions && result.split() == timeline.split());
        if (FEATURES.equals(part.step())) check(result.rows() == timeline.size(part.part()));
        return result;
    }

    static List<Event> frame(BuildPartFiles files, String plan, int part, String sha, int dimensions, long split)
            throws IOException {
        var frame = ReleaseAuditPlan.JSON.readValue(files.read(FEATURES, part, sha, MAX_BYTES), Frame.class);
        check(frame.plan().equals(plan) && frame.part() == part && frame.dimensions() == dimensions
                && frame.split() == split && !frame.events().isEmpty() && frame.events().size() <= DatasetTimeline.SIZE);
        return frame.events();
    }

    private void remember(int part, String sha, List<Event> events) {
        check(events.size() == timeline.size(part) && hashes[part] == null);
        hashes[part] = sha;
        for (var event : events) {
            expected += 1 + event.multiNegatives().size();
            if (event.liked()) {
                positives++;
                expected += 1 + event.singleNegatives().size();
            }
        }
    }

    static void check(boolean ok) {
        if (!ok) throw new PublicErrorException(ErrorCode.JOB_INPUT_INVALID);
    }
}
