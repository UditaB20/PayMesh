# PayMesh k6 suite (`grafana/k6:2.4.0`)

Both scripts run against the Compose stack (`docker compose -f infra/docker-compose.yml up -d --build`).

| Script | What it measures |
|---|---|
| `brownout-comparison.js` | 3 stages of `STAGE_DURATION` (default 2m) at `RATE` payments/s (default 30). Traffic is 60% BIN 411111 and 40% BIN 424242, with 2% hard declines on every PSP. **Stage 2** browns out PSP_A for BIN 411111 only (55% soft declines, 1900ms). **Stage 3** heals PSP_A. Reports approval rate, first-attempt success and first-attempt PSP share per stage and BIN, plus p95/p99 |
| `contention-idempotency.js` | 50 VUs race 5 fresh Idempotency-Keys, then replay them for 20s. Every replay must return the same paymentId, and the PSPs must see exactly 5 authorize calls. Then steady load at `RATE` (default 100/s) for `DURATION` (default 2m) measures sustained TPS and p95/p99, with zero 5xx allowed |
| `run-comparison.sh` | Runs `brownout-comparison.js` once per strategy (`STATIC`, `VANILLA_TS`, `DISCOUNTED_CTX_TS`). Before each run it resets the chaos profiles, the Redis bandit state and the breakers, then prints a comparison table |

```bash
./load-tests/run-comparison.sh                                # 3 x 6 minutes, k6 in Docker
STAGE_DURATION=20s RATE=20 ./load-tests/run-comparison.sh     # quick look
K6=k6 ./load-tests/run-comparison.sh                          # use a local k6 binary instead

docker run --rm --add-host=host.docker.internal:host-gateway -v "$PWD/load-tests:/scripts" -w /scripts \
  grafana/k6:2.4.0 run -e BASE_URL=http://host.docker.internal:8080 -e PSP_URL=http://host.docker.internal:8081 \
  contention-idempotency.js
```

Results are written to `load-tests/results/` (git-ignored). Watch the runs live in Grafana at
http://localhost:3000.
