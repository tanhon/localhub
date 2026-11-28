-- 空数组表示当前代次的待发布队列缺失，数量为零表示队列完整且已排空。
if redis.call('HGET', KEYS[1], 'generation') ~= ARGV[1]
        or redis.call('HGET', KEYS[2], '_generation') ~= ARGV[1]
        or not redis.call('ZSCORE', KEYS[4], '_') then
    return {}
end

-- 统计全部待发成员，去掉初始化的成员
local count = redis.call('ZCARD', KEYS[4]) - 1
-- 屏障只读取数量。管理查询还需要未结算队列的登记时间。
if ARGV[2] ~= '1' then return {count} end
if redis.call('ZSCORE', KEYS[4], '_') ~= '0' or redis.call('ZSCORE', KEYS[5], '_') ~= '0' then
    return {}
end
if count == 0 then return {0, 0} end

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
-- 和领取脚本使用同一分数区间，包含首次可以补发的申请。
local due = redis.call('ZCOUNT', KEYS[4], '(0', now)
local sampleLimit = 256
local oldestId, oldestAdmittedAt

if count <= sampleLimit then
    -- 待发申请少时逐笔读取原登记时间，已确认未结算的积压不会挡住定位。
    local pending = redis.call('ZRANGEBYSCORE', KEYS[4], '(0', '+inf', 'LIMIT', 0, sampleLimit)
    if #pending ~= count then return {} end
    for _, id in ipairs(pending) do
        local admittedAt = tonumber(redis.call('ZSCORE', KEYS[5], id))
        if not admittedAt or admittedAt <= 0 then return {count, due} end
        if not oldestAdmittedAt or admittedAt < oldestAdmittedAt then
            oldestId, oldestAdmittedAt = id, admittedAt
        end
    end
else
    -- 待发申请多时，只从登记时间最早的未结算申请中寻找仍然待发的一笔。
    local inflight = redis.call('ZRANGEBYSCORE', KEYS[5], '(0', '+inf', 'WITHSCORES', 'LIMIT', 0, sampleLimit)
    for i = 1, #inflight, 2 do
        if redis.call('ZSCORE', KEYS[4], inflight[i]) then
            oldestId, oldestAdmittedAt = inflight[i], tonumber(inflight[i + 1])
            break
        end
    end
end

if not oldestId or redis.call('HEXISTS', KEYS[2], 'cmd:' .. oldestId) == 0 then
    return {count, due}
end

local attempt = redis.call('HGET', KEYS[2], 'publish-retry:' .. oldestId) or '0'
return {count, due, math.max(0, now - oldestAdmittedAt), oldestId, attempt}
