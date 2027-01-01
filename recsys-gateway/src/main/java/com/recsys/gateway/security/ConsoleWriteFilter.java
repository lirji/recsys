package com.recsys.gateway.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.DiagnosticWire;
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
    private static final byte[] OVERFLOW = new byte[0];
    // 样图接口的 Base64 返回值上限 256 KiB，解码后最多 192 KiB。
    private static final int SAMPLE_BYTES=192*1024;
    private final boolean images;
    private final boolean versioned;
    private final int batchLimit;
    private final GatewayErrorResponses errors;
    private long minute;
    private int attempts;

    public ConsoleWriteFilter(@Value("${recsys.experiment.versions.enabled:false}") boolean versioned,
                              @Value("${recsys.console.experience.gateway-batches-per-minute:0}") int batchLimit,
                              @Value("${recsys.personal.images.enabled:false}") boolean images,
                              GatewayErrorResponses errors) {
        this.images=images;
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
        boolean search=path.matches("/api/console/((events|audit|users)/search|catalog/import-checks|operations/(strategies|search-rules)/preview)");
        boolean command=path.matches("/api/(console/catalog/commands|console/operations/(strategies|search-rules)/commands|user/[1-9][0-9]*/interest-commands)/[^/]+");
        if (search || command && request.getMethod()!=HttpMethod.GET) {
            var headers=request.getHeaders();
            if (request.getMethod()!=(search?HttpMethod.POST:HttpMethod.PUT)
                    || !path.equals(request.getURI().getRawPath()) || request.getURI().getRawQuery()!=null
                    || headers.containsKey("Content-Encoding") || headers.getOrEmpty("Content-Type").size()!=1
                    || !headers.getFirst("Content-Type").equalsIgnoreCase("application/json"))
                return errors.writeError(exchange, ErrorCode.BAD_REQUEST);
            return bounded(exchange,chain,4096,false,false,errors,ErrorCode.PAYLOAD_TOO_LARGE);
        }
        boolean restrictedPut=request.getMethod()==HttpMethod.PUT &&
                (com.recsys.common.personal.PersonalIdentity.ownsPath(path) || path.startsWith("/api/console/job-commands/")
                || path.matches("/api/advertiser/[0-9]+/(?:finance/commands|campaign-commands|simulation-commands)/[^/]+"));
        boolean diagnostic = path.startsWith("/api/debug/") || request.getURI().getPath().startsWith("/api/debug/");
        boolean emptyRecall = diagnostic && "mode=recall".equals(request.getURI().getRawQuery());
        if (diagnostic) {
            exchange.getResponse().getHeaders().setCacheControl("no-store");
            if (!DiagnosticWire.valid(request.getMethod().name(), request.getURI().getRawPath(),
                    request.getURI().getRawQuery(), request.getHeaders().getOrEmpty("Content-Type"),
                    request.getHeaders().containsKey("Content-Encoding")))
                return errors.writeError(exchange, ErrorCode.BAD_REQUEST);
        }
        if (!restrictedPut && request.getMethod()!=HttpMethod.POST) return chain.filter(exchange);
        int max;
        boolean image=restrictedPut && path.startsWith("/api/me/images/");
        if (diagnostic) {
            max = DiagnosticWire.LIMIT;
        } else if (image) {
            if (!images) return errors.writeError(exchange,ErrorCode.FORBIDDEN);
            var headers=request.getHeaders();
            // 只有规范命令号下的单份图片允许例外。其余本人命令仍只接受小型 JSON。
            if (!path.matches("/api/me/images/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
                    || !path.equals(request.getURI().getRawPath()) || request.getURI().getRawQuery()!=null
                    || headers.containsKey("Content-Encoding") || headers.containsKey("Content-Disposition")
                    || headers.getOrEmpty("Content-Type").size()!=1
                    || !java.util.Set.of("image/png","image/jpeg").contains(headers.getFirst("Content-Type"))) {
                return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
            }
            max=SAMPLE_BYTES;
        } else if (restrictedPut || path.equals("/api/me/suggestions")) {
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

        return bounded(exchange, chain, max, emptyRecall, image, errors, ErrorCode.BAD_REQUEST);
    }

    /** 有界读取完毕后才转发。既有接口保留原错误码，新协议可单独指定 413。 */
    static Mono<Void> bounded(ServerWebExchange exchange, GatewayFilterChain chain, int max,
                              boolean emptyRecall, boolean image, GatewayErrorResponses errors, ErrorCode overflow) {
        var request = exchange.getRequest();
        if (request.getHeaders().getContentLength()>max) return errors.writeError(exchange,overflow);
        // 空召回与超限必须可区分。Flux 包装防止单缓冲区快捷路径绕过累计上限。
        return DataBufferUtils.join(request.getBody().hide(),max).map(buffer->{
            try {
                byte[] bytes=new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                return bytes;
            } finally { DataBufferUtils.release(buffer); }
        }).onErrorReturn(DataBufferLimitException.class,OVERFLOW).defaultIfEmpty(new byte[0])
        .flatMap(bytes->{
            if (bytes==OVERFLOW || bytes.length>max) return errors.writeError(exchange,overflow);
            if ((bytes.length==0) != emptyRecall) return errors.writeError(exchange,ErrorCode.BAD_REQUEST);
            var bounded=new ServerHttpRequestDecorator(request) {
                @Override public Flux<DataBuffer> getBody() {
                    if (emptyRecall) return Flux.empty();
                    return Flux.defer(()->Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
                }
            };
            var forwarded=chain.filter(exchange.mutate().request(bounded).build());
            return image ? forwarded.doFinally(signal->java.util.Arrays.fill(bytes,(byte)0)) : forwarded;
        });
    }
}
