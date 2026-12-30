package com.recsys.common.feature;

import java.util.*;

/** 排序向量的登记顺序也是训练和服务端装配契约。依赖仅可引用同版集合中的列。 */
public record FeatureSchema(List<Field> fields) {
    public static final List<String> EXTENDED = List.of("item_pop_norm", "item_avg_rating", "user_act_norm",
            "user_avg_rating", "user_cat_affinity", "user_cat_cnt_norm", "user_cat_ratio", "item_rating_std");
    public static final List<String> BASIC = EXTENDED.subList(0,5);

    public record Field(String code, String entity, String type, double fallback, double tolerance,
                        long windowMs, long refreshMs, long ttlMs, String source, String calculation,
                        String sensitivity, List<String> dependencies) {
        public Field {
            dependencies = List.copyOf(dependencies);
            for (String id : List.of(code,entity,source,calculation,sensitivity))
                require(id.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}"));
            require(Set.of("INT","FLOAT").contains(type) && valid(type,fallback)
                    && Double.isFinite(tolerance) && tolerance>=0 && (!"INT".equals(type) || tolerance==0)
                    && windowMs>0 && refreshMs>0 && ttlMs>=refreshMs
                    && dependencies.size()==new HashSet<>(dependencies).size());
        }

        /** 整数限制在双精度可无损表示的范围内。 */
        public boolean accepts(double value) { return valid(type,value); }

        private static boolean valid(String type,double value) {
            return Double.isFinite(value) && (!"INT".equals(type)
                    || (Math.rint(value)==value && Math.abs(value)<9007199254740992d));
        }
    }

    public FeatureSchema {
        fields = List.copyOf(fields);
        var order = fields.stream().map(Field::code).toList();
        require(order.equals(BASIC) || order.equals(EXTENDED));
        var pending = new HashMap<String,List<String>>();
        fields.forEach(f -> pending.put(f.code(), f.dependencies()));
        var done = new HashSet<String>();
        while (!pending.isEmpty()) {
            // 无可移除的叶子表示环或外部悬空引用。
            require(pending.entrySet().removeIf(e -> done.containsAll(e.getValue()) && done.add(e.getKey())));
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("无效的特征定义或依赖");
    }
}
