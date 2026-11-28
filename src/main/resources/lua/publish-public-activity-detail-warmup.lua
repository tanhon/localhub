-- ARGV 依次为租约令牌、刷新阈值、详情 JSON 和缓存毫秒数
if redis.call('GET', KEYS[2]) ~= ARGV[1] then
    return 0
end

-- 请求线程可能已经完成回填，保留它写入的缓存和 TTL
if redis.call('PTTL', KEYS[1]) <= tonumber(ARGV[2]) then
    redis.call('SET', KEYS[1], ARGV[3], 'PX', ARGV[4])
end

redis.call('DEL', KEYS[2])
return 1
