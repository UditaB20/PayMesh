package com.paymesh.m3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.bandit.BanditStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate M3-2. Both bandits start from the same strong, healthy PSP_A history (500 observations per BIN) (written straight into Redis
 * through the same Lua script the telemetry consumer uses), then PSP_A browns out for BIN 411111 only:
 * 55% soft declines and 1900ms latency, while BIN 424242 stays healthy on PSP_A. Traffic is 60% 411111 /
 * 40% 424242, sent in rounds of 10 in parallel; the bandits learn only from real telemetry via Debezium.
 */
class BanditBrownoutRecoveryIT extends M3IntegrationSupport {

    static final int ROUNDS = 25;      // 250 payments, 150 of them BIN 411111
    static final int WINDOW = 20;      // rolling window of BIN 411111 first attempts
    static final double SHIFTED = 0.25;
    static final java.time.Duration RECOVERY_BUDGET = java.time.Duration.ofSeconds(60);
    /** Healthy is not perfect: real PSPs soft-decline a few percent of authorizations. */
    static final Map<String, Object> HEALTHY = Map.of("baseLatencyMs", 20, "softDeclineRate", 0.03);

    record Run(List<String> bin411First, List<String> bin424First, int shiftedAfter, String diagnostics) {
    }

    /** Breaker transitions and their time since the current run started, for failure messages. */
    private final List<String> transitions = java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile long runStartedNanos;

    @Test
    @DisplayName("Gate M3-2: DISCOUNTED_CTX_TS moves BIN 411111 off a browned-out PSP_A far faster than VANILLA_TS, keeps 424242 on PSP_A, and recovers")
    void discountedContextualBeatsVanillaOnABinBrownout() throws Exception {
        for (PspId psp : PspId.values()) {
            breakers.breaker(psp).getEventPublisher().onStateTransition(e -> transitions.add(String.format("%.1fs %s %s",
                    (System.nanoTime() - runStartedNanos) / 1e9, psp, e.getStateTransition())));
        }
        Run vanilla = brownout("VANILLA_TS");
        Run discounted = brownout("DISCOUNTED_CTX_TS");

        double discounted424OnA = share(discounted.bin424First().subList(discounted.bin424First().size() / 2,
                discounted.bin424First().size()), "PSP_A");
        System.out.printf("Gate M3-2: BIN 411111 moved off PSP_A after %s payments (VANILLA_TS) vs %d (DISCOUNTED_CTX_TS); "
                        + "424242 on PSP_A in the 2nd half: vanilla %.0f%%, discounted %.0f%%%n",
                vanilla.shiftedAfter() < 0 ? "never (>" + vanilla.bin411First().size() + ")" : vanilla.shiftedAfter(),
                discounted.shiftedAfter(), 100 * share(vanilla.bin424First().subList(vanilla.bin424First().size() / 2,
                        vanilla.bin424First().size()), "PSP_A"), 100 * discounted424OnA);

        assertThat(discounted.shiftedAfter()).as("discounted shift point (%s)", discounted.diagnostics()).isBetween(0, 60);
        if (vanilla.shiftedAfter() >= 0) {
            assertThat(discounted.shiftedAfter()).isLessThanOrEqualTo(vanilla.shiftedAfter() / 2);
        }
        assertThat(discounted424OnA).as("BIN 424242 share on PSP_A under DISCOUNTED_CTX_TS (%s)", discounted.diagnostics())
                .isGreaterThanOrEqualTo(0.70);

        // Recovery: PSP_A heals. Its bad BIN window fades (read-time decay) and the exploration floor feeds it fresh
        // successes, so PSP_A is back in the rotation for BIN 411111 instead of being starved.
        double brownedOutShare = share(discounted.bin411First().subList(discounted.bin411First().size() - 60,
                discounted.bin411First().size()), "PSP_A");
        chaos("PSP_A", HEALTHY);
        List<String> recovered = new ArrayList<>();
        long healedAt = System.nanoTime();
        double recoveredShare = 0;
        while (System.nanoTime() - healedAt < RECOVERY_BUDGET.toNanos()) {
            List<UUID> round = parallel(10, mixed());
            for (int i = 0; i < round.size(); i++) {
                if (i % 5 < 3) {
                    recovered.add(firstPsp(round.get(i)));
                }
            }
            if (recovered.size() >= 60) {
                recoveredShare = share(recovered.subList(recovered.size() - 60, recovered.size()), "PSP_A");
                if (recoveredShare >= 0.20) {
                    break;
                }
            }
            Thread.sleep(250); // ~25 payments/s: let time, not only traffic, pass
        }
        System.out.printf("Gate M3-2: BIN 411111 share on PSP_A: %.0f%% in the last 60 brownout payments, %.0f%% in the "
                + "last 60 after healing (%d payments, %.1fs = %.1f decay intervals)%n", 100 * brownedOutShare,
                100 * recoveredShare, recovered.size(), (System.nanoTime() - healedAt) / 1e9,
                (System.nanoTime() - healedAt) / 1e9 / 3);
        assertThat(recoveredShare).isGreaterThanOrEqualTo(0.20).isGreaterThan(2 * brownedOutShare);
    }

