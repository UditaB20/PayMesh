# ADR 003: Hierarchical discounted Thompson Sampling router and programmatic circuit breakers

**Status:** Accepted (Milestone 3)

## Context

Milestones 1 and 2 made each payment safe: failover only after a provable no-charge, async reconciliation, and
idempotent webhooks. Routing was still a fixed priority list (PSP_A, then PSP_B, then PSP_C). Real PSP
performance is neither static nor uniform:

- **It drifts.** An issuer-side brownout can take a PSP from 98% to 45% approvals in seconds, and then recover.
- **It is contextual.** The brownout often hits one card BIN range (one issuer, one BIN sponsor) while the same
  PSP stays perfect for every other BIN.
- **It is multi-objective.** A PSP that approves 1% more but answers in 1.9s instead of 30ms is not better for
  checkout conversion, and PSPs charge different fees.

The router must learn all of this from live traffic without adding work, locks or network round trips to the
checkout path beyond one Redis read.

## Decision 1: learn asynchronously from telemetry, store posteriors in Redis, update with Lua

The orchestrator already emits one `payment.attempt.telemetry` event per attempt outcome through the Debezium
outbox (ADR 002). `BanditTelemetryConsumer` (its own consumer group, `paymesh-bandit`) turns each event into one
`EVALSHA` of `bandit-update.lua`:

| Key | Content |
|---|---|
| `bandit:ctx:{bin}:{currency}:{psp}` | discounted contextual posterior: `alpha` (2.0), `beta` (1.0), `ema_latency_ms` (150), `last_updated_epoch_ms` |
| `bandit:global:{psp}` | discounted PSP-wide posterior, same fields |
| `bandit:vanilla:{psp}` | un-decayed, non-contextual posterior for the `VANILLA_TS` baseline |
| `bandit:bins:{psp}` | set of `{bin}:{currency}` contexts seen, for the recovery hook |
| `bandit:seen:{attemptId}` | dedup marker (`SET NX EX 86400`) |

- **The checkout thread never writes bandit state.** It reads it once, with one `bandit-read.lua` call for all
  candidate PSPs. Learning lags reality by the CDC pipeline (about a second), which is the price of keeping
  writes off the request path.
- **Lua makes each observation atomic.** Dedup, decay, reward and EMA for the contextual, global and vanilla
  keys happen in one script, so two consumer threads or a redelivery can never interleave a read-modify-write.
- **The first observation of an attempt wins.** An attempt can emit telemetry several times (synchronous
  outcome, webhook, reconciler, refund). The bandit scores what the router experienced: the first event with a
  final outcome. If a webhook settled the attempt before the synchronous response was classified, the outcome is
  derived from `attemptStatus` and the latency is left out. A timeout that later turns out captured still counts
  as a failure, because the customer waited 2s for it.
- **Redis is soft state.** Posteriors decay within minutes and rebuild from traffic, so Redis runs without
  persistence. If Redis is unreachable, the router falls back to the static order (`reason=fallback`). A Redis
  outage must not turn into a checkout outage.

## Decision 2: exclude hard declines from both the bandit and the breakers

A hard decline (stolen card, insufficient funds, do-not-honor) is the cardholder's issuer saying no. The PSP did
its job perfectly. If hard declines counted as failures, a merchant with a bad-card cohort would push traffic away
from whichever PSP served it. Worse, a card-testing attack would open the PSP's circuit breaker and take a healthy
PSP out of rotation for every customer.

`bandit-update.lua` returns `IGNORED` for `HARD_DECLINE` before touching `alpha`, `beta` or `ema_latency_ms`, and
`PspCircuitBreakers.record` never calls `onSuccess` or `onError` for one. Gate M3-1 sends 100 hard declines through
PSP_A and checks that both are true, byte for byte.

## Decision 3: discount the evidence, because vanilla Thompson Sampling assumes a stationary world

Textbook Beta-Bernoulli Thompson Sampling keeps every observation forever. After 1,000 successes, PSP_A's
posterior is `Beta(1002, 1)`. When PSP_A starts failing 55% of the time, it takes on the order of a hundred
failures before the posterior mean drops below a healthy competitor's. In the meantime real customers are
declined. When PSP_A recovers, the same inertia works in reverse. The more history a PSP has, the slower the
router reacts. That is exactly backwards for production routing.

`DISCOUNTED_CTX_TS` multiplies both parameters by `0.90^(dt / 10s)` (half-life about 65s) before adding each
reward, with a floor of `Beta(1,1)`, so that evidence older than a few minutes has little weight. The router also
applies the same decay **at read time** without writing it. Without that, a PSP that stopped getting traffic
*because* it was failing would be judged forever on its last bad window, since only new observations would refresh
it. With read-time decay, that window fades on its own, and the global prior and the exploration floor bring the
PSP back.

`VANILLA_TS` is kept as a live, switchable baseline (`bandit:vanilla:{psp}`, updated from the same telemetry
stream), so the comparison is apples to apples.

## Decision 4: shrink the per-BIN posterior towards the PSP-wide one

