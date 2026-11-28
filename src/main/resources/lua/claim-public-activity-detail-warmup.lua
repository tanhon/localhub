-- KEYS[1] 为版本化详情键，KEYS[2] 为同槽租约键
-- ARGV 依次为刷新阈值、租约令牌和租约毫秒数
if redis.call('PTTL', KEYS[1]) > tonumber(ARGV[1]) then
    return 0
end

if redis.call('SET', KEYS[2], ARGV[2], 'NX', 'PX', ARGV[3]) then
    return 1
end

return 0
