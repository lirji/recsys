package com.recsys.console.observation;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.util.MultiValueMap;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 限定查询形状，区分无效请求、不可见资源、不可验证的上游响应。 */
final class ObservationGuard {
    static final long MAX_TIME = 8640000000000000L;
    static final Pattern ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,119}");

    private ObservationGuard() {}

    static void input(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.BAD_REQUEST);
    }

    static void verify(boolean ok) {
        if (!ok) throw unavailable();
    }

    static void visible(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.NOT_FOUND);
    }

    static PublicHttpException unavailable() {
        return new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
    }

    static void parameters(MultiValueMap<String,String> params, String... allowed) {
        input(Set.of(allowed).containsAll(params.keySet()));
        params.values().forEach(values -> input(values.size() == 1 && !values.getFirst().isBlank()));
    }

    static String traceId(String value) {
        input(value != null && value.matches("[0-9a-fA-F]{32}") && !value.equals("0".repeat(32)));
        return value.toLowerCase(Locale.ROOT);
    }

    static void window(long start, long end) {
        input(start >= 0 && start < end && end <= MAX_TIME && end - start <= 86400000);
    }
}
