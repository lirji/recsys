package com.recsys.recengine.personal;

import java.util.List;

/** 面向用户的理由只依据实际进入候选的公开召回信号，禁止透传内部解释、得分和分桶。 */
public final class PublicReasonProjector {
    public static final String VERSION="public-v1";
    private PublicReasonProjector() {}

    /** 仅在可证明的来源出现时冻结理由。标签与私有画像没有可披露证据时保留空。 */
    public static String project(List<String> channels) {
        if(channels==null) return null;
        if(channels.contains("HOT")) return "TRENDING";
        if(channels.contains("VECTOR") || channels.contains("SEMANTIC")) return "SIMILAR";
        return null;
    }

    /** 已签发理由只能按原模板版本呈现。 */
    public static String display(String version,String code) {
        if(!VERSION.equals(version) || code==null) return null;
        return switch(code) {
            case "TRENDING" -> "近期热门";
            case "SIMILAR" -> "内容相似";
            default -> null;
        };
    }
}
