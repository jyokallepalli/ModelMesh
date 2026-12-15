# ModelMesh

An LLM gateway in Java 21 / Spring Boot. Apps call one API; the gateway routes across
several model providers, fails over when one breaks, rate-limits clients, caches repeated
requests and reports metrics. Everything runs against built-in mock providers, so no API
key is needed.

## Status

- [x] Stage 1: one endpoint and a mock provider
- [x] Stage 2: timeouts and retries
- [x] Stage 3: routing across two providers
- [ ] Stage 4: failover and circuit breaker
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
{"text":"[mock-a] echo: hello","provider":"mock-a","latencyMs":52,"attempts":1}
```

`provider` is who answered. `attempts` is how many tries the gateway needed. A request that
exhausts its retries returns 502 (provider error) or 504 (timeout).

## Routing

Two mock providers ship by default: `mock-a` (fast, 50 ms, cost 1.0) and `mock-b`
(slower, 120 ms, cost 0.5). The router picks one per request:

| Strategy | Behaviour |
|---|---|
| `round-robin` (default) | alternates providers in name order |
| `lowest-cost` | always the cheapest provider |
| `lowest-latency` | the provider with the lowest EWMA of observed latency (weight 0.2); each provider is tried once before the fastest wins |

Set the default with `mesh.routing.strategy`. A single request can override it with a header:

```
curl -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -H "X-Route-By: cost" -d "{\"prompt\":\"hello\"}"
```

`X-Route-By` accepts `cost` or `latency`; anything else uses the default.

## How a call is made

Every provider call runs on a virtual thread with a per-attempt timeout. If it fails or
times out, the gateway waits and retries with exponential backoff plus jitter:

    cap   = min(max-backoff, initial-backoff * 2^(retry-1))
    delay = cap/2 + random(0, cap/2)

## Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
| `mesh.routing.strategy` | `round-robin` | default routing strategy |
| `mesh.providers.a.name` / `.b.name` | `mock-a` / `mock-b` | provider names in responses |
| `mesh.providers.a.latency-ms` / `.b.latency-ms` | `50` / `120` | simulated latency |
| `mesh.providers.a.failure-rate` / `.b.failure-rate` | `0.0` | chance (0 to 1) that a call fails |
| `mesh.providers.a.cost` / `.b.cost` | `1.0` / `0.5` | relative price per request |
| `mesh.resilience.timeout-ms` | `1000` | per-attempt timeout |
| `mesh.resilience.max-attempts` | `3` | total tries, including the first |
| `mesh.resilience.initial-backoff-ms` | `100` | backoff before the first retry |
| `mesh.resilience.max-backoff-ms` | `2000` | upper limit on backoff |

## Test

```
mvnw.cmd clean verify
```

CI runs the same build on every push (GitHub Actions).

## License

MIT
