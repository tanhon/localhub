-- 原子登记时间、预占和待发送申请。用户、业务ID用字符串保存，避免 Lua 浮点数丢失 BIGINT 精度。
-- 检查五个键是否存在
for i=1,#KEYS
do if redis.call('EXISTS', KEYS[i]) == 0
    then return 'UNAVAILABLE'
  end
end

if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[10] then return 'GENERATION_CHANGED' end

-- 同一申请号重试时去重
local old = redis.call('HGET', KEYS[2], 'cmd:' .. ARGV[1])
if old == 'SETTLED' then return old end
if old then return 'EXISTING:' .. old end

-- 检查是否不允许新请求或场次状态不是READY
if ARGV[8] ~= '1' or redis.call('HGET', KEYS[1], 'phase') ~= 'READY'
  then return 'UNAVAILABLE'
end

-- 得到当前时间，毫秒为单位
-- time[1]是秒数，time[2]是微秒数
local time = redis.call('TIME')
local now = tonumber(time[1])*1000 + math.floor(tonumber(time[2])/1000)

-- 检查是否在合法时间内
if ARGV[3] ~= 'LEAVE_WAITLIST' and
   (now < tonumber(redis.call('HGET', KEYS[1], 'bookingStart')) or
   now >= tonumber(redis.call('HGET', KEYS[1], 'bookingEnd')) or
   now >= tonumber(redis.call('HGET', KEYS[1], 'startTime')))
    then return 'CLOSED'
end

-- 检查申请数量是否超出限制
if redis.call('ZCARD', KEYS[5]) - 1 >= tonumber(ARGV[7])
    then return 'BUSY'
end

-- 用户是否已有未结算的预约或入候补
if ARGV[3] == 'RESERVE' or ARGV[3] == 'JOIN_WAITLIST'
then if redis.call('HEXISTS', KEYS[3], ARGV[2]) == 1
    then return 'USER_PENDING'
  end
end

-- 直接预约是否还有剩余名额
if ARGV[3] == 'RESERVE' then
    -- 已有候补队列
  if tonumber(redis.call('HGET', KEYS[1], 'waiting')) > 0
  then return 'WAITLIST_FIRST'
  end
    -- 预占名额已超出剩余名额
  if tonumber(redis.call('HGET', KEYS[1], 'dbRemaining')) <= tonumber(redis.call('HGET', KEYS[1], 'pendingCount'))
  then return 'FULL'
  end
    -- 正常预占
  redis.call('HINCRBY', KEYS[1], 'pendingCount', 1)
end

-- 序列化为命令JSON，之后由业务类反序列化为HotCommand
local command = cjson.encode({sessionId=ARGV[5],
                              requestId=ARGV[1],
                              userId=ARGV[2],
                              authVersion=ARGV[9],
                              type=ARGV[3],
                              targetId=ARGV[4] ~= '' and ARGV[4] or cjson.null,
                              generation=redis.call('HGET', KEYS[1], 'generation'),
                              admittedAt=now,
                              publishBefore=now+tonumber(ARGV[6])
})

-- 以下都是将信息写入到对应键
redis.call('HSET', KEYS[2], 'cmd:' .. ARGV[1], command)

if ARGV[3] == 'RESERVE' or ARGV[3] == 'JOIN_WAITLIST'
    then redis.call('HSET', KEYS[3], ARGV[2], ARGV[1])
end

redis.call('ZADD', KEYS[4], now + tonumber(ARGV[11]), ARGV[1])

redis.call('ZADD', KEYS[5], now, ARGV[1])

return 'NEW:' .. command
