# ModelMesh

An LLM gateway in Java 21 / Spring Boot. Apps call one API; the gateway will route across
several model providers, fail over when one breaks, rate-limit clients, cache repeated
requests and report metrics. Everything runs against a built-in mock provider, so no API
key is needed.

## Status

- [x] Stage 1: one endpoint and a mock provider
- [ ] Stage 2: timeouts and retries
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
{"text":"[mock-a] echo: hello","provider":"mock-a","latencyMs":52}
```

Mock provider settings (`application.properties`):

| Property | Default | Meaning |
|---|---|---|
| `mesh.mock.name` | `mock-a` | provider name in responses |
| `mesh.mock.latency-ms` | `50` | simulated latency |
| `mesh.mock.failure-rate` | `0.0` | chance (0 to 1) that a call fails |

## Test

```
mvnw.cmd clean verify
```

CI runs the same build on every push (GitHub Actions).

## License

MIT
