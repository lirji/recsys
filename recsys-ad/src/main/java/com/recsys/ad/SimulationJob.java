package com.recsys.ad;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.recsys.common.error.ErrorCode;
import com.recsys.common.error.PublicErrorException;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/** 隔离 CPC 单广告位回放。只读冻结输入，使用局部模拟预算和频控，不创建任何在线组件。 */
public final class SimulationJob {
    private SimulationJob() {}

    public record Opportunity(long time, long anonymousUnit, boolean eligible, double clickProbability,
                              double conversionGivenClick, long rivalBidMicros, double rivalClickProbability) {}
    public record Scenario(String planVersion, String audienceVersion, String modelVersion,
                           long from, long until, long budgetMicros, long bidMicros, int frequencyCap,
                           long seed, List<Opportunity> rows) {}
    public record Report(String mode, String planVersion, String audienceVersion, String modelVersion,
                         long seed, int opportunities, int eligible, int wins, int reach, int capped,
                         int budgetLimited, int clicks, int conversions, long simulatedSpendMicros,
                         long remainingMicros, double expectedClicks, double expectedConversions) {}

    /** 以事件秒和输入顺序确定顺序，固定每条样本消耗的随机数，方便不同预算情景配对。 */
    public static Report replay(Scenario s) {
        require(s != null && version(s.planVersion) && version(s.audienceVersion) && version(s.modelVersion)
                && s.from >= 0 && s.until > s.from && s.budgetMicros >= 0 && s.bidMicros > 0
                && s.bidMicros <= 1_000_000_000_000L && s.frequencyCap > 0 && s.rows != null
                && !s.rows.isEmpty() && s.rows.size() <= 100_000);
        long before = s.from;
        long remaining = s.budgetMicros;
        var counts = new HashMap<Long, Integer>();
        var random = new SplittableRandom(s.seed);
        int eligible = 0, wins = 0, capped = 0, limited = 0, clicks = 0, conversions = 0;
        double expectedClicks = 0, expectedConversions = 0;
        for (var row : s.rows) {
            require(row != null && row.time >= before && row.time < s.until && row.anonymousUnit > 0
                    && probability(row.clickProbability) && probability(row.conversionGivenClick)
                    && row.rivalBidMicros >= 0 && row.rivalBidMicros <= 1_000_000_000_000L
                    && probability(row.rivalClickProbability));
            before = row.time;
            double click = random.nextDouble(), conversion = random.nextDouble();
            if (!row.eligible || row.clickProbability == 0) continue;
            eligible++;
            if (counts.getOrDefault(row.anonymousUnit, 0) >= s.frequencyCap) {
                capped++;
                continue;
            }
            // 仅有最高竞争分，能重放一个广告位。平分保守保留原竞争者。
            if (s.bidMicros * row.clickProbability <= row.rivalBidMicros * row.rivalClickProbability) continue;
            double[] bids = {s.bidMicros, row.rivalBidMicros};
            var result = AuctionGame.run(AuctionGame.Mechanism.GSP, bids,
                    new double[]{row.clickProbability, row.rivalClickProbability}, bids, new double[]{1}, 0, 1);
            long price = Math.min(s.bidMicros, (long) Math.ceil(result.perClickPrice()[0]));
            require(result.slot()[0] == 1 && price > 0);
            if (price > remaining) {
                limited++;
                continue;
            }
            wins++;
            counts.merge(row.anonymousUnit, 1, Integer::sum);
            expectedClicks += row.clickProbability;
            expectedConversions += row.clickProbability * row.conversionGivenClick;
            if (click < row.clickProbability) {
                remaining -= price;
                clicks++;
                if (conversion < row.conversionGivenClick) conversions++;
            }
        }
        return new Report("RESTRICTED_SINGLE_SLOT_CPC", s.planVersion, s.audienceVersion, s.modelVersion, s.seed,
                s.rows.size(), eligible, wins, counts.size(), capped, limited, clicks, conversions,
                s.budgetMicros - remaining, remaining, expectedClicks, expectedConversions);
    }

    private static boolean version(String value) {
        return value != null && value.matches("[a-zA-Z0-9._-]{1,64}");
    }

    private static boolean probability(double value) { return value >= 0 && value <= 1; }

    private static void require(boolean ok) {
        if (!ok) throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
    }

    /** 命令行输入仅允许常规 JSON 文件和独立核对的 SHA256。输出只有汇总。 */
    public static void main(String[] args) throws Exception {
        require(args.length == 2);
        Path source = Path.of(args[0]);
        require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS));
        byte[] bytes;
        try (var stream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            bytes = stream.readNBytes(32 * 1024 * 1024 + 1);
        }
        require(bytes.length <= 32 * 1024 * 1024
                && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(args[1]));
        var json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        Scenario input;
        try {
            input = json.readValue(bytes, Scenario.class);
        } catch (java.io.IOException invalid) {
            throw new PublicErrorException(ErrorCode.JOB_INVALID_ARGUMENT);
        }
        System.out.println(json.writeValueAsString(Map.of("inputSha256", args[1], "result", replay(input))));
    }
}
