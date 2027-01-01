package com.recsys.platform.security;

/** 旧控制台可指定任意用户或策略，必须先过管理角色，再按领域核验资源。 */
public final class ConsoleRoutes {
    private ConsoleRoutes() {}

    public static String[] management() {
        return new String[]{"/api/console/**", "/api/debug/**", "/api/recommend/**", "/api/search/**",
                "/api/feed/**", "/api/search-ads/**", "/api/query/**", "/api/user/**",
                "/api/behavior", "/api/behavior/", "/api/behavior/batch", "/api/behavior/batch/",
                "/api/experiment/**"};
    }

    /** 旧回传缺少可核验的交付资格，旧实验写绕过版本锁。 */
    public static String[] retired() {
        return new String[]{"/api/ad/**", "/api/experiment/enabled", "/api/experiment/*/enabled",
                "/api/experiment/*/*/weight", "/api/experiment/override"};
    }
}
