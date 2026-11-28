-- KEYS 必须属于同一场次。只允许首次建立或在恢复屏障后切换到更新的代次。
local old = redis.call('HGET', KEYS[1], 'generation')

-- 代次已经是最新的
if old and tonumber(old) >= tonumber(ARGV[1])
then return 0
end

for i=1,#KEYS
do redis.call('DEL', KEYS[i])
end

redis.call('HSET', KEYS[1],
        'generation', ARGV[1],
        'phase', 'READY',
        'dbRemaining', ARGV[2],
        'waiting', ARGV[3],
        'pendingCount', 0,
        'bookingStart', ARGV[4],
        'bookingEnd', ARGV[5],
        'startTime', ARGV[6],
        'balanceSnapshotOffset', ARGV[7]
)

redis.call('HSET', KEYS[2], '_generation', ARGV[1])

redis.call('HSET', KEYS[3], '_generation', ARGV[1])

redis.call('ZADD', KEYS[4], 0, '_')

redis.call('ZADD', KEYS[5], 0, '_')

return 1
