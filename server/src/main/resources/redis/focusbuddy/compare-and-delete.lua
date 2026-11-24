local key = KEYS[1]
local owner = ARGV[1]
if not owner or owner == '' or redis.call('GET', key) ~= owner or redis.call('PTTL', key) <= 0 then
    return 0
end
return redis.call('DEL', key)
