package com.recsys.platform.web;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.recsys.common.error.ErrorCode;

import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 管理面新协议只接受精确路径和有界 JSON 对象。 */
public final class BusinessBody {
    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private BusinessBody() {}

    public static void input(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.BAD_REQUEST);
    }

    public static void check(boolean ok) {
        if (!ok) throw new PublicHttpException(ErrorCode.CONFLICT);
    }

    public static JsonNode parse(String text) {
        if (text == null) throw new PublicHttpException(ErrorCode.NOT_FOUND);
        try {
            return JSON.readTree(text);
        } catch (IOException e) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }

    public static JsonNode read(HttpServletRequest request, String path, String... fields) {
        if (request.getContentLengthLong() > 4096)
            throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
        input(
                path.equals(request.getRequestURI())
                        && request.getQueryString() == null
                        && request.getHeader("Content-Encoding") == null
                        && Collections.list(request.getHeaders("Content-Type"))
                                .equals(List.of("application/json")));
        try {
            var bytes = request.getInputStream().readNBytes(4097);
            if (bytes.length > 4096) throw new PublicHttpException(ErrorCode.PAYLOAD_TOO_LARGE);
            input(bytes.length > 0);
            var node =
                    parse(
                            StandardCharsets.UTF_8
                                    .newDecoder()
                                    .decode(ByteBuffer.wrap(bytes))
                                    .toString());
            input(node.isObject());
            var names = Set.of(fields);
            node.fieldNames().forEachRemaining(key -> input(names.contains(key)));
            return node;
        } catch (IOException e) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }

    public static long number(JsonNode node) {
        input(node.isTextual() && node.asText().matches("0|[1-9][0-9]{0,18}"));
        try {
            return Long.parseLong(node.asText());
        } catch (NumberFormatException e) {
            throw new PublicHttpException(ErrorCode.BAD_REQUEST);
        }
    }
}
