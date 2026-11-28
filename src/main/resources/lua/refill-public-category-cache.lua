-- KEYS[1] 是分类列表键，KEYS[2] 是版本键。
-- ARGV 依次为查库前的版本、列表 JSON、TTL 毫秒数。
-- ~= 表示不等于
local version = redis.call('GET', KEYS[2]) or '0'
if version ~= ARGV[1] then
    return 0
end

redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
return 1
