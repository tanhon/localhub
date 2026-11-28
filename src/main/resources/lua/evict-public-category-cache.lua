-- KEYS[1] 是分类列表键，KEYS[2] 是版本键。
-- 推进版本并删键，拒绝变更前已经开始的查询回填。
redis.call('INCR', KEYS[2])
return redis.call('DEL', KEYS[1])
