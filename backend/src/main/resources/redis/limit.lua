local requests = redis.call('INCR', KEYS[1])
if requests == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
if requests > tonumber(ARGV[2]) then return redis.call('PTTL', KEYS[1]) end
return 0
