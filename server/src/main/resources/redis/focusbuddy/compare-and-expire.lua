local key = KEYS[1]
local owner = ARGV[1]
local rawTtl = ARGV[2]
if not owner or owner == '' or not rawTtl or not string.match(rawTtl, '^%d+$') then
    return 0
end
local ttl = tonumber(rawTtl)
if not ttl or ttl < 1 or ttl > 60000 then
    return 0
end
if redis.call('GET', key) ~= owner or redis.call('PTTL', key) <= 0 then
    return 0
end
return redis.call('PEXPIRE', key, ttl)
