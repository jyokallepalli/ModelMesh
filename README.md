# ModelMesh

An LLM gateway in Java 21 / Spring Boot. Apps call one API; the gateway routes across
several model providers, fails over when one breaks, rate-limits clients, caches repeated
requests and reports metrics. Everything runs against built-in mock providers, so no API
key is needed.

## Status

- [x] Stage 1: one endpoint and a mock provider
- [x] Stage 2: timeouts and retries
- [x] Stage 3: routing across two providers
- [x] Stage 4: failover and circuit breaker
- [x] Stage 5: rate limiting and cache
- [x] Stage 6: metrics
- [x] Stage 7: load test and measured results

## Run

```
mvnw.cmd spring-boot:run
```

```
curl -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"hello\",\"clientId\":\"alice\"}"
```

Response:

```json
{"text":"[mock-a] echo: hello","provider":"mock-a","latencyMs":52,"attempts":1,"failovers":0,"cache":"miss"}
```

| Field | Meaning |
|---|---|
| `provider` | who answered |
| `attempts` | tries needed on that provider (0 for a cache hit) |
| `failovers` | providers passed over (failed, or circuit open) before this one answered |
| `cache` | `hit`, `miss`, `coalesced` or `bypass` (see Cache) |

Errors are JSON with an `error` code and a `message`:

| Status | `error` | When |
|---|---|---|
| 429 | `rate_limited` | client over its limit; `Retry-After` header and `retryAfterMs` say how long to wait |
| 502 | `provider_error` | every provider failed |
| 503 | `unavailable` | every provider's circuit is open |
| 504 | `gateway_timeout` | the last provider timed out |

## How a request flows

1. **Rate limit.** A token bucket per `clientId` (requests without one share `anonymous`).
2. **Cache.** An identical prompt seen recently is answered from memory, with no provider call.
3. **Coalescing.** If an identical prompt is already being answered, the request waits for that
   answer instead of calling a provider again.
4. **Routing.** The router orders the providers: the preferred one first (by strategy), then the
   rest from fastest to slowest.
5. **Failover.** Providers are tried in that order. Each has its own timeout, retries and circuit
   breaker. The request fails only if every provider fails.
6. The answer is cached and returned.

### Rate limiting

Token bucket per client: it holds up to `capacity` tokens and gains `refill-per-second` tokens
per second. Each request takes one, so a client can burst up to the capacity and then sustain
the refill rate. Cache hits count too, because the limit protects the gateway itself.
Limits are per gateway instance and `clientId` is self-declared, so this is traffic shaping,
not authentication.

### Cache

In-memory, least-recently-used eviction at `max-entries`, entries expire after `ttl-seconds`,
keyed by a SHA-256 hash of the prompt (surrounding whitespace ignored). Only successful answers
are stored. Send `Cache-Control: no-cache` to skip the lookup and fetch a fresh answer (the
fresh answer is stored). Identical prompts that arrive while one is in flight are coalesced into
a single provider call (`"cache":"coalesced"`), which stops a burst of the same prompt from
hitting the providers many times.

### Routing

| Strategy | Behaviour |
|---|---|
| `round-robin` (default) | alternates providers in name order |
| `lowest-cost` | always the cheapest provider |
| `lowest-latency` | the provider with the lowest EWMA of observed latency (weight 0.2); each provider is tried once before the fastest wins |

Set the default with `mesh.routing.strategy`. A single request can override it with the
header `X-Route-By: cost` or `X-Route-By: latency`.

### Timeouts and retries

Every provider call runs on a virtual thread with a per-attempt timeout. A failed or timed-out
attempt is retried with exponential backoff plus jitter:

    cap   = min(max-backoff, initial-backoff * 2^(retry-1))
    delay = cap/2 + random(0, cap/2)

### Circuit breaker (one per provider)

| State | Meaning |
|---|---|
| `CLOSED` | normal; consecutive failures are counted |
| `OPEN` | after `failure-threshold` consecutive failed attempts; calls are rejected instantly for `open-ms` |
| `HALF_OPEN` | after `open-ms`, one trial call is allowed; success closes the circuit, failure reopens it |

A provider that is down costs a few failed attempts once; after that requests skip it with no
waiting, and it rejoins automatically after it recovers.

## Metrics

Metrics are collected in memory (no extra dependency) and exposed three ways:

| Endpoint | What |
|---|---|
| `GET /metrics` | Prometheus text format, ready for Prometheus and Grafana to scrape |
| `GET /admin/metrics` | the same numbers as JSON, with p50, p95 and p99 worked out |
| `POST /admin/metrics/reset` | zero the counters (use between load-test runs) |

```
curl http://localhost:8080/admin/metrics
```

What is measured:

| Metric | Meaning |
|---|---|
| `mesh_requests_total{outcome,cache,provider}` | requests; `outcome` is `success`, `rate_limited`, `provider_error`, `timeout`, `circuit_open` or `error` |
| `mesh_request_duration_seconds` | histogram of end-to-end latency of successful requests |
| `mesh_failovers_total` / `mesh_retries_total` | providers passed over / extra attempts made |
| `mesh_provider_calls_total{provider,result}` | per provider: `success`, `failure` (retries used up) or `circuit_open` (rejected by the breaker) |
| `mesh_provider_duration_seconds{provider}` | histogram of successful provider calls |
| `mesh_circuit_state{provider}` | gauge: 0 closed, 1 half-open, 2 open |
| `mesh_provider_latency_ewma_ms{provider}` | the moving average the router uses |
| `mesh_cache_entries` | answers currently cached |

