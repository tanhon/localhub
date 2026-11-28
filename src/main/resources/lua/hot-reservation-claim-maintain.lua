-- 所有实例共享同一个场次的秒桶。暂停或切代后，旧 tick 不能再领取。
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1]
        or redis.call('HGET', KEYS[1], 'phase') ~= 'READY' then
    return {}
end

local bucket = tonumber(redis.call('TIME')[1])
local last = tonumber(redis.call('HGET', KEYS[1], 'lastMaintainSec'))
if last and last >= bucket then return {} end

redis.call('HSET', KEYS[1], 'lastMaintainSec', bucket)
return {1, bucket}
