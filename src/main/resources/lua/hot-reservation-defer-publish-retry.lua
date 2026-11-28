-- 只允许当前代次的最新领取者设置下一次重试时间。
local id = ARGV[2]
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1]
        or redis.call('HGET', KEYS[2], 'publish-retry:' .. id) ~= ARGV[3] then
    return 0
end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local backoff = 250 * 2 ^ math.min(tonumber(ARGV[3]) - 1, 4)
-- `XX` 禁止把已经确认或结算的申请重新放回队列。
return redis.call('ZADD', KEYS[4], 'XX', 'CH', now + backoff, id)
