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
- [ ] Stage 5: rate limiting and cache
- [ ] Stage 6: metrics
- [ ] Stage 7: load test and measured results

## Run

```
mvnw.cmd spring-boot:run
```

```
curl -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"hello\"}"
```

Response:

```json
{"text":"[mock-a] echo: hello","provider":"mock-a","latencyMs":52,"attempts":1,"failovers":0}
```

- `provider`: who answered
- `attempts`: tries needed on that provider
- `failovers`: providers passed over (failed, or circuit open) before this one answered

If every provider fails the gateway returns 502 (provider error), 503 (all circuits open) or
504 (timeout).

## How a request flows

1. The router orders the providers: the preferred one first (by strategy), then the rest from
   fastest to slowest.
2. The gateway tries them in that order. Each provider is called with a per-attempt timeout and
   retried with backoff (below). Every attempt also feeds that provider's circuit breaker.
3. If a provider fails all its attempts, or its circuit is open, the gateway moves to the next
   provider. The request fails only if every provider fails.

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

## Try a failover

Start the app, then in a second window:

```
curl -X POST "http://localhost:8080/admin/providers/mock-a/failure-rate?value=1.0"
```

`mock-a` is now "down". Send requests: they keep succeeding, all answered by `mock-b`. The
first few that the router sends to `mock-a` are slower (they burn through retries until the
circuit opens). After that, any request that would have gone to `mock-a` is passed over at
once (`"failovers":1`, no waiting), and the rest go straight to `mock-b` (`"failovers":0`).
See the circuit state:

```
curl http://localhost:8080/admin/status
```

Bring it back:

```
curl -X POST "http://localhost:8080/admin/providers/mock-a/failure-rate?value=0.0"
```

The admin endpoints are for demos and load tests only. They are not authenticated.

## Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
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
