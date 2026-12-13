-- Weighted sliding-window log, atomic in Redis (S27 velocity rules). Unlike the token bucket it can
-- count *distinct things* (cards) and *sums* (cash) over an exact rolling window, and it is
-- idempotent per member: recording the same member again never adds its weight twice.
-- KEYS[1] zset: member -> time last seen (ms)      KEYS[2] hash: member -> weight
-- (both keys share a {hash tag}, so a Redis Cluster keeps them in one slot)
-- ARGV[1] window ms, ARGV[2] limit (sum of weights), ARGV[3] now ms (the caller's clock),
-- ARGV[4] member, ARGV[5] weight (> 0)
-- Returns {allowed (0|1), retry_after_ms (-1 = can never fit), used weight after this call}
local window = tonumber(ARGV[1])
local limit = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local member = ARGV[4]
local weight = tonumber(ARGV[5])

-- drop what left the window: an entry exactly `window` old is out
local expired = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now - window)
for i = 1, #expired, 500 do
  redis.call('HDEL', KEYS[2], unpack(expired, i, math.min(i + 499, #expired)))
end
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)

local used = 0
for _, w in ipairs(redis.call('HVALS', KEYS[2])) do
  used = used + tonumber(w)
end

local allowed = 0
local retry = 0
if redis.call('ZSCORE', KEYS[1], member) then
  -- already counted (a retry, or the same card again): allowed, no extra weight; it stays in the
  -- window from its latest use (GT: a caller with a clock behind never moves it back)
  allowed = 1
  redis.call('ZADD', KEYS[1], 'GT', now, member)
elseif used + weight <= limit then
  allowed = 1
  redis.call('ZADD', KEYS[1], now, member)
  redis.call('HSET', KEYS[2], member, weight)
  used = used + weight
elseif weight > limit then
  retry = -1
else
  -- oldest first: when will enough weight have left the window for this one to fit?
  local need = used + weight - limit
  local entries = redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES')
  local freed = 0
  for i = 1, #entries, 2 do
    freed = freed + tonumber(redis.call('HGET', KEYS[2], entries[i]))
    if freed >= need then
      retry = math.max(1, tonumber(entries[i + 1]) + window - now)
      break
    end
  end
end
redis.call('PEXPIRE', KEYS[1], window + 1000)
redis.call('PEXPIRE', KEYS[2], window + 1000)
return {allowed, retry, used}
