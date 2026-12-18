-- Breaker recovery hook (HALF_OPEN -> CLOSED): beta = max(1, beta * factor) on the PSP's global key and
-- on every contextual key listed in its active-BIN set, atomically. Keys that do not exist are skipped.
-- The contextual key names come from the set, so they are built here rather than passed in KEYS
-- (fine on a standalone Redis; a cluster would need hash tags).
-- KEYS: 1 global hash, 2 active-BIN set
-- ARGV: 1 factor, 2 PSP id
-- Returns the number of hashes softened.
local factor = tonumber(ARGV[1])
local softened = 0

local function soften(key)
  local beta = redis.call('HGET', key, 'beta')
  if beta then
    redis.call('HSET', key, 'beta', string.format('%.17g', math.max(1.0, tonumber(beta) * factor)))
    softened = softened + 1
  end
end

soften(KEYS[1])
for _, member in ipairs(redis.call('SMEMBERS', KEYS[2])) do
  soften('bandit:ctx:' .. member .. ':' .. ARGV[2])
end
return softened
