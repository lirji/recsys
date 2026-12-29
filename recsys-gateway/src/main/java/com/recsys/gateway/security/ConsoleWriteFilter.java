package com.recsys.gateway.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.gateway.web.GatewayErrorResponses;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 切换版本权威后封锁旧写，并在控制台入口限制新命令和体验正文。 */
@Component
public class ConsoleWriteFilter implements GlobalFilter, Ordered {
    private final boolean versioned;
    private final int batchLimit;
    private final GatewayErrorResponses errors;
    private long minute;
    private int attempts;

    public ConsoleWriteFilter(@Value("${recsys.experiment.versions.enabled:false}") boolean versioned,
                              @Value("${recsys.console.experience.gateway-batches-per-minute:0}") int batchLimit,
                              GatewayErrorResponses errors) {
        this.versioned=versioned;
        this.batchLimit=batchLimit;
        this.errors=errors;
    }

    /** 单节点全局保护，无需存储主体。构建与主体配额仍由接收服务裁决。 */
    private synchronized boolean admit() {
        long now=System.currentTimeMillis()/60000;
        if (now>minute) { minute=now; attempts=0; }
        if (attempts>=batchLimit) return false;
        attempts++;
        return true;
    }

    @Override public int getOrder() { return -2; }

    /** 对分块传输同样设置上限，拒绝部分转发。 */
    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var request=exchange.getRequest();
        String path=request.getPath().pathWithinApplication().value();
        if (versioned && path.startsWith("/api/experiment/") && !path.equals("/api/experiment/commands")
                && (request.getMethod()==HttpMethod.POST || request.getMethod()==HttpMethod.DELETE)) {
            return errors.writeError(exchange,ErrorCode.CONFLICT);
        }
        boolean restrictedPut=request.getMethod()==HttpMethod.PUT &&
                (path.startsWith("/api/me/") || path.startsWith("/api/console/job-commands/"));
        if (!restrictedPut && request.getMethod()!=HttpMethod.POST) return chain.filter(exchange);
        int max;
        if (restrictedPut) {
            if (!org.springframework.http.MediaType.APPLICATION_JSON.isCompatibleWith(request.getHeaders().getContentType())
                    || request.getHeaders().containsKey("Content-Encoding") || request.getURI().getRawQuery()!=null) {
                return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
            }
            max=4096;
        } else if (path.equals("/api/console/experience/batches")) {
            if (batchLimit<=0) return errors.writeError(exchange,ErrorCode.FORBIDDEN);
            if (!org.springframework.http.MediaType.APPLICATION_JSON.isCompatibleWith(request.getHeaders().getContentType())
                    || request.getHeaders().containsKey("Content-Encoding")) {
                return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
            }
            if (!admit()) return errors.writeError(exchange,ErrorCode.TOO_MANY_REQUESTS);
            max=32768;
        } else if (path.equals("/api/experiment/commands")) max=262144;
        else if (path.matches("/api/console/incidents/[^/]+/actions")) max=4096;
        else return chain.filter(exchange);

        if (request.getHeaders().getContentLength()>max) return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
        return DataBufferUtils.join(request.getBody(),max).map(buffer->{
            try {
                byte[] bytes=new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                return bytes;
            } finally { DataBufferUtils.release(buffer); }
        }).onErrorReturn(DataBufferLimitException.class,new byte[0]).defaultIfEmpty(new byte[0])
        .flatMap(bytes->{
            if (bytes.length==0 || bytes.length>max) return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
            var bounded=new ServerHttpRequestDecorator(request) {
                @Override public Flux<DataBuffer> getBody() {
                    return Flux.defer(()->Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
                }
            };
            return chain.filter(exchange.mutate().request(bounded).build());
        });
    }
}
