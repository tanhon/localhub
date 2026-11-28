-- 只领取一个已到重试时间的申请。先更新分数，多实例就可以各自处理下一笔。
-- 确认维护任务正在操作当前代次的待发队列
-- ZSCORE：取有序集合中指定成员的分数值
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1]
        or redis.call('HGET', KEYS[2], '_generation') ~= ARGV[1]
        or not redis.call('ZSCORE', KEYS[4], '_') then
    return {}
end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
-- 从分数区间 (0, now] 中找一笔已经可以补发的申请。`(0` 排除了分数为 0 的占位成员 _
local due = redis.call('ZRANGEBYSCORE', KEYS[4], '(0', now, 'LIMIT', 0, 1)

-- 空列表表示没有到期成员，与成功领取使用相同的返回类型。
if #due == 0 then return {} end

local id = due[1]
local retryKey = 'publish-retry:' .. id
local attempt = redis.call('HINCRBY', KEYS[2], retryKey, 1)

-- 发布中的占用期限。实例退出时，其他实例在期限结束后可以再次领取。
redis.call('ZADD', KEYS[4], 'XX', now + tonumber(ARGV[2]), id)

local command = redis.call('HGET', KEYS[2], 'cmd:' .. id)
if not command then return {} end
return {command, attempt}
