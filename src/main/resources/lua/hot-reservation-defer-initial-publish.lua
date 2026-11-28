-- 首次发布失败只能提前尚未被补发领取的成员。
local id = ARGV[2]
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1]
        or redis.call('HEXISTS', KEYS[2], 'publish-retry:' .. id) == 1 then
    return 0
end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
return redis.call('ZADD', KEYS[4], 'XX', 'LT', 'CH', now + 250, id)
