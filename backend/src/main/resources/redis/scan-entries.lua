local entries = redis.call('ZRANGEBYSCORE', KEYS[1], '(' .. ARGV[1], '+inf', 'WITHSCORES', 'LIMIT', 0, ARGV[2])
local result = {}
for i = 1, #entries, 2 do
    table.insert(result, entries[i])
    table.insert(result, entries[i + 1])
    table.insert(result, redis.call('HGET', KEYS[2], entries[i]) or '')
end
return result
