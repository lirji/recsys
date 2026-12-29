package com.recsys.platform.security;

import java.util.stream.Stream;

/** 两层安全链只兼容原公开 GET，新增子路径不继承公开权限。 */
public final class ConsoleRoutes {
    private ConsoleRoutes() {}

    /** 每次返回独立数组，路径参数限数字，避免后续静态子路由误入白名单。 */
    public static String[] publicReads() {
        return Stream.of("alerts", "diagnosis", "items", "items/{id:[0-9]+}", "user/{id:[0-9]+}",
                "report/index", "report/file", "system/overview", "system/modules", "system/health",
                "system/metrics", "system/apis", "system/commands", "system/ops")
                .map(path -> "/api/console/" + path).toArray(String[]::new);
    }
}
