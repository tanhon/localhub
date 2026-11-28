-- 消费可能早于发布确认；不能把终态改回处理中，也不能复活旧代次。
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1] then return 0 end

local command = redis.call('HGET', KEYS[2], 'cmd:' .. ARGV[2])
if not command or command == 'SETTLED' or not redis.call('ZSCORE', KEYS[4], ARGV[2]) then return 0 end

redis.call('HSET', KEYS[2], 'accepted:' .. ARGV[2], '1')

redis.call('ZREM', KEYS[4], ARGV[2])

redis.call('HDEL', KEYS[2], 'publish-retry:' .. ARGV[2])

return 1
