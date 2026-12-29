package com.recsys.console.jobs;

import com.recsys.common.error.ErrorCode;
import com.recsys.console.persistence.mapper.jobs.ConsoleJobMapper.Query;
import com.recsys.console.persistence.mapper.jobs.ConsoleJobMapper.Row;
import com.recsys.platform.web.PublicHttpException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 分页只在服务端保存排序位置。游标不能换主体、换条件或用于另一集合，后续请求重新鉴权。 */
final class JobPages {
    static final String PIPELINE="RELEASE_AUDIT";
    private final StringRedisTemplate redis;
    private final JobConsoleStore store;
    record Page<T>(List<T> items,String nextCursor,String asOf,String coverage) {}

    JobPages(StringRedisTemplate redis,JobConsoleStore store) {
        this.redis=redis;
        this.store=store;
    }

    <T extends Row> Page<T> page(String scope,String actor,String type,MultiValueMap<String,String> args,
                                 Function<Query,List<T>> query) {
        boolean commands="receipts".equals(type);
        var allowed=commands?Set.of("cursor","limit","state"):Set.of("cursor","limit","pipeline","window","state");
        args.forEach((key,values)->input(allowed.contains(key) && values.size()==1 && !values.getFirst().isBlank()));
        input(!args.containsKey("pipeline") || PIPELINE.equals(args.getFirst("pipeline")));
        String limit=args.getFirst("limit");
        input(limit==null || limit.matches("[1-9][0-9]?|100"));
        int size=limit==null?20:Integer.parseInt(limit);
        String state=args.getFirst("state");
        var states=commands?Set.of("ACCEPTED","RUNNING","PAUSED","SUCCEEDED","REJECTED"):
                Set.of("PENDING","RUNNING","SUCCEEDED","FAILED","CANCELLED");
        input(state==null || states.contains(state));
        Long window=args.containsKey("window")?instant(args.getFirst("window")).getEpochSecond():null;
        String prefix="recsys:jobs:"+scope+":"+digest(actor)+":"+type+":"+state+":"+window+":"+size+":";
        long until=store.mapper.now();
        String key=null;
        Long position=null;
        if (args.containsKey("cursor")) {
            String saved=redis.opsForValue().get(prefix+uuid(args.getFirst("cursor")));
            if (saved==null || !saved.matches("[0-9]{1,18}:[0-9]{1,18}:[a-f0-9-]{36,64}")) throw conflict();
            String[] fields=saved.split(":");
            until=Long.parseLong(fields[0]);
            position=Long.parseLong(fields[1]);
            key=fields[2];
        }
        var rows=query.apply(new Query(scope,actor,PIPELINE,state,window,until,position,key,size+1));
        String next=null;
        if (rows.size()>size) {
            rows=rows.subList(0,size);
            var last=rows.getLast();
            next=UUID.randomUUID().toString();
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(prefix+next,
                    until+":"+last.position()+":"+last.pageKey(),Duration.ofMinutes(5)))) {
                throw new PublicHttpException(ErrorCode.SERVICE_UNAVAILABLE);
            }
        }
        store.audit(scope,actor,"list",type);
        return new Page<>(List.copyOf(rows),next,Instant.ofEpochSecond(until/1000000,(until%1000000)*1000).toString(),
                "CREATED_BY_CUTOFF_CURRENT_STATE");
    }

    static Instant instant(String text) {
        try {
            var value=Instant.parse(text);
            input(value.getEpochSecond()>0 && value.getNano()==0 && value.toString().equals(text));
            return value;
        } catch (RuntimeException invalid) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
    }

    static UUID uuid(String text) {
        try {
            UUID id=UUID.fromString(text);
            input(id.toString().equals(text));
            return id;
        } catch (RuntimeException invalid) { throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
    }

    static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static void input(boolean valid) { if (!valid) throw new PublicHttpException(ErrorCode.BAD_REQUEST); }
    static PublicHttpException conflict() { return new PublicHttpException(ErrorCode.CONFLICT); }
}