A posterior per PSP alone cannot see a brownout limited to one BIN. It would either punish PSP_A for every BIN
or, if most traffic is healthy, not react at all. A posterior per (BIN, currency, PSP) alone starts empty for
every new BIN and is noisy for rare ones.

The router blends them by evidence:

```
n_ctx     = max(0, (alpha_ctx - 1) + (beta_ctx - 1))
w         = min(1, n_ctx / 20)
alpha_eff = w * alpha_ctx + (1 - w) * alpha_global
beta_eff  = w * beta_ctx  + (1 - w) * beta_global
p         ~ Beta(alpha_eff, beta_eff)        (Marsaglia-Tsang Gamma sampling, injectable RNG)
```

A BIN with 20 or more recent observations is judged on its own record, and a new or quiet BIN borrows the PSP's
overall record. In Gate M3-2, BIN 411111 leaves PSP_A while BIN 424242 stays there (over 90% of its traffic).
`VANILLA_TS`, which has no BIN split, drags 424242 away with it.

## Decision 5: rank by utility, not by approval probability alone

```
U = p - 0.15 * min(1, ema_latency_ms / 3000) - 0.05 * fee_rate
```

- **Latency** is worth up to 0.15 of approval probability. A 1900ms brownout costs 0.095, so a PSP answering in
  30ms with 95% approvals beats one answering in 1.9s with 97%. The EMA (`0.2 * sample + 0.8 * ema`) reacts within
  a handful of calls, so latency moves traffic before the approval posterior has much evidence.
- **Fees** (PSP_A 1.8%, PSP_B 2.0%, PSP_C 2.2%) differ by at most 0.0002 of utility. This is deliberately only a
  tie-breaker between PSPs that are otherwise indistinguishable. A larger weight would trade approvals for
  basis points.

The latency EMA is blended with the same shrinkage weight `w` as the posterior.

## Decision 6: programmatic Resilience4j breakers for PSP-wide outages

There is one `CircuitBreaker` per PSP, built from a `CircuitBreakerRegistry` in code (`resilience4j-circuitbreaker`
2.4.0, with no Spring starter and no `@CircuitBreaker` AOP). The orchestrator records each classified outcome after
the IO phase, outside any transaction:

| Outcome | Breaker call |
|---|---|
| `SUCCEEDED` | `onSuccess(latency)`. Slow successes still count toward the slow-call rate |
| `RETRYABLE_FAILURE`, `AMBIGUOUS_TIMEOUT` | `onError(latency)` |
| `HARD_DECLINE` | ignored (Decision 2) |

Defaults: a count-based window of 20 calls, a minimum of 10, a 50% failure rate, and calls of 1500ms or more
counted as slow with a slow-call threshold of **80%**. An OPEN breaker waits 10s, then allows 5 half-open probes.
The router skips OPEN PSPs. If every candidate is OPEN, it uses the one with the lowest latency EMA rather than
failing the payment.

**Why 80% and not 50%.** In the brownout scenario, about 60% of PSP_A's calls (BIN 411111) take 1.9s. A 50%
slow-call threshold would open PSP_A's breaker for *every* BIN, and BIN 424242, which is perfectly healthy there,
would be pushed off too. Both mechanisms have a job, and they should not overlap:

- **The bandit** handles partial, contextual degradation.
- **The breaker** handles a PSP that is broken for everyone. Examples: 503s, timeouts, or more than 80% slow.

**HALF_OPEN probes go to the recovering PSP.** When a breaker is HALF_OPEN and grants a probe permit, the router
sends that call to it (`reason=explore`). The PSP's posterior still carries the failures that opened the breaker,
so the bandit alone would rarely pick it, and the breaker would never collect the probes it needs to close.
Permits that are acquired but not used, for example on an idempotent replay, are released.

## Decision 7: two mechanisms against recovery starvation

1. **The 3% exploration floor.** With probability 0.03, the router picks a random eligible, non-OPEN PSP. This
   keeps a trickle of fresh observations on every PSP, so its posterior can recover even if it never wins the
   utility comparison.
2. **The `HALF_OPEN -> CLOSED` hook.** `breaker.getEventPublisher().onStateTransition(...)` runs
   `bandit-soften.lua` on a virtual thread. The script sets `beta = max(1, beta * 0.5)` atomically on the PSP's
   global key and on every contextual key in `bandit:bins:{psp}`. Once the breaker has proven recovery, the
   bandit's memory of the outage is halved, so traffic ramps back instead of waiting for decay alone. Gate M3-3
   checks the math exactly, and checks that PSP_A gets traffic back after it closes.

## Results (Testcontainers gates, real Debezium + Redpanda + Redis)

