package com.recsys.recengine;

import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.security.ResourceAccess;
import com.recsys.platform.web.PublicHttpException;

import java.util.*;

/** 调用者只能选择当前主体获准的完整组合，不能自行拼装场景或资源名。 */
final class DiagnosticAccess {
    record Option(String mode, String scene, String fixtureRef, List<String> ranks, List<String> reranks,
                  List<String> channels, List<String> scenarioRefs) {}
    record Capabilities(String revision, List<Option> options) {}
    record Grant(String owner, Capabilities capabilities, com.recsys.rank.OnnxRankService.Identity model) {
        Option select(String mode, String scene, String fixture) {
            return capabilities.options.stream().filter(o -> o.mode.equals(mode) && o.scene.equals(scene)
                    && o.fixtureRef.equals(fixture)).findFirst().orElseThrow(() -> new PublicHttpException(ErrorCode.FORBIDDEN));
        }
    }

    private final ResourceAccess access;
    private final FeatureRelease release;
    private final long subject;
    private final DiagnosticModel model;
    private static final List<String> NONE = List.of();

    DiagnosticAccess(ResourceAccess access, long subject, String version, DiagnosticModel model) {
        this.model = model;
        this.access = access;
        this.release = FeatureRelease.parse(version);
        if (subject <= 0) throw new IllegalArgumentException("隔离诊断主体无效");
        this.subject = subject;
    }

    /** 每次重新查询强一致资源权限。只使用授权后的主体摘要划分内存历史。 */
    Grant current() {
        String actor = access.actor();
        if (!release.scope().equals(access.scope())) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        boolean rank = allows("rank"), recall = allows("recall"), ad = allows("ad");
        var options = new ArrayList<Option>();
        var identity = rank ? model.eligible(release) : null;
        if (rank) options.add(new Option("RANK","feed","catalog-a",
                identity == null ? List.of("v1") : List.of("v1","onnx"),List.of("none","diversity","mmr","dpp"),NONE,NONE));
        if (recall) options.add(new Option("RECALL","feed","catalog-a", NONE,NONE,List.of("I2I","SWING"),NONE));
        if (rank && recall) {
            options.add(natural("NATURAL","feed"));
            options.add(natural("NATURAL","search"));
        }
        if (ad) options.add(new Option("ADS","search","auction-a",NONE,NONE,NONE,List.of("single-cpc")));
        if (rank && recall && ad)
            options.add(new Option("FEED","feed","catalog-a",NONE,NONE,NONE,List.of("positions-only")));
        if (options.isEmpty()) throw new PublicHttpException(ErrorCode.FORBIDDEN);
        String owner = DiagnosticSnapshotReader.digest(List.of(release.id(), Long.toString(subject), actor));
        String revision = DiagnosticSnapshotReader.digest(List.of(owner, DiagnosticSnapshotReader.VERSION, options,
                identity == null ? "none" : identity));
        return new Grant(owner, new Capabilities(revision, List.copyOf(options)),identity);
    }

    private boolean allows(String resource) {
        return access.allows("observation",resource + "-decision/" + subject,"view");
    }

    private static Option natural(String mode, String scene) {
        return new Option(mode,scene,"catalog-a",List.of("v1"),List.of("none","diversity"),NONE,NONE);
    }

    /** 权限减少时拒绝响应，其余修订变化要求重新选取。 */
    void recheck(Grant previous) {
        Grant next = current();
        if (!next.owner.equals(previous.owner) || previous.capabilities.options.stream().anyMatch(old ->
                next.capabilities.options.stream().noneMatch(o -> o.mode.equals(old.mode) && o.scene.equals(old.scene))))
            throw new PublicHttpException(ErrorCode.FORBIDDEN);
        if (!next.equals(previous)) throw new PublicHttpException(ErrorCode.CONFLICT);
    }
}
