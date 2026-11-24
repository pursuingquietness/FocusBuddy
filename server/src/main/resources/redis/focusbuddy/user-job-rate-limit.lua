local key = KEYS[1]
local rawNow = ARGV[1]
local rawWindow = ARGV[2]
local rawLimit = ARGV[3]
local jobId = ARGV[4]

if not rawNow or not string.match(rawNow, '^%d+$')
    or not rawWindow or not string.match(rawWindow, '^%d+$')
    or not rawLimit or not string.match(rawLimit, '^%d+$')
    or not jobId or jobId == '' or #jobId > 64 then
    return { -1, 0 }
end

local nowMs = tonumber(rawNow)
local windowMs = tonumber(rawWindow)
local limit = tonumber(rawLimit)
if not nowMs or nowMs <= 0 or not windowMs or windowMs < 1000 or windowMs > 300000
    or not limit or limit < 1 or limit > 100 then
    return { -1, 0 }
end

-- Closed upper bound (nowMs - windowMs): entries that have aged a full windowMs slide out immediately.
local cutoff = nowMs - windowMs
redis.call('ZREMRANGEBYSCORE', key, '-inf', cutoff)

if redis.call('ZSCORE', key, jobId) then
    local count = redis.call('ZCARD', key)
    local pttl = redis.call('PTTL', key)
    if pttl < 0 or pttl > windowMs then
        redis.call('PEXPIRE', key, windowMs)
    end
    return { 1, count }
end

local count = redis.call('ZCARD', key)
if count >= limit then
    -- Only repair missing or out-of-bounds TTL; never extend a valid window on rejected bursts.
    local pttl = redis.call('PTTL', key)
    if pttl < 0 or pttl > windowMs then
        redis.call('PEXPIRE', key, windowMs)
    end
    return { 0, count }
end

redis.call('ZADD', key, nowMs, jobId)
redis.call('PEXPIRE', key, windowMs)
return { 1, count + 1 }
