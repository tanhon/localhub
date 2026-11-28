-- KEYS 分别为同槽的快照键、租约键，ARGV 为租约令牌、快照 JSON（空串只释放租约）
if redis.call('GET', KEYS[2]) ~= ARGV[1] then
    return 0
end

-- 从取得租约开始计时，查库慢时不会延长旧数据的有效期
local ttl = redis.call('PTTL', KEYS[2])

if ttl > 0 and ARGV[2] ~= '' then
    redis.call('SET', KEYS[1], ARGV[2], 'PX', ttl)
end

redis.call('DEL', KEYS[2])
return 1
