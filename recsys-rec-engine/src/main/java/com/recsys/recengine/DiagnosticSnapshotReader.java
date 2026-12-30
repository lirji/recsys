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
    record Candidate(long id, String category, double popularity) {}
    static final List<Candidate> CATALOG = List.of(
            new Candidate(7,"A",0.98), new Candidate(9,"A",0.86), new Candidate(3,"B",0.72),
            new Candidate(4,"C",0.62), new Candidate(8,"B",0.56), new Candidate(6,"C",0.45));

    record Hit(long itemId, double score) {}
    static final List<Long> SEEDS = List.of(52L,51L);
    static final int QUOTA = 100;
    // 两个种子重复命中 7 和 9，最高分有时来自后一个种子。缺失倒排与已确认的空表有不同语义。
    static final Map<String,Map<Long,List<Hit>>> INDEX = Map.of(
            "I2I",Map.of(52L,List.of(new Hit(9,.8),new Hit(7,.6),new Hit(8,.5)),
                         51L,List.of(new Hit(7,.9),new Hit(3,.7),new Hit(9,.4),new Hit(6,.3))),
            "SWING",Map.of(52L,List.of(new Hit(7,.8),new Hit(4,.7),new Hit(9,.6)),
                           51L,List.of(new Hit(9,.9),new Hit(7,.5),new Hit(8,.4),new Hit(6,.2))));
    static final List<Long> IDS = CATALOG.stream().map(Candidate::id).toList();
    static final Map<String,Double> PROFILE = Map.of("user_act_norm",0.5,"user_avg_rating",4d,
            "catavg:A",4.5,"catavg:B",3.5,"catavg:C",3d);
    static final String DATASET = "synthetic-v2";
    // 仅用于重排的六维合成向量，排序模型输入契约不变。
    static final Map<Long,List<Float>> VECTORS = Map.of(
            7L,List.of(1f,0f,0f,0f,0f,0f), 9L,List.of(.99f,.13f,0f,0f,0f,0f),
            3L,List.of(0f,0f,1f,0f,0f,0f), 8L,List.of(0f,0f,.8f,.6f,0f,0f),
            4L,List.of(0f,0f,0f,0f,1f,0f), 6L,List.of(0f,0f,0f,0f,.7f,.7f));
    static final Map<String,String> PARAMS = Map.of("maxSameCategory","1","lambda","0.8","dppAlpha","1.0");
    static final String VERSION = digest(List.of(DATASET, CATALOG, PROFILE, SEEDS, QUOTA, INDEX,
            "v1:0.3:0.5", VECTORS, PARAMS, "ad-slots:2,6", "CPC:2000000:0.2:1000000:0.15"));

    /** 顺序数组与按键排序的对象分别编码，避免哈希表迭代顺序影响同批核对。 */
    static String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(value)));
        } catch (Exception failure) {
            throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    record Snapshot(List<Long> ids, Map<Long, Item> items, Map<Long, Map<String, Double>> features,
                    Map<Long,List<Float>> vectors, String digest) {}
    static Snapshot read(String scene, List<Long> ids) {
        var items = new HashMap<Long, Item>();
        var values = new HashMap<Long, Map<String, Double>>();
        var vectors = new HashMap<Long,List<Float>>();
        for (Candidate c : CATALOG) {
            if (!ids.contains(c.id)) continue;
            if (VECTORS.containsKey(c.id)) vectors.put(c.id,VECTORS.get(c.id));
            items.put(c.id, new Item(c.id, "synthetic", c.category, List.of(), "", c.popularity));
            values.put(c.id, Map.of("item_pop_norm", c.popularity, "item_avg_rating", 4d));
        }
        return new Snapshot(List.copyOf(ids),Map.copyOf(items),Map.copyOf(values),Map.copyOf(vectors),
                digest(List.of(VERSION,scene,ids,items,values,vectors,PROFILE)));
    }
}
