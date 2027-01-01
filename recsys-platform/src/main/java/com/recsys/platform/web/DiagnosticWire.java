package com.recsys.platform.web;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 两端共用规范路径和原始查询串，不接受解码别名、重复键或混合编码。 */
public final class DiagnosticWire {
    public static final String PATH = "/api/debug/decisions";
    public static final String PREVIEW = "/api/debug/preview";
    public static final int LIMIT = 4096;
    private static final Set<String> MODES = Set.of("mode=recall", "mode=capabilities", "mode=compare", "mode=history");
    private static final Pattern JSON = Pattern.compile("application/json(?: *; *charset *= *(?:UTF-8|\"UTF-8\"))?",
            Pattern.CASE_INSENSITIVE);

    private DiagnosticWire() {}

    /** 空正文召回兼容浏览器默认表单类型，其他模式只接受单个 JSON 媒体类型。 */
    public static boolean valid(String method, String path, String query, List<String> types, boolean encoded) {
        if (!"POST".equals(method) || !(PATH.equals(path) || PREVIEW.equals(path) && query == null) || encoded || types.size() > 1
                || query != null && !MODES.contains(query)) return false;
        boolean recall = "mode=recall".equals(query);
        if (types.isEmpty()) return recall;
        String type = types.getFirst();
        return JSON.matcher(type).matches() || recall && type.equalsIgnoreCase("application/x-www-form-urlencoded");
    }
}