    private Run brownout(String strategy) throws Exception {
        awaitBanditQuiet(0); // late telemetry from the previous run must not land after the reset
        admin("POST", "/reset-routing-state", null);
        setStrategy(strategy);
        transitions.clear();
        runStartedNanos = System.nanoTime();
        for (String psp : PSPS) {
            chaos(psp, HEALTHY);
        }
        seed(PspId.PSP_A, 500, 2); // months of healthy history
        seed(PspId.PSP_B, 40, 2);
        seed(PspId.PSP_C, 40, 2);
        chaos("PSP_A", Map.of("baseLatencyMs", 20, "softDeclineRate", 0.03,
                "binOverrides", Map.of("411111", Map.of("softDeclineRate", 0.55, "baseLatencyMs", 1900))));

        List<String> first411 = new ArrayList<>();
        List<String> first424 = new ArrayList<>();
        int shiftedAfter = -1;
        for (int r = 0; r < ROUNDS; r++) {
            List<UUID> round = parallel(10, mixed());
            for (int i = 0; i < round.size(); i++) {
                String psp = firstPsp(round.get(i));
                if (i % 5 < 3) {
                    first411.add(psp);
                    if (shiftedAfter < 0 && first411.size() >= WINDOW && share(tail(first411), "PSP_A") < SHIFTED) {
                        shiftedAfter = first411.size();
                    }
                } else {
                    first424.add(psp);
                }
            }
        }
        System.out.printf("%s: 411111 first PSPs %s%n", strategy, String.join(",", first411.stream()
                .map(p -> p.substring(4)).toList()));
        System.out.printf("%s: 424242 first PSPs %s%n", strategy, String.join(",", first424.stream()
                .map(p -> p.substring(4)).toList()));
        System.out.printf("%s: PSP_A attempt outcomes by BIN %s%n", strategy, jdbc.sql("""
                SELECT p.card_bin || ':' || a.outcome_category AS k, count(*) AS n FROM payment_attempts a
                JOIN payments p ON p.id = a.payment_id
                WHERE a.psp_id = 'PSP_A' AND p.routing_strategy = :s AND p.created_at > now() - interval '90 seconds'
                GROUP BY 1 ORDER BY 1""").param("s", strategy).query().listOfRows());
        String diagnostics = String.format("%s run took %.1fs; 411111 first PSPs %s; 424242 first PSPs %s; "
                        + "breaker transitions %s; PSP_A 424242 ctx %s; PSP_A global %s; PSP_B 424242 ctx %s",
                strategy, (System.nanoTime() - runStartedNanos) / 1e9, compact(first411), compact(first424),
                List.copyOf(transitions), hash(BanditStore.ctxKey("424242", "INR", PspId.PSP_A)),
                hash(BanditStore.globalKey(PspId.PSP_A)), hash(BanditStore.ctxKey("424242", "INR", PspId.PSP_B)));
        return new Run(first411, first424, shiftedAfter, diagnostics);
    }

    private static String compact(List<String> psps) {
        return String.join("", psps.stream().map(p -> p.substring(4)).toList());
    }

    /** 10 payments: positions 0-2 and 5-7 are BIN 411111 (60%), the rest 424242. */
    private List<Callable<UUID>> mixed() {
        List<Callable<UUID>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String bin = i % 5 < 3 ? "411111" : "424242";
            calls.add(() -> pay(bin));
        }
        return calls;
    }

    private void seed(PspId psp, int successes, int failures) {
        long now = System.currentTimeMillis();
        for (String bin : new String[] {"411111", "424242"}) {
            for (int i = 0; i < successes; i++) {
                bandit.record(UUID.randomUUID().toString(), psp, bin, "INR", OutcomeCategory.SUCCEEDED, 25, now);
            }
            for (int i = 0; i < failures; i++) {
                bandit.record(UUID.randomUUID().toString(), psp, bin, "INR", OutcomeCategory.RETRYABLE_FAILURE, 25, now);
            }
        }
    }

    private static List<String> tail(List<String> l) {
        return l.subList(Math.max(0, l.size() - WINDOW), l.size());
    }

    private static double share(List<String> l, String psp) {
        return l.isEmpty() ? 0 : l.stream().filter(psp::equals).count() / (double) l.size();
    }
}
