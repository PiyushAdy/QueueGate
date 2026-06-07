local user = ARGV[1]
local prior = redis.call('HGET', KEYS[2], user)
if prior and ARGV[3] ~= '' and prior == ARGV[3] then
    redis.call('HDEL', KEYS[2], user)
    redis.call('ZREM', KEYS[1], user)
    redis.call('ZREM', KEYS[3], user)
    redis.call('HDEL', KEYS[4], user)
    prior = false
end
if not prior then
    local order = redis.call('INCR', KEYS[5])
    redis.call('HSET', KEYS[2], user, ARGV[2])
    redis.call('ZADD', KEYS[1], order, user)
end
local rank = redis.call('ZRANK', KEYS[1], user)
return rank + 1
