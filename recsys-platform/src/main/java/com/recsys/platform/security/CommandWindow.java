package com.recsys.platform.security;

import com.recsys.common.error.ErrorCode;
import com.recsys.platform.web.PublicHttpException;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 命令列表按受理时间和原号倒序翻页。每页重新判权，游标只用于定位。 */
public final class CommandWindow {
    public record Row(String commandId, String action, String state, String resourceId, Instant createdAt) {}
    public record Page(List<Row> items, String nextCursor, Instant asOf, String coverage, String source) {}
    public final Instant asOf, from, before;
    public final String state, after;
    public final int size;
    private final String binding, secret;

    /** 截点和查询条件与主体、部署、资源一起签名，禁止混用不同筛选的页。 */
    public CommandWindow(String secret, String domain, String actor, String state, Instant from, Instant to,
                         int limit, String cursor) {
        this.secret=secret;
        this.binding=Arrays.asList(domain,Base64.getUrlEncoder().encodeToString(actor.getBytes(UTF_8)),state,from,to,limit).toString();
        if (limit<1 || limit>100 || state!=null && !Set.of("ADMITTED","RUNNING","PAUSED","COMPLETED","REJECTED","PENDING").contains(state))
            throw invalid();
        this.state=state;
        this.from=from;
        this.size=limit+1;
        Instant now=Instant.now();
        if(cursor==null) {
            asOf=to!=null && to.isBefore(now)?to:now;
            before=null;
            after=null;
        } else {
            try {
                if(cursor.length()>400)throw invalid();
                var fields=new String(Base64.getUrlDecoder().decode(cursor),UTF_8).split("[|]",-1);
                if(fields.length!=4 || !java.security.MessageDigest.isEqual(fields[3].getBytes(UTF_8),
                        signature(String.join("|",fields[0],fields[1],fields[2])).getBytes(UTF_8))) throw invalid();
                asOf=Instant.parse(fields[0]);
                before=Instant.parse(fields[1]);
                after=UUID.fromString(fields[2]).toString();
            } catch(RuntimeException bad){throw invalid();}
        }
        if(from!=null && !from.isBefore(asOf)) throw invalid();
    }

    /** 开户分布在两个 home，先逐库限量，再用与数据库一致的 UUID 文本顺序归并。 */
    public Page page(List<Row> rows,String source) {
        var items=rows.stream().sorted(Comparator.comparing(Row::createdAt).thenComparing(Row::commandId).reversed())
                .limit(size-1).toList();
        String next=null;
        if(rows.size()>=size) {
            var last=items.getLast();
            String value=asOf+"|"+last.createdAt()+"|"+last.commandId();
            next=Base64.getUrlEncoder().withoutPadding().encodeToString((value+"|"+signature(value)).getBytes(UTF_8));
        }
        return new Page(items,next,asOf,"按创建时间截取，状态以查询时为准",source);
    }

    private String signature(String value) {
        try {
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(UTF_8),"HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(("command-page:"+binding+value).getBytes(UTF_8)));
        } catch(java.security.GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    private static PublicHttpException invalid(){return new PublicHttpException(ErrorCode.BAD_REQUEST);}
}
