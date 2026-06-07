local batch = tonumber(ARGV[1])
local freshBudget = tonumber(ARGV[2])
local lease = tonumber(ARGV[3])
local interval = tonumber(ARGV[4])
local token = ARGV[5]
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local expired = redis.call('ZRANGEBYSCORE', KEYS[3], '-inf', now, 'LIMIT', 0, batch)
local outstanding = redis.call('ZCARD', KEYS[3])
local remaining = math.min(batch - #expired, freshBudget, math.max(0, batch - outstanding))
local waiting = redis.call('ZCARD', KEYS[1])
if #expired == 0 and (remaining <= 0 or waiting <= outstanding) then return {} end
if not redis.call('SET', KEYS[6], token, 'PX', interval, 'NX') then return {} end

local result = {}
local function claim(user)
    local entry = redis.call('HGET', KEYS[2], user)
    if not entry then
        redis.call('ZREM', KEYS[1], user)
        redis.call('ZREM', KEYS[3], user)
        redis.call('HDEL', KEYS[4], user)
        return false
    end
    redis.call('ZADD', KEYS[3], now + lease, user)
    redis.call('HSET', KEYS[4], user, token)
    table.insert(result, user)
    table.insert(result, entry)
    return true
end

for _, user in ipairs(expired) do claim(user) end
if remaining > 0 then
    local head = redis.call('ZRANGE', KEYS[1], 0, outstanding + remaining - 1)
    for _, user in ipairs(head) do
        if remaining <= 0 then break end
        if not redis.call('ZSCORE', KEYS[3], user) and claim(user) then
            remaining = remaining - 1
        end
    end
end
return result
