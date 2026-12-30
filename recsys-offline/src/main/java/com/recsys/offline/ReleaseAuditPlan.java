package com.recsys.offline;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.recsys.common.constant.FeatureRelease;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;
import com.recsys.offline.persistence.mapper.jobs.JobRunMapper.Plan;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** 执行器只从受控目录加载按文件摘要命名的白名单计划，外部不能指定路径或阈值。 */
record ReleaseAuditPlan(int schemaVersion, String pipeline, String scope, String target, long businessWindow,
                        int revision, String policy, String datasetId, long cutoff, String featureRelease,
                        String featureSha, String observationsSha, String vectorVersion, String recallVersion,
                        String rankSha, String runtimeSha, String paritySha) {
    /** 原版调用方没有黄金样本引用，保持原有运行键。 */
    ReleaseAuditPlan(int schemaVersion,String pipeline,String scope,String target,long businessWindow,
                     int revision,String policy,String datasetId,long cutoff,String featureRelease,
                     String featureSha,String observationsSha,String vectorVersion,String recallVersion,
                     String rankSha,String runtimeSha) {
        this(schemaVersion,pipeline,scope,target,businessWindow,revision,policy,datasetId,cutoff,featureRelease,
                featureSha,observationsSha,vectorVersion,recallVersion,rankSha,runtimeSha,"none");
    }

    static final JsonMapper JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    static final String POLICY = "release-v1";

    static ReleaseAuditPlan read(Path directory, String id) {
        try {
            var raw = JSON.readValue(bytes(directory, id), com.fasterxml.jackson.databind.node.ObjectNode.class);
            if (raw.path("schemaVersion").asInt()==1 && !raw.has("paritySha")) raw.put("paritySha","none");
            var p = JSON.treeToValue(raw,ReleaseAuditPlan.class);
            require(((p.schemaVersion==1 && "none".equals(p.paritySha)) || (p.schemaVersion==2 && sha(p.paritySha)))
                    && p.pipeline.equals("RELEASE_AUDIT") && p.policy.equals(POLICY)
                    && p.target.matches("[a-zA-Z0-9_-]{1,48}") && p.businessWindow >= p.cutoff
                    && p.cutoff > 0 && p.revision > 0 && sha(p.datasetId) && sha(p.featureSha)
                    && FeatureRelease.parse(p.featureRelease).scope().equals(p.scope)
                    && optional(p.observationsSha) && optional(p.vectorVersion) && optional(p.recallVersion)
                    && optional(p.rankSha) && optional(p.runtimeSha)
                    && (sha(p.rankSha) || p.runtimeSha.equals("none")));
            return p;
        } catch (Exception failure) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT, failure);
        }
    }

    /** 同一内容不同排版不能产生重复运行，重算需要受控目录签入更高的修订号。 */
    Plan key(String id) {
        String identity = String.join("|", pipeline, scope, target, policy, datasetId, Long.toString(cutoff), featureRelease,
                featureSha, observationsSha, vectorVersion, recallVersion, rankSha, runtimeSha);
        if (schemaVersion==2) identity+="|parity|"+paritySha;
        return new Plan(id, scope, pipeline, businessWindow, datasetId,
                JobRunService.hash(identity.getBytes(StandardCharsets.UTF_8)), revision);
    }

    static byte[] bytes(Path directory, String pin) throws Exception {
        require(sha(pin) && directory.isAbsolute() && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS));
        Path file = directory.resolve(pin + ".json");
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(65537);
            require(bytes.length <= 65536 && JobRunService.hash(bytes).equals(pin));
            return bytes;
        }
    }

    private static boolean sha(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    private static boolean optional(String value) { return sha(value) || "none".equals(value); }
    static void require(boolean valid) {
        if (!valid) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
    }
}
