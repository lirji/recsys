package com.recsys.recengine.filter;

import com.recsys.common.constant.RedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.*;

/** 原已看集合与反馈代同槽。成员、基数、时间在同一脚本内处理，重复消息不推进。 */
public final class SeenRedis {
    private SeenRedis() {}
    private static final DefaultRedisScript<Long> APPLY=new DefaultRedisScript<>("""
            local old=redis.call('SCARD',KEYS[1])
            local m=redis.call('HMGET',KEYS[2],'epoch','generation','members','changed')
            if redis.call('EXISTS',KEYS[2])==1 and
                (not m[1] or #m[1]~=36 or not string.match(m[1], '^[a-f0-9]+%-[a-f0-9]+%-[a-f0-9]+%-[a-f0-9]+%-[a-f0-9]+$')
                 or string.sub(m[1],9,9)~='-' or string.sub(m[1],14,14)~='-' or string.sub(m[1],19,19)~='-' or string.sub(m[1],24,24)~='-'
                 or not m[2] or not string.match(m[2], '^[1-9]%d*$') or tonumber(m[2])>=9007199254740991
                 or not m[3] or tostring(old)~=m[3] or old<1
                 or not m[4] or not string.match(m[4], '^[1-9]%d*$') or tonumber(m[4])>9007199254740991) then
              return redis.error_reply('seen generation mismatch')
            end
            local added=redis.call('SADD',KEYS[1],ARGV[1])
            if added==1 or not m[1] then
              local t=redis.call('TIME')
              local now=t[1]*1000+math.floor(t[2]/1000)
              redis.call('HSET',KEYS[2],'epoch',m[1] or ARGV[2],'generation',string.format('%.0f',(tonumber(m[2]) or 0)+1),
                'members',old+added,'changed',now)
            end
            return added
            """,Long.class);
    private static final DefaultRedisScript<String> READ=new DefaultRedisScript<>("""
            local m=redis.call('HMGET',KEYS[2],'epoch','generation','members','changed')
            if not m[1] or not m[2] or not m[3] or not m[4] or tonumber(m[3])~=redis.call('SCARD',KEYS[1]) then return nil end
            return table.concat(m,'/')
            """,String.class);
    private static final DefaultRedisScript<Long> OVERLAP=new DefaultRedisScript<>("""
            local matches=redis.call('SMISMEMBER',KEYS[1],unpack(ARGV))
            for _,v in ipairs(matches) do if v==1 then return 1 end end
            return 0
            """,Long.class);

    private static List<String> keys(long user) {
        return List.of(RedisKeys.seenItems(user),RedisKeys.seenGeneration(user));
    }

    /** 首次捕获会登记现有集合基数和新纪元，写失败保留原有消费恢复流程。 */
    public static Long add(StringRedisTemplate redis,long user,long item) {
        if(user<1 || item<1) throw new IllegalArgumentException("反馈键无效");
        return redis.execute(APPLY,keys(user),Long.toString(item),UUID.randomUUID().toString());
    }

    /** 缺少元数据、集合丢失或基数漂移时，调用方必须旁路或拒绝。 */
    public static Optional<SeenGeneration> generation(StringRedisTemplate redis,long user) {
        try {
            var value=redis.execute(READ,keys(user));
            if(value==null) return Optional.empty();
            var parts=value.split("/",-1);
            if(parts.length!=4) return Optional.empty();
            var generation=new SeenGeneration(parts[0],Long.parseLong(parts[1]),Long.parseLong(parts[2]),Long.parseLong(parts[3]));
            // 副本只有收到首个正反馈才建元数据。零代留给已完成权威扫描的直读库。
            if(generation.members()==0 || generation.generation()>=9007199254740991L
                    || generation.changedMs()>9007199254740991L || !generation.keyPart().equals(value)) return Optional.empty();
            return Optional.of(generation);
        } catch(RuntimeException unavailable) { return Optional.empty(); }
    }

    /** 批量核对原始十进制 ID，长整数不经过 Lua 浮点数。 */
    public static Optional<Boolean> intersects(StringRedisTemplate redis,long user,List<Long> ids) {
        if(ids.isEmpty()) return Optional.of(false);
        if(ids.size()>1000) return Optional.empty();
        try {
            var result=redis.execute(OVERLAP,List.of(RedisKeys.seenItems(user)),ids.stream().map(Object::toString).toArray());
            return result==null?Optional.empty():Optional.of(result==1);
        } catch(RuntimeException unavailable) { return Optional.empty(); }
    }
}
