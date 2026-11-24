-- TIME comes from the same master connection that issues this EVAL.
local now = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local sendWindow = tonumber(ARGV[3])
local limit = tonumber(ARGV[4])
local attempt = ARGV[5]
if not now or now < 1 or not window or window < 1 or not sendWindow or sendWindow < 1
        or not limit or limit < 1 or not attempt or attempt == '' then
    return {-1, 0}
end

local key = KEYS[1]
local existing = redis.call('ZSCORE', key, attempt)
redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
if existing then
    local remaining = math.floor(tonumber(existing) - now)
    if remaining <= 0 then
        return {2, 0}
    end
    -- An out-of-order TIME sample cannot extend the original window.
    return {3, math.min(sendWindow, remaining)}
end
if redis.call('ZCARD', key) >= limit then
    return {0, 0}
end

redis.call('ZADD', key, now + sendWindow, attempt)
local expiry = math.floor(window + sendWindow)
if expiry > redis.call('PTTL', key) then
    redis.call('PEXPIRE', key, expiry)
end
return {1, sendWindow}
