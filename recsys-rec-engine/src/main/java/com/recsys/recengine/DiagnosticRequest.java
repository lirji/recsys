package com.recsys.recengine;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.DiagnosticWire;
import com.recsys.platform.web.PublicHttpException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 只解析有界 UTF-8 原文，避免 Spring 的表单合并和字符串、浮点数到整数的隐式转换。 */
final class DiagnosticRequest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 预览不继承决策的 mode 和空正文例外。 */
    static JsonNode preview(HttpServletRequest request) {
        require(DiagnosticWire.PREVIEW.equals(request.getRequestURI()));
        return read(request,null);
    }

    static JsonNode read(HttpServletRequest request, String query) {
        require(Objects.equals(query, request.getQueryString())
                && DiagnosticWire.valid(request.getMethod(), request.getRequestURI(), query,
                Collections.list(request.getHeaders("Content-Type")), request.getHeader("Content-Encoding") != null)
                && request.getContentLengthLong() <= DiagnosticWire.LIMIT);
        try {
            byte[] bytes = request.getInputStream().readNBytes(DiagnosticWire.LIMIT + 1);
            if ("mode=recall".equals(query)) {
                require(bytes.length == 0 && request.getContentLengthLong() <= 0);
                return null;
            }
            require(bytes.length > 0 && bytes.length <= DiagnosticWire.LIMIT);
            return JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (IOException invalid) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }

    static List<Long> candidates(JsonNode array) {
        require(array.isArray() && array.size() >= 2 && array.size() <= 100);
        Set<Long> ids = new LinkedHashSet<>();
        for (var id : array) {
            require(id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0
                    && id.longValue() <= 9_007_199_254_740_991L && ids.add(id.longValue()));
        }
        return List.copyOf(ids);
    }

    static void require(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.BAD_REQUEST);
    }
}
