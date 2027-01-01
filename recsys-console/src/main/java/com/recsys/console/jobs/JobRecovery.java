package com.recsys.console.jobs;

import static com.recsys.console.jobs.JobPages.input;

import com.recsys.platform.security.ResourceAccess;

import java.util.List;
import java.util.Map;

/** 已登记管线共用 E09 动作权限与版本门槛。运行器仍由各自权威域持有。 */
public final class JobRecovery {
    private static final Map<String, String> ACTIONS =
            Map.of("VALIDATE", "validate", "RUN", "run", "RESUME", "resume", "CANCEL", "cancel");

    private JobRecovery() {}

    public static String authorize(ResourceAccess access, String pipeline, String action) {
        input(ACTIONS.containsKey(action));
        access.require("pipeline", pipeline, ACTIONS.get(action));
        return access.scope();
    }

    public static List<String> actions(ResourceAccess access, String pipeline) {
        return ACTIONS.entrySet().stream()
                .filter(entry -> access.allows("pipeline", pipeline, entry.getValue()))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
    }

    /** 恢复和取消必须指向一个已提交检查点，禁止另建运行。 */
    public static void validate(String action, boolean existing, long version) {
        input(ACTIONS.containsKey(action));
        boolean recovery = action.equals("CANCEL") || action.equals("RESUME");
        input(recovery == existing && existing == (version > 0));
    }
}
