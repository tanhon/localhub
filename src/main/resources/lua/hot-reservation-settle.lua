-- 日志位置较早的结果仍可结算预占，但不能覆盖较新的余量快照。
-- 受理状态必须一致才能同步
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1]
  then return 0
end

for i=1,#KEYS
do if redis.call('EXISTS', KEYS[i]) == 0
        then return 0
     end
end

local resultOffset = tonumber(ARGV[3])
local balanceSnapshotOffset = tonumber(redis.call('HGET', KEYS[1], 'balanceSnapshotOffset'))

-- 从数据库中同步余量和候补人数
if resultOffset > balanceSnapshotOffset
then redis.call('HSET', KEYS[1],
          'balanceSnapshotOffset', ARGV[3],
          'dbRemaining', ARGV[4],
          'waiting', ARGV[5]
  )
end

-- 申请结算，根据命令类型选择处理预占名额
local commandKey = 'cmd:' .. ARGV[2]
local raw = redis.call('HGET', KEYS[2], commandKey)
if redis.call('ZREM', KEYS[5], ARGV[2]) == 1 then
  if raw and raw ~= 'SETTLED' then
    local command = cjson.decode(raw)
    if command.type == 'RESERVE' then redis.call('HINCRBY', KEYS[1], 'pendingCount', -1) end
      -- 删除用户与该申请的映射关系
    if redis.call('HGET', KEYS[3], command.userId) == ARGV[2] then redis.call('HDEL', KEYS[3], command.userId) end
  end
end

-- 删除该申请的待发布确认
redis.call('ZREM', KEYS[4], ARGV[2])
redis.call('HDEL', KEYS[2], 'publish-retry:' .. ARGV[2], 'accepted:' .. ARGV[2], 'done:' .. ARGV[2])
if raw and raw ~= 'SETTLED' then redis.call('HSET', KEYS[2], commandKey, 'SETTLED') end

return 1
