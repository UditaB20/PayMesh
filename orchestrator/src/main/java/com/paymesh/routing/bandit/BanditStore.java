package com.paymesh.routing.bandit;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditMath.Posterior;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis-backed bandit state. Every write is one Lua script, so each observation (and each recovery-hook
 * softening) is atomic. Key layout (ADR 003):
 * <ul>
 *   <li>{@code bandit:ctx:{bin}:{currency}:{psp}}: discounted contextual posterior</li>
 *   <li>{@code bandit:global:{psp}}: discounted PSP-wide posterior</li>
 *   <li>{@code bandit:vanilla:{psp}}: un-decayed, non-contextual baseline posterior</li>
 *   <li>{@code bandit:bins:{psp}}: the {@code {bin}:{currency}} contexts seen for the PSP</li>
 *   <li>{@code bandit:seen:{attemptId}}: dedup marker for telemetry redeliveries</li>
 * </ul>
 */
@Component
public class BanditStore {

    public static final String PREFIX = "bandit:";

    private static final RedisScript<String> UPDATE = script("redis/bandit-update.lua", String.class);
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static final RedisScript<List<String>> READ = (RedisScript) script("redis/bandit-read.lua", List.class);
    private static final RedisScript<Long> SOFTEN = script("redis/bandit-soften.lua", Long.class);

    private final StringRedisTemplate redis;
    private final BanditProperties props;
    private final Clock clock;

    public BanditStore(StringRedisTemplate redis, BanditProperties props, Clock clock) {
        this.redis = redis;
        this.props = props;
        this.clock = clock;
    }

    public static String ctxKey(String cardBin, String currency, PspId psp) {
        return PREFIX + "ctx:" + cardBin + ":" + currency + ":" + psp;
    }

    public static String globalKey(PspId psp) {
        return PREFIX + "global:" + psp;
    }

    public static String vanillaKey(PspId psp) {
        return PREFIX + "vanilla:" + psp;
    }

    public static String binsKey(PspId psp) {
        return PREFIX + "bins:" + psp;
    }

    public static String seenKey(String attemptId) {
        return PREFIX + "seen:" + attemptId;
    }

    public enum UpdateResult { UPDATED, IGNORED, DUPLICATE }

    /** Applies one attempt outcome to the contextual, global and vanilla posteriors (idempotent by attempt id). */
    public UpdateResult record(String attemptId, PspId psp, String cardBin, String currency, OutcomeCategory outcome,
                               long latencyMs) {
        return record(attemptId, psp, cardBin, currency, outcome, latencyMs, clock.millis());
    }

    public UpdateResult record(String attemptId, PspId psp, String cardBin, String currency, OutcomeCategory outcome,
                        long latencyMs, long nowMs) {
        String result = redis.execute(UPDATE,
                List.of(ctxKey(cardBin, currency, psp), globalKey(psp), vanillaKey(psp), binsKey(psp), seenKey(attemptId)),
                outcome.name(), Long.toString(latencyMs), Long.toString(nowMs), Double.toString(props.decayBase()),
                Long.toString(props.decayInterval().toMillis()), Long.toString(props.dedupTtl().toSeconds()),
                cardBin + ":" + currency);
        return UpdateResult.valueOf(result);
    }

    /** Contextual, global and vanilla state of each PSP, read in a single round trip. */
    public Map<PspId, PspState> read(String cardBin, String currency, Collection<PspId> psps) {
        List<PspId> order = List.copyOf(psps);
        List<String> keys = new ArrayList<>(order.size() * 3);
        for (PspId psp : order) {
            keys.add(ctxKey(cardBin, currency, psp));
            keys.add(globalKey(psp));
            keys.add(vanillaKey(psp));
        }
        List<String> values = redis.execute(READ, keys);
        Map<PspId, PspState> out = new LinkedHashMap<>();
        for (int i = 0; i < order.size(); i++) {
            int base = i * 12;
            out.put(order.get(i), new PspState(stats(values, base), stats(values, base + 4), stats(values, base + 8)));
        }
        return out;
    }

    /** Recovery hook: {@code beta = max(1, beta * softenFactor)} on the PSP's global and active contextual keys. */
    public long soften(PspId psp) {
        Long n = redis.execute(SOFTEN, List.of(globalKey(psp), binsKey(psp)), Double.toString(props.softenFactor()),
                psp.name());
        return n == null ? 0 : n;
    }

    /** Deletes every {@code bandit:*} key. Returns the number of keys removed. */
    public long reset() {
        List<String> keys = scan();
        if (keys.isEmpty()) {
            return 0;
        }
        Long deleted = redis.delete(keys);
        return deleted == null ? 0 : deleted;
    }

    /** Every posterior hash and active-BIN set, for {@code GET /v1/admin/bandit-state}. */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new TreeMap<>();
        for (String key : scan()) {
            if (key.startsWith(PREFIX + "seen:")) {
                continue;
            }
            if (key.startsWith(PREFIX + "bins:")) {
                out.put(key, Map.of("members", List.copyOf(new TreeSet<>(redis.opsForSet().members(key)))));
            } else {
                Map<Object, Object> hash = redis.opsForHash().entries(key);
                Map<String, Double> fields = new TreeMap<>();
                hash.forEach((k, v) -> fields.put(k.toString(), Double.parseDouble(v.toString())));
                out.put(key, fields);
            }
        }
        return out;
    }

    private List<String> scan() {
        List<String> keys = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(500).build())) {
            cursor.forEachRemaining(keys::add);
        }
        return keys;
    }

    private static Stats stats(List<String> values, int at) {
        return new Stats(
                new Posterior(parse(values.get(at), BanditMath.INITIAL_ALPHA), parse(values.get(at + 1), BanditMath.INITIAL_BETA)),
                parse(values.get(at + 2), BanditMath.INITIAL_EMA_LATENCY_MS),
                (long) parse(values.get(at + 3), -1));
    }

    private static double parse(String v, double fallback) {
        return v == null || v.isEmpty() ? fallback : Double.parseDouble(v);
    }

    private static <T> RedisScript<T> script(String path, Class<T> type) {
        DefaultRedisScript<T> s = new DefaultRedisScript<>();
        s.setLocation(new ClassPathResource(path));
        s.setResultType(type);
        return s;
    }

    /** @param lastUpdatedMs epoch ms of the last observation, or -1 if the key has never been written */
    public record Stats(Posterior posterior, double emaLatencyMs, long lastUpdatedMs) {
    }

    public record PspState(Stats ctx, Stats global, Stats vanilla) {
    }
}
