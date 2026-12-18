-- Atomic bandit observation for one attempt outcome (ADR 003). Mirrors com.paymesh.routing.bandit.BanditMath.
-- KEYS: 1 ctx hash, 2 global hash, 3 vanilla hash, 4 active-BIN set of the PSP, 5 dedup marker
-- ARGV: 1 outcome category, 2 latency ms (negative: unknown, EMA left as is), 3 now epoch ms, 4 decay base, 5 decay interval ms,
--       6 dedup TTL seconds, 7 BIN-set member ("{bin}:{currency}")
-- Returns 'DUPLICATE', 'IGNORED' or 'UPDATED'.

if not redis.call('SET', KEYS[5], '1', 'NX', 'EX', tonumber(ARGV[6])) then
  return 'DUPLICATE'
end

local outcome = ARGV[1]
-- Hard declines are the cardholder's problem, not the PSP's: no update at all, latency included.
if outcome == 'HARD_DECLINE' then
  return 'IGNORED'
end

local reward
if outcome == 'SUCCEEDED' then
  reward = 1
elseif outcome == 'RETRYABLE_FAILURE' or outcome == 'AMBIGUOUS_TIMEOUT' then
  reward = 0
else
  return redis.error_reply('unknown outcome ' .. tostring(outcome))
end

local latency = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local base = tonumber(ARGV[4])
local interval = tonumber(ARGV[5])

local function num(v, default)
  local n = tonumber(v)
  if n == nil then return default end
  return n
end

local function fmt(v)
  return string.format('%.17g', v)
end

local function discounted(key)
  local f = redis.call('HMGET', key, 'alpha', 'beta', 'ema_latency_ms', 'last_updated_epoch_ms')
  local alpha = num(f[1], 2.0)
  local beta = num(f[2], 1.0)
  local ema = num(f[3], 150.0)
  local last = num(f[4], now)
  local dt = math.max(0, (now - last) / interval)
  local decay = base ^ dt
  alpha = math.max(1.0, alpha * decay) + reward
  beta = math.max(1.0, beta * decay) + (1 - reward)
  if latency >= 0 then ema = 0.2 * latency + 0.8 * ema end
  redis.call('HSET', key, 'alpha', fmt(alpha), 'beta', fmt(beta), 'ema_latency_ms', fmt(ema),
    'last_updated_epoch_ms', fmt(now))
end

discounted(KEYS[1])
discounted(KEYS[2])

-- Vanilla baseline: plain Beta-Bernoulli accumulation, no decay, no BIN split.
local v = redis.call('HMGET', KEYS[3], 'alpha', 'beta', 'ema_latency_ms')
local valpha = num(v[1], 2.0) + reward
local vbeta = num(v[2], 1.0) + (1 - reward)
local vema = num(v[3], 150.0)
if latency >= 0 then vema = 0.2 * latency + 0.8 * vema end
redis.call('HSET', KEYS[3], 'alpha', fmt(valpha), 'beta', fmt(vbeta), 'ema_latency_ms', fmt(vema),
  'last_updated_epoch_ms', fmt(now))

redis.call('SADD', KEYS[4], ARGV[7])
return 'UPDATED'
