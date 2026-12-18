-- Reads alpha, beta, ema_latency_ms and last_updated_epoch_ms of every key in one round trip.
-- Returns a flat list of 4 values per key; a missing field is returned as '' (the caller applies defaults).
local out = {}
for i = 1, #KEYS do
  local f = redis.call('HMGET', KEYS[i], 'alpha', 'beta', 'ema_latency_ms', 'last_updated_epoch_ms')
  for j = 1, 4 do
    out[#out + 1] = f[j] or ''
  end
end
return out