| Gate | Measured |
|---|---|
| M3-1 hard-decline isolation | 100 hard declines → 100 `IGNORED`, Redis hashes unchanged, breaker CLOSED with 0 failed calls |
| M3-2 BIN brownout (5 runs) | BIN 411111 off PSP_A after **29–32** payments (`DISCOUNTED_CTX_TS`) vs **103 to never (>150)** (`VANILLA_TS`). BIN 424242 stays on PSP_A for **92–96%** of its traffic (vanilla: 18–40%). After healing, PSP_A's 411111 share goes from 0–5% to 20–25% |
| M3-3 breaker recovery | OPEN after 13 payments, 16 of 16 payments skip PSP_A while OPEN, PSP_A's global `beta` goes 14.6 → 6.8 (decay + halving: the HALF_OPEN probe successes are written through `bandit-update.lua`, which decays `beta` before adding 0, and the hook then halves it), and PSP_A wins 38 of the next 40 |

At production settings (k6, 30 payments/s, 2-minute stages, clean start), both bandits move BIN 411111 off PSP_A
during the brownout. Only `DISCOUNTED_CTX_TS` keeps BIN 424242 on PSP_A: 45.8% vs 0.6% in stage 2, and 50.3% vs
0% after recovery. Neither brings BIN 411111 back to PSP_A within the 2-minute recovery stage (0.8% vs 0%). See
the last consequence below and the README benchmarks.

The 424242 numbers differ between the gate (92–96% on PSP_A) and k6 (45.8%) because the starting state differs,
not because BIN 411111 leaks into 424242. Gate M3-2 pre-warms PSP_A with 500 successes per BIN, so PSP_A starts
far ahead. The k6 run starts cold with three PSPs that are equally healthy and whose fees differ by at most 0.0002
of utility, so Thompson Sampling splits healthy 424242 traffic across all three: about half on PSP_A, with the
rest on B and C. The comparison that matters is against `VANILLA_TS`, which drops 424242 on PSP_A to 0.6%.

The gates shrink the time scales so they run in seconds: a 3s decay unit instead of 10s (same formula and
factor), and a 2s open-state wait instead of 10s. The k6 suite in `load-tests/` runs the same comparison at
production settings against the Compose stack.

## Consequences

- **The strategy toggle lives in memory.** It is per instance and resets to `paymesh.routing.default-strategy`
  on restart. That is fine for a single orchestrator. A fleet would put it in Redis.
- **The admin endpoints are unauthenticated**, like the rest of the dev API. Put them behind the gateway's auth.
- **`bandit-soften.lua` builds contextual key names from a set member.** That is fine on a standalone Redis. Redis
  Cluster would need hash tags (`bandit:{psp}:...`) so that all of a PSP's keys share a slot.
- **The learning lag** is the CDC pipeline latency, about a second. During that second the router acts on
  slightly stale state, a deliberate trade for a checkout path that never writes to Redis.
- **Recovery to the cheapest PSP is slow when every PSP is perfect.** Measured: 0.8% of BIN 411111 on PSP_A after
  a 2-minute k6 recovery stage. The cause is an asymmetry in effective sample size, not the tightness of the
  posteriors as such.
  - *Busy arms accumulate far more pseudo-counts than idle ones.* A decay of 0.90 per 10s is 0.9895 per second, so
    an arm observed at rate r per second settles near `alpha ≈ r / 0.0105`. PSP_B and PSP_C each carry about
    9 req/s of BIN 411111 (60% of 30/s, split two ways), so `alpha ≈ 858`. Healed PSP_A only gets exploration
    traffic, about 0.18–0.27 req/s on 411111, so `alpha ≈ 17–26`. (Shrinkage towards PSP_A's global posterior
    helps only a little: `w = min(1, n_ctx / 20)` is already 0.8–1.0 at those counts.)
  - *The `beta >= 1` floor puts the same pseudo-failure on both.* With no failures at all, the busy arm is about
    `Beta(858, 1)` (mean 0.9988) and PSP_A about `Beta(17, 1)` (mean 0.944). That is a 5.5-point gap in the mean
    with zero observed failures. PSP_A wins only through sampling noise: `P(Beta(17,1) > 0.9988) = 1 - 0.9988^17 ≈ 2%`.
    These are steady-state estimates from the formulas, not separately measured.
  - *The latency EMA is not decayed at read time.* `ema_latency_ms` moves only on new observations
    (`0.2 * sample + 0.8 * ema`). After a 1900ms brownout, five 30ms exploration probes still leave it at about
    `30 + 1870 * 0.8^5 ≈ 643ms`, a utility penalty of about 0.03, on an arm that gets a probe every few seconds.
  - *Ranking by the posterior mean would make this worse, not better.* 0.944 < 0.9988 every time, so PSP_A would
    drop to 0% outside the exploration floor. Only the sampling variance lets it win at all.

  PSP_A stays in rotation through the 3% floor, and its share recovers as soon as the others show failures. The
  breaker hook helps only when the breaker actually opened. Levers that would fix the asymmetry itself:
  - cap the effective sample size, for example by rescaling `alpha` and `beta` so that `alpha + beta <= 50`, or by
    discounting per observation instead of per unit of time, so a busy arm cannot hold 50 times the pseudo-counts
    of an idle one;
  - decay `ema_latency_ms` towards its 150ms prior at read time, alongside `alpha` and `beta`;
  - or raise the fee weight so the basis-point fee savings exceed the small-sample uncertainty.
  None of these is applied in this milestone, so the benchmark reports the limitation as measured.
