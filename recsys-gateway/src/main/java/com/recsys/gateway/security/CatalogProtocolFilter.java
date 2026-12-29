package com.recsys.gateway.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.gateway.web.GatewayErrorResponses;
import com.recsys.platform.security.AuthProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.regex.Pattern;

/** 先封住混合部署的可靠写入口。只识别目录协议，不解析业务正文或执行资源判权。 */
@Component
public final class CatalogProtocolFilter implements GlobalFilter, Ordered {
    private static final String COMMAND = "X-Catalog-Command-Id";
    private static final String OWNER = "X-Catalog-Advertiser-Id";
    private static final String ROOT = "/api/advertiser";
    private static final Pattern WRITES = Pattern.compile(
            "POST /api/advertiser(?:/[0-9]+/ad|/ad/[0-9]+/(?:creative|bidword|review|submit-review))?"
          + "|PUT /api/advertiser/(?:[0-9]+|ad/[0-9]+(?:/status)?|(?:bidword|creative)/[0-9]+)"
          + "|PUT /api/advertiser/[0-9]+/campaign-commands/[0-9a-f-]{36}"
          + "|DELETE /api/advertiser/(?:ad|creative|bidword)/[0-9]+");
    private static final Pattern UUID = Pattern.compile("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private final boolean strict;
    private final boolean admission;
    private final AuthProperties auth;
    private final GatewayErrorResponses errors;

    public CatalogProtocolFilter(@Value("${AD_CATALOG_STRICT_HEADERS:false}") boolean strict,
                                 @Value("${AD_CATALOG_ADMISSION:false}") boolean admission,
                                 AuthProperties auth, GatewayErrorResponses errors) {
        this.strict = strict;
        this.admission = admission;
        this.auth = auth;
        this.errors = errors;
    }

    /** 在转发至任何新旧节点前校验，禁止删除命令头再降级。 */
    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var request = exchange.getRequest();
        var headers = request.getHeaders();
        String path = request.getPath().pathWithinApplication().value();
        boolean marked = headers.containsKey(COMMAND) || headers.containsKey(OWNER);
        boolean write = WRITES.matcher(request.getMethod().name() + " " + path).matches();
        if (!marked && (!strict || !write)) return chain.filter(exchange);
        if (!write || !single(headers, COMMAND) || !UUID.matcher(headers.getFirst(COMMAND)).matches()
                || (ROOT.equals(path) ? headers.containsKey(OWNER) : !validOwner(headers))) {
            return errors.writeError(exchange, ErrorCode.BAD_REQUEST);
        }
        if(path.contains("/campaign-commands/") && (!path.equals(ROOT+"/"+headers.getFirst(OWNER)+"/campaign-commands/"+headers.getFirst(COMMAND))
                || !path.equals(request.getURI().getRawPath()) || request.getURI().getRawQuery()!=null)) {
            return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
        }
        if (!strict || !admission || !auth.isEnabled()) {
            return errors.writeError(exchange, ErrorCode.CATALOG_NOT_READY);
        }
        return chain.filter(exchange);
    }

    private static boolean single(HttpHeaders headers, String name) {
        var values = headers.get(name);
        return values != null && values.size() == 1;
    }

    private static boolean validOwner(HttpHeaders headers) {
        if (!single(headers, OWNER)) return false;
        String value = headers.getFirst(OWNER);
        try {
            return value.matches("[1-9][0-9]{0,18}") && Long.parseLong(value) > 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    @Override public int getOrder() { return -1; }
}