Latency percentiles come from a lock-free histogram (1 ms buckets up to 1 s, 10 ms buckets up
to 10 s), so they are accurate to 1 ms below a second and to 10 ms above. Latency covers
successful requests only; failures are counted in `mesh_requests_total`. The metrics endpoints
are not authenticated: for local demos and load tests.

## Load test and failure test

The load generator is a single Java file (`loadtest/LoadTest.java`), so there is nothing to install. It runs
closed-loop workers (each sends the next request when the last one finishes), uses a unique prompt per
request so the cache never helps, and a different `clientId` per worker. Start the gateway with the
`loadtest` profile, which lifts the per-client rate limit:

```
mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=loadtest
```

Steady load (throughput and p50/p95/p99):

```
java loadtest/LoadTest.java load --workers=32 --seconds=30 --out=loadtest/result-load.md
```

Failure test (same traffic, but `mock-a` is taken down for the middle third of the run and then restored):

```
java loadtest/LoadTest.java failure --workers=32 --seconds=30 --out=loadtest/result-failure.md
```

The failure test prints a success/failure count for every second, so you can see that requests keep
succeeding while the provider is down. Check the circuit breaker's view of it with `GET /admin/metrics`.

### Results

_Measured on my laptop. The mock providers sleep for 50 ms and 120 ms._

**Steady load** (32 workers, 30 s, round-robin across `mock-a` 50 ms and `mock-b` 120 ms):

| | |
|---|---|
| Requests | 10,158, all succeeded |
| Throughput | 339 req/s |
| Latency p50 / p95 / p99 | 121.8 / 135.5 / 139.9 ms |
| Max latency | 201.2 ms |

**Failure test** (same load; `mock-a` is set to a 100% failure rate from second 10 to second 20):

| | |
|---|---|
| Requests | 9,246, **0 failed** (100% success) |
| Requests that failed over | 1,273 |
| Latency p50 / p95 / p99 | 124.3 / 137.9 / 142.6 ms |
| Max latency | 283.6 ms |
| Throughput before / during / after the outage | about 338 / 250 / 340 req/s |

What this shows:

- Taking a provider down did not fail a single request. The circuit breaker opened after a few failed
  attempts, and from then on traffic that would have gone to `mock-a` was sent straight to `mock-b`.
- Throughput during the outage fell from about 338 to about 250 req/s. That is expected: all 32 workers
  were now waiting on the slower 120 ms provider (32 / 0.12 s is about 267 req/s at best). The gateway
  lost capacity, not correctness.
- The slowest request (283.6 ms) happened when the outage started, when requests still burned retries
  on `mock-a` before its circuit opened. After that, p99 stayed close to the steady-state value.
- When `mock-a` was restored, the breaker's trial request succeeded and traffic returned to both
  providers within a couple of seconds.

Caveats: the providers are mocks that sleep, the load generator and the gateway ran on the same laptop,
and the workers are closed-loop (they wait for each reply), so these numbers describe the gateway's
overhead and failure handling, not real model latency.

Raw output: [`loadtest/result-load.md`](loadtest/result-load.md) and
[`loadtest/result-failure.md`](loadtest/result-failure.md).

## Try it

Cache and rate limit:

```
curl -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"hello\",\"clientId\":\"alice\"}"
```

Run it twice: the second response says `"cache":"hit"`. Add `-H "Cache-Control: no-cache"` to get
`"cache":"bypass"`. Send more than 10 requests in a second with different prompts and the
extra ones return 429.

Failover:

```
curl -X POST "http://localhost:8080/admin/providers/mock-a/failure-rate?value=1.0"
```

`mock-a` is now "down". Requests keep succeeding, all answered by `mock-b`. The first few that
the router sends to `mock-a` are slower (they burn through retries until the circuit opens).
After that, any request that would have gone to `mock-a` is passed over at once
(`"failovers":1`, no waiting), and the rest go straight to `mock-b` (`"failovers":0`).

```
curl http://localhost:8080/admin/status
```

```
curl http://localhost:8080/admin/metrics
```

The metrics show `failovers`, per-provider `failure` and `circuit_open` counts, and the
circuit state, so you can see the outage and the recovery in numbers.

```
curl -X POST "http://localhost:8080/admin/providers/mock-a/failure-rate?value=0.0"
```

The admin endpoints are for demos and load tests only. They are not authenticated.

## Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
| `mesh.ratelimit.capacity` | `10` | burst size per client |
| `mesh.ratelimit.refill-per-second` | `5` | sustained requests per second per client |
| `mesh.cache.max-entries` | `1000` | most answers kept (0 disables the cache) |
| `mesh.cache.ttl-seconds` | `300` | how long an answer stays valid |
| `mesh.routing.strategy` | `round-robin` | default routing strategy |
| `mesh.providers.a.name` / `.b.name` | `mock-a` / `mock-b` | provider names in responses |
| `mesh.providers.a.latency-ms` / `.b.latency-ms` | `50` / `120` | simulated latency |
| `mesh.providers.a.failure-rate` / `.b.failure-rate` | `0.0` | chance (0 to 1) that a call fails |
| `mesh.providers.a.cost` / `.b.cost` | `1.0` / `0.5` | relative price per request |
| `mesh.resilience.timeout-ms` | `1000` | per-attempt timeout |
| `mesh.resilience.max-attempts` | `3` | total tries per provider, including the first |
| `mesh.resilience.initial-backoff-ms` | `100` | backoff before the first retry |
| `mesh.resilience.max-backoff-ms` | `2000` | upper limit on backoff |
| `mesh.breaker.failure-threshold` | `5` | consecutive failed attempts that open a circuit |
| `mesh.breaker.open-ms` | `5000` | how long a circuit stays open before a trial call |

## Test

```
mvnw.cmd clean verify
```

CI runs the same build on every push (GitHub Actions).

## License

MIT
