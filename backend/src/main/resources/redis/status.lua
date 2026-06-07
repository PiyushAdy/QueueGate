local entry = redis.call('HGET', KEYS[2], ARGV[1])
if not entry then return {} end
local rank = redis.call('ZRANK', KEYS[1], ARGV[1])
if not rank then return {} end
return { entry, tostring(rank + 1) }
