-- 同时删除快照与当前租约，让失效前开始的回填失去发布资格。
return redis.call('DEL', KEYS[1], KEYS[2])
