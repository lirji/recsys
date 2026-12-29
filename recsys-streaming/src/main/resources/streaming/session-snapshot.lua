-- 当前事件为完整的授权会话快照。时间取 Redis，关闭代只留删除标记至硬截止。
local key=KEYS[1]
local clock=redis.call('TIME')
local now=tonumber(clock[1])*1000+math.floor(tonumber(clock[2])/1000)
local generation=tonumber(ARGV[1])
local deadline=tonumber(ARGV[2])
local hard=tonumber(ARGV[3])
local closed=ARGV[4]=='CLOSED'
if hard<=now then return 0 end
if hard>now+1800000+5000 or deadline>hard then return -1 end
local previous=tonumber(redis.call('HGET',key,'generation') or '0')
if previous>generation then return 0 end
if previous==generation then
    if redis.call('HGET',key,'digest')==ARGV[5] then return 0 end
    return -1
end
if redis.call('HGET',key,'state')=='CLOSED' then return -1 end
if not closed and deadline<=now then return 0 end
redis.call('HSET',key,'generation',ARGV[1],'digest',ARGV[5],'state',ARGV[4])
if closed then
    redis.call('HDEL',key,'snapshot')
    redis.call('PEXPIREAT',key,hard)
else
    redis.call('HSET',key,'snapshot',ARGV[6])
    redis.call('PEXPIREAT',key,deadline)
end
return 1
