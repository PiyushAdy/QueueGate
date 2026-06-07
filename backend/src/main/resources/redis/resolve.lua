local user = ARGV[1]
local entry = redis.call('HGET', KEYS[2], user)
if not entry or entry ~= ARGV[2] then return 0 end
if ARGV[3] ~= '' and redis.call('HGET', KEYS[4], user) ~= ARGV[3] then return 0 end
redis.call('ZREM', KEYS[3], user)
redis.call('HDEL', KEYS[4], user)
if ARGV[4] == 'remove' then
    redis.call('ZREM', KEYS[1], user)
    redis.call('HDEL', KEYS[2], user)
end
return 1
