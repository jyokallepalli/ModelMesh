# ModelMesh

An LLM gateway in Java 21 / Spring Boot. Apps call one API; the gateway will route across
several model providers, fail over when one breaks, rate-limit clients, cache repeated
requests and report metrics. Everything runs against a built-in mock provider, so no API
key is needed.

## Status

- [x] Stage 1: one endpoint and a mock provider
- [x] Stage 2: timeouts and retries
- [ ] Stage 3: routing across two providers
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

`attempts` is how many tries the gateway needed. A request that exhausts its retries
returns 502 (provider error) or 504 (timeout).

## How a call is made

Every provider call runs on a virtual thread with a per-attempt timeout. If it fails or
times out, the gateway waits and retries with exponential backoff plus jitter:

    cap   = min(max-backoff, initial-backoff * 2^(retry-1))
    delay = cap/2 + random(0, cap/2)

## Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
| `mesh.mock.name` | `mock-a` | provider name in responses |
| `mesh.mock.latency-ms` | `50` | simulated latency |
| `mesh.mock.failure-rate` | `0.0` | chance (0 to 1) that a call fails |
| `mesh.resilience.timeout-ms` | `1000` | per-attempt timeout |
| `mesh.resilience.max-attempts` | `3` | total tries, including the first |
| `mesh.resilience.initial-backoff-ms` | `100` | backoff before the first retry |
| `mesh.resilience.max-backoff-ms` | `2000` | upper limit on backoff |

Try it: set `mesh.mock.failure-rate=0.5` and watch `attempts` go above 1.

## Test

```
mvnw.cmd clean verify
```

CI runs the same build on every push (GitHub Actions).

## License

MIT
