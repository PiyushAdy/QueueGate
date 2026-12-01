local user = ARGV[1]
if redis.call('ZSCORE', KEYS[3], user) then return -1 end
local removed = redis.call('ZREM', KEYS[1], user)
redis.call('HDEL', KEYS[2], user)
return removed
