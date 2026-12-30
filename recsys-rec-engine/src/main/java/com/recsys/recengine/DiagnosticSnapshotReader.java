package com.recsys.recengine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.recsys.content.Item;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import java.security.MessageDigest;
import java.util.*;

/** 仅登记进程内不可变的合成倒排和特征。没有数据源、写入客户端或线上回退。 */
final class DiagnosticSnapshotReader {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    record Candidate(long id, String category, double popularity, double i2i, double swing) {}
    static final List<Candidate> CATALOG = List.of(
            new Candidate(7,"A",0.98,0.9,0.8), new Candidate(9,"A",0.86,0.8,0.9),
            new Candidate(3,"B",0.72,0.7,0), new Candidate(4,"C",0.62,0,0.7),
            new Candidate(8,"B",0.56,0.5,0.4), new Candidate(6,"C",0.45,0.3,0.2));
    static final List<Long> IDS = CATALOG.stream().map(Candidate::id).toList();
    static final Map<String,Double> PROFILE = Map.of("user_act_norm",0.5,"user_avg_rating",4d,
            "catavg:A",4.5,"catavg:B",3.5,"catavg:C",3d);
    static final String VERSION = digest(List.of("synthetic-v1", CATALOG, PROFILE,
            "v1:0.3:0.5", "diversity:1", "ad-slots:2,6", "CPC:2000000:0.2:1000000:0.15"));

    /** 顺序数组与按键排序的对象分别编码，避免哈希表迭代顺序影响同批核对。 */
    static String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));
        } catch (Exception failure) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    record Snapshot(List<Long> ids, Map<Long, Item> items, Map<Long, Map<String, Double>> features, String digest) {}
    static Snapshot read(String scene, List<Long> ids) {
        var items = new HashMap<Long, Item>();
        var values = new HashMap<Long, Map<String, Double>>();
        for (Candidate c : CATALOG) {
            items.put(c.id, new Item(c.id, "synthetic", c.category, List.of(), "", c.popularity));
            values.put(c.id, Map.of("item_pop_norm", c.popularity, "item_avg_rating", 4d));
        }
        return new Snapshot(List.copyOf(ids),Map.copyOf(items),Map.copyOf(values),digest(List.of(VERSION,scene,ids)));
    }
}
