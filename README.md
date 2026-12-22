# ModelMesh

An LLM gateway in Java 21 / Spring Boot. Apps call one API; the gateway routes across
several model providers, fails over when one breaks, rate-limits clients, caches repeated
requests and reports metrics. Everything runs against built-in mock providers, so no API
key is needed.

## Overview (read this first)

**What it is.** One HTTP API in front of several model providers. It decides which provider answers each request, keeps answering when
providers fail or slow down, protects itself and the providers from overload, and shows what it did. It runs three instances behind a
load balancer that share state through Redis. Mock providers are built in, so everything here runs with no API key; a real Claude
provider is optional (key from an environment variable only).

```
 client ──► nginx ──► gateway (x3) ───────────────► provider A (mock or Claude)
                         │  auth, tenant, rate limit      provider B ...
                         │  budget, cache, idempotency
                         │  routing, failover, hedging,
                         │  circuit breakers, adaptive limits
                         │  canary / shadow ──(background)──► shadow provider
                         ▼
                       Redis  ◄── shared: rate limits, cache, idempotency keys,
                         ▲            job queue, per-tenant spend
                         │
        job workers (in every gateway) ── take jobs, call the same pipeline
 metrics ► Prometheus ► Grafana        traces ► Jaeger (OpenTelemetry, OTLP/HTTP)
```

**The decisions that matter, and why.**

| Decision | Why |
|---|---|
| Failover and circuit breakers per provider, deadlines for the whole request | One slow or dead provider must not become the caller's problem; time spent retrying counts against the caller's deadline. |
| Adaptive concurrency limit per provider (AIMD on latency) and `503 overloaded` + `Retry-After` | A fixed limit is wrong the moment the provider changes; shedding early keeps latency flat instead of queueing until everything times out. |
| Redis for shared state, with every Redis failure handled as "carry on without it" | An outage of the counter must not become an outage of the gateway (rate limit, cache, idempotency, budgets all fail open and say so in metrics). |
| Idempotency keys (replay, 409 while running, 422 on a different request) | Retries after a timeout must never do the work twice; the rules are the ones callers already know from payment APIs. |
| Jobs on a Redis queue with leases, at-least-once, results kept for a day | A crashed instance must not lose accepted work; the cost (a job can run twice after a crash) is stated, not hidden. |
| Per-tenant dollar budgets as a soft cap | Exact caps need reserving cost before the call; the soft cap overshoots by at most what was in flight, and is simple and cheap. |
| Canary by hash of tenant and prompt, shadow in the background on a bounded pool | The same request always gets the same variant (no flapping, no mixed cache), and a slow candidate provider can never slow the real answer. |
| JSON, API-key checks, the tracing exporter and the Redis client written by hand | To show how they work and keep the dependency list short; the cost is that they are not as complete as the libraries. |

**What has been measured** (each of these was run; the details and the commands are in the sections named):

- 100 requests/s for 40 s through nginx with one instance stopped and started again: 3,999 of 4,000 succeeded; the one failure was a request already inside the stopped instance (Several instances, Kubernetes and failure tests).
- Overload: 400 requests/s against a mock provider that can do 200/s. Without limits 17% were answered (p99 1,075 ms) and throughput collapsed; with the adaptive limit 43% were answered, steady state about 193 answers/s, the rest refused at once (Adaptive concurrency limits; a mock, so it shows the control loop works, not how a real model API behaves).
- One request through nginx and a gateway showed up in Jaeger as one trace with three spans, found by the id in the `X-Request-Id` response header (Request ids and tracing).
- Background jobs: 300 submitted while a gateway container was killed with `docker kill`; all 299 accepted jobs succeeded with their own answers and 3 were taken over by the other instances (Kill test). One submit that reached the dying instance was not accepted inside the tool's retry window; the tool retries longer now and has not been re-run since.
- Budgets: a tenant with a $0.0005 limit got 6 answers and then `429` on every instance, having spent $0.000508 (the soft cap), while another tenant was unaffected (Per-tenant budgets).
- More than 590 automated tests, run on every push in CI with a real Redis.

**What has not been run:** Kubernetes beyond schema validation until you do the steps in its section, a real model provider under load, anything beyond one machine.

**What I would do next:** a hard budget cap (reserve cost before the call), a judge model to score shadow answers instead of comparing text, rolling budget windows, Redis Cluster or Sentinel instead of one Redis, and per-tenant weighted fair queueing for jobs.

### A ten-minute demo, in order

Each step is something that was run on a laptop. Windows Command Prompt, from the repo folder.

1. **Start the cluster** (3 gateways, nginx, Redis, Jaeger): `docker compose -f deploy\compose\docker-compose.cluster.yml up --build -d`. The load balancer waits for healthy gateways.
2. **One request:** `curl -i -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"hello\",\"clientId\":\"c1\"}"`. Point at `X-Served-By` (which instance), `X-Request-Id`, and the body (provider, attempts, failovers, cache, cost).
3. **Failure is invisible:** `curl -X POST "http://localhost:8081/admin/providers/mock-a/failure-rate?value=1.0"`, then repeat the request on port 8081: the answer comes from `mock-b` with `failovers` 1. Open http://localhost:16686, service `modelmesh`: the trace shows `mock-a` failing and `mock-b` answering. Put it back with `value=0.0`.
4. **Retries are safe:** send a job twice with the same key (see Idempotency keys and background jobs): same job id, second answer has `Idempotent-Replay: true`; a different prompt with that key is `422`.
5. **Losing an instance loses nothing:** `java loadgen\JobKillTest.java "--kill=docker kill compose-gateway2-1"`. Say what "taken over" means. Start it again with `docker compose -f deploy\compose\docker-compose.cluster.yml start gateway2`.
6. **Overload is shed, not queued:** the 400 requests/s run in Adaptive concurrency limits.
7. **Money is capped per tenant:** the budget steps in Per-tenant budgets (needs keys, so it restarts the cluster with `set AUTH_ENABLED=true` first).
8. **Trying a new provider safely:** canary and shadow steps in Traffic splitting. Say why the shadow cannot hurt the caller.
9. **Then say what is not done** (the list above). It is more convincing than a claim of completeness.

## Status

- [x] Stage 1: one endpoint and a mock provider
- [x] Stage 2: timeouts and retries
- [x] Stage 3: routing across two providers
- [x] Stage 4: failover and circuit breaker
- [x] Stage 5: rate limiting and cache
- [x] Stage 6: metrics
- [x] Stage 7: load test and measured results
- [x] Stage 8: hedged requests (tail latency)
- [x] Stage 9: Redis-backed rate limit and cache shared by several instances
- [x] Stage 10: Docker Compose with Prometheus and a Grafana dashboard
- [x] Stage 11: optional real Claude provider with token and cost tracking
- [x] Phase 1: API-key authentication, admin roles, per-tenant cache and rate limit
- [x] Phase 2: streaming responses, normalized provider answers, token accounting per tenant
- [x] Phase 3: capability and cost-aware routing, request deadlines, per-provider policies and concurrency caps
- [x] Phase 4: MCP server (`POST /mcp`) exposing the gateway as tools, plus a small MCP client
- [x] Phase 5: multi-instance cluster (Compose + nginx), Kubernetes manifests, open-loop load generator, failure scenarios
- [x] Phase 6, step 1: adaptive concurrency limits and load shedding
- [x] Phase 6, step 2: request ids and distributed tracing (OTLP to Jaeger)
- [x] Phase 6, step 3: idempotency keys and background jobs on a Redis queue
- [x] Phase 6, step 4: per-tenant spend budgets, and a kill test for the job queue
- [x] Phase 6, step 5: canary and shadow traffic splitting, a Kubernetes run script, and the overview with a demo script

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

0. **Authentication** (when enabled). The API key decides who is calling and with which role.
1. **Rate limit.** A token bucket per tenant when authentication is on, otherwise per `clientId`
   (requests without one share `anonymous`).
2. **Cache.** An identical prompt seen recently by the same tenant is answered from memory, with no provider call.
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

## Hedged requests

A provider that is usually fast but sometimes slow ruins p99. With hedging on, if the preferred provider has
not answered within a delay, the gateway also sends the request to the second provider and returns whichever
answers first. Cost: some duplicate calls (the metric `mesh_hedges_fired_total` counts them). The slower call
is left to finish rather than cancelled, so circuit breakers and latency averages stay correct.

Off by default. Turn it on with `mesh.hedge.delay-ms=150`, or at runtime:

```
curl -X POST "http://localhost:8080/admin/hedge?delayMs=150"
```

The load test can make `mock-a` slow for 5% of its calls (800 ms) and compare hedging off and on:

```
java loadtest/LoadTest.java load --slow=mock-a:0.05:800 --hedge-ms=0 --out=loadtest/result-hedge-off.md
```

```
java loadtest/LoadTest.java load --slow=mock-a:0.05:800 --hedge-ms=150 --out=loadtest/result-hedge-on.md
```

Measured (32 workers, 30 s each, 5% of `mock-a` calls take 800 ms instead of 50 ms):

| | Hedging off | Hedging on (150 ms) |
|---|---|---|
| Requests | 8,354, all succeeded | 9,591, all succeeded |
| Throughput | 278 req/s | 320 req/s |
| p50 / p95 | 123.2 / 139.1 ms | 123.3 / 139.1 ms |
| **p99** | **811.8 ms** | **282.4 ms** |
| Max | 821.7 ms | 299.4 ms |
| Hedges fired | n/a | 272 (2.8% of requests), all won by the second provider |

Hedging cut p99 by about 65% and left p50 and p95 unchanged. The price was 272 extra provider calls, about
2.8% more traffic. Throughput also rose because slow calls no longer held a worker for 800 ms. Raw output:
[`result-hedge-off.md`](loadtest/result-hedge-off.md) and [`result-hedge-on.md`](loadtest/result-hedge-on.md).

## Several instances with Redis

The rate limiter and cache are in memory by default, which is correct for one instance. Run two instances and
each would keep its own limit, so a client could get double the allowance. With `mesh.redis.enabled=true`
both live in Redis instead:

- The rate limiter is a token bucket whose refill-and-take step runs as one Lua script inside Redis, so two
  instances can never both take the last token. Redis's own clock is used, so instance clocks do not matter.
- The cache is shared: an answer fetched by one instance is a hit on the other. Redis expires entries itself.
- If Redis is unreachable the gateway keeps working: the limiter falls back to in-memory limits (per instance)
  and the cache behaves as always-miss. It does not fail requests because of Redis.
- The Redis client is about 150 lines in `redis/RedisClient.java` (RESP protocol over a socket pool), so there is
  no extra dependency.

Run the whole stack (two gateways, Redis, Prometheus, Grafana) with Docker:

```
docker compose up --build
```

Prove the limit is shared. Each gateway alone would allow a burst of 10, so 14 requests spread over both would
all succeed if the limit were per instance. With the shared limit about 10 succeed (200) and the rest are
rejected (429):

```
for %p in (8081 8082) do for /l %i in (1,1,7) do @curl -s -o NUL -w "%{http_code} " -X POST http://localhost:%p/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"p%p-%i\",\"clientId\":\"shared\"}"
```

## Dashboard (Grafana)

`docker compose up --build` also starts Prometheus (scrapes both gateways every 5 s) and Grafana with a
provisioned **ModelMesh** dashboard at http://localhost:3000 (no login; local use only). Panels: requests per
second by outcome, success rate, cache hit ratio, p50/p95/p99 latency, circuit breaker state per provider,
provider calls by result, failovers and retries, hedged requests, provider p99 latency, tokens and spend.

To watch it react, lift the rate limit and run the load and failure tests against gateway 1:

```
set RATE_CAPACITY=1000000&& set RATE_REFILL=1000000&& docker compose up --build -d
```

```
java loadtest/LoadTest.java failure --url=http://localhost:8081 --workers=32 --seconds=60
```

## Real provider: Claude (optional)

Everything above runs on mock providers. To add a real one, set your key in an environment variable (never in a
file in the repo) and switch it on:

```
set ANTHROPIC_API_KEY=your-key-here
```

```
mvnw.cmd spring-boot:run -Dspring-boot.run.arguments="--mesh.providers.claude.enabled=true --mesh.resilience.timeout-ms=30000"
```

The provider is called `claude`, appears in routing, failover and the circuit breaker like any other, and sends
the prompt to Anthropic's Messages API. Raise the timeout as shown: the default 1 s suits mocks, not a real model.
It reports token usage, and cost if you set prices (from Anthropic's pricing page) with
`mesh.providers.claude.input-usd-per-mtok` and `.output-usd-per-mtok`: see `mesh_tokens_total` and
`mesh_cost_usd_total` in `/metrics`, and `usage` in `/admin/metrics`. The key is only sent in the request header
and never logged or included in error messages. The mock-based tests never call the real API.

## Security (API keys and roles)

Authentication is **off by default**, so the demos and the load test work with no keys. Turn it on with
`mesh.auth.enabled=true` and the gateway then refuses any request without a valid key.

| Endpoint | Needs |
|---|---|
| `POST /v1/chat` | any valid key (`user` or `admin`) |
| `/admin/**` (failure injection, metrics JSON, reset, hedge toggle) | an `admin` key |
| `GET /metrics` | nothing (public so Prometheus can scrape it; change with `mesh.auth.public-paths`) |
| any other path | any valid key (default deny, so a new endpoint is protected from day one) |

Send the key as `Authorization: Bearer KEY` or `X-API-Key: KEY`. A missing or wrong key gets `401`
(with `WWW-Authenticate: Bearer`), a `user` key on an admin path gets `403`.

**Make keys** (the key is shown once; only its SHA-256 hash goes in the config):

```
java tools\NewKey.java acme user
```

It prints the key to give to the client and a config entry like `acme:user:<64 hex characters>`.
Put one or more entries, separated by commas, in `mesh.auth.keys` (or the `MESH_AUTH_KEYS`
environment variable). A tenant can have several keys, which makes rotation easy: add the new
key, move the client over, remove the old one, restart.

**What a tenant is.** Every key belongs to a tenant, and with authentication on:

- the **rate limit is per tenant**. The `clientId` in the request body is ignored, so a caller cannot
  get a fresh bucket by changing it;
- the **cache is per tenant**. The cache key includes the tenant, so one tenant is never served
  another tenant's answer, and identical prompts from two tenants are not coalesced into one call;
- `/metrics` and `/admin/metrics` count requests per tenant (`mesh_tenant_requests_total`) and
  rejected requests by reason (`mesh_auth_rejected_total`: `missing_key`, `invalid_key`, `forbidden`, `bad_path`).

**Try it with demo keys** (these two are public, never use them anywhere real):

```
set MESH_AUTH_ENABLED=true
set MESH_AUTH_KEYS=acme:user:c508c5bec6c75b75d0e4cce778a48f4bb251ced08f574dffc380f976311f21eb,ops:admin:ac5bb3526d3be432ba19fb1fc0712d350c160bd2169cd24401c9fcaeaac2d860
mvnw.cmd spring-boot:run
```

Then, in a second window:

```
curl -i -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"hello\"}"
curl -X POST http://localhost:8080/v1/chat -H "Authorization: Bearer demo-user-key" -H "Content-Type: application/json" -d "{\"prompt\":\"hello\"}"
curl -i http://localhost:8080/admin/metrics -H "Authorization: Bearer demo-user-key"
curl http://localhost:8080/admin/metrics -H "Authorization: Bearer demo-admin-key"
```

The first is `401`, the second is answered, the third is `403`, the fourth shows the metrics.
Load tests need an admin key: `java loadtest/LoadTest.java load --api-key=demo-admin-key`.

**Design notes.**
The check is a servlet filter that runs before any controller, written by hand (no Spring Security).
The decision logic (`AuthPolicy`) works on plain strings, so it is tested without a web server.
Keys are compared by hash in constant time. Paths containing `;`, `%`, `\`, `//`, or a `.` or `..` segment, are
refused outright with `400`, because Spring can route `/admin;x/...` to the admin controller and a check
that only looks at the raw text could be walked around. Enabled with no keys, or a malformed key entry,
stops the gateway at startup. Error messages never echo the key or the path.

**Limits.** There is no TLS here (put the gateway behind one), keys cannot be revoked without a
restart, there are no per-tenant limits yet (every tenant gets the same bucket size), and `/metrics`
is open unless you restrict it at the network level.

## Streaming and token accounting

### Streaming: `POST /v1/chat/stream`

Same request body as `/v1/chat`, but the answer arrives piece by piece as server-sent events, so the user
sees the first words after the model starts talking instead of after it finishes.

```
curl -N -X POST http://localhost:8080/v1/chat/stream -H "Content-Type: application/json" -d "{\"prompt\":\"hello streaming\"}"
```

| Event | When | Data |
|---|---|---|
| `meta` | before the first piece | `provider`, `model` |
| `delta` | for each piece | `text` |
| `done` | at the end | `cache`, `failovers`, `finishReason`, `inputTokens`, `outputTokens`, `estimated`, `ttftMs`, `latencyMs` |
| `error` | the stream broke after it started | `code` `stream_interrupted`, `message` |

How it behaves:

- **Failover only before the first piece.** If the provider fails or times out before sending anything, the
  gateway tries the next one, exactly as for `/v1/chat`. Nothing has been written yet, so a total failure is a
  normal HTTP error (429, 502, 503, 504) with the usual JSON body.
- **After the first piece there is no failover.** Text has already reached the client, and switching provider
  would splice two different answers together. The client gets an `error` event with `stream_interrupted` (the
  HTTP status is already 200 by then) and can retry.
- One attempt per provider: no retries and no hedging while streaming. The idle timeout
  (`mesh.resilience.timeout-ms`) applies before the first piece and between pieces.
- Failed streams count against the provider's circuit breaker and appear in the provider call metrics.
- A cache hit is sent as a single `delta`. A fresh streamed answer is stored in the cache when it completes.
  Streams are not coalesced (two identical requests at once make two provider calls).
- Known limit: if the client disconnects, the provider call is not cancelled and runs to its end.

To see a mid-stream failure on the mock providers:

```
curl -X POST "http://localhost:8080/admin/providers/mock-a/stream?cutAfter=3&chunkDelayMs=50"
```

### Normalized answers and token usage

Every provider returns the same shape internally: text, model, finish reason and usage. `/v1/chat` now
includes `model`, `finishReason` (`stop`, `length` or `other`) and `usage` (`inputTokens`, `outputTokens`,
`estimated`). Claude reports real token counts. Providers that do not (the mocks) get an estimate of about
one token per four characters, marked `estimated: true`; estimates are never added to the global cost
counters. A cache hit reports zero usage, because no provider was called.

Tokens are also counted per tenant: `mesh_tenant_tokens_total{tenant,direction}` in `/metrics` and
`tenantTokens` in `/admin/metrics`.

### Testing against the real provider

The normal tests use the mock and a fake SSE server, so they need no key. `ClaudeLiveTest` calls the real
API and is skipped unless `ANTHROPIC_API_KEY` is set (it uses a tiny prompt and at most 64 output tokens;
set `MESH_LIVE_MODEL` to pick the model). To measure a live gateway, start it with the Claude provider (see
above) and run:

```
java tools/StreamCheck.java --prompt="Explain TCP slow start in two sentences"
```

It prints time to first piece, total time, number of pieces and the usage from the `done` event, and compares
it with the same request through `/v1/chat`. Add `--api-key=demo-user-key` when authentication is on.

## Routing policy, deadlines and cost

Each provider has a **profile**: what it can do, how big a prompt it takes, what it costs, who may use it, and how many calls it may take at once. A request can ask for what it needs with three headers. All are optional.

| Header | Example | Meaning |
|---|---|---|
| `X-Require` | `reasoning,long-context` | only providers with every listed capability may answer |
| `X-Max-Cost-Usd` | `0.001` | skip providers whose estimated cost is above this |
| `X-Timeout-Ms` | `800` | deadline for the whole request: attempts, retries and failover together |
| `X-Route-By` | `cost` | strategy for the providers that remain (as before) |

How a provider is chosen:

1. Drop providers that are switched off, closed to this tenant, missing a capability, too small for the prompt (tokens are estimated as characters / 4), or over the budget (estimate = prompt tokens plus `mesh.routing.assumed-output-tokens`, at that provider's prices).
2. If none is left the answer is `422 no_capable_provider`, and the message says why each one was dropped. No provider is called.
3. Only providers with the lowest `priority` number compete by strategy for first place. The rest are fallbacks, ordered by priority and then measured latency.

Deadlines: every attempt gets at most the time that is left, backoff is cut to fit, and there is no failover once time is up. The error is `504 deadline_exceeded`. A missed deadline is not the provider's fault, so it never counts against the circuit breaker. For a stream the deadline covers the whole stream: before the first piece it is a 504, after that the stream ends with an error event.

Concurrency cap: with `max-concurrent` set, a provider that is full is skipped and the next one answers (metrics outcome `busy`). If every candidate is full the answer is `503`. Being full is not a failure and does not open the circuit.

Cost: each answer carries `costUsd` (token usage times the answering provider's prices; a cache hit costs 0). Totals per tenant are in `/admin/metrics` as `tenantCostUsd` and in Prometheus as `mesh_tenant_cost_usd_total{tenant}`. The cache key includes the required capabilities, so an answer from a provider without a capability is never served to a request that requires it.

Admin: `GET /admin/providers` lists every provider with its profile, circuit state, in-flight calls and on/off state. `POST /admin/providers/mock-a/enabled?value=false` switches one off at runtime (until restart).

Limits: cost is an estimate from the configured prices (the mock prices are simulated). Requests that wait on another identical request in flight follow the first request's deadline. A client that disconnects does not cancel the provider call.

Provider settings (prefix `mesh.providers.a.`, `.b.` or `.claude.`):

| Property | Default (mock-a / mock-b / claude) | Meaning |
|---|---|---|
| `capabilities` | `chat,fast,reasoning` / `chat,cheap,long-context` / `chat,reasoning,long-context` | comma separated, case insensitive |
| `max-input-tokens` | `4000` / `0` / `200000` | 0 = no limit |
| `input-usd-per-mtok`, `output-usd-per-mtok` | `3.0`,`15.0` / `0.5`,`2.5` / from the Claude settings | USD per million tokens |
| `priority` | `0` | lower is tried first |
| `tenants` | empty | comma separated; empty = every tenant |
| `max-concurrent` | `0` | 0 = no cap |

## MCP (Model Context Protocol)

The gateway is also an MCP server, so an MCP-capable agent or app can use it as a tool instead of calling
the REST API. The endpoint is `POST /mcp` (Streamable HTTP). It uses the same API keys as everything else,
so every tool call runs as the key's tenant: its rate limit, its cache and its token counts.

| Tool | Who | What it does |
|---|---|---|
| `chat` | any key | send a prompt through the gateway (arguments: `prompt`, optional `route_by` = `cost` or `latency`, optional `bypass_cache`, and the Phase 3 options `require` (list of capabilities), `max_cost_usd` and `timeout_ms`); returns the text plus provider, model, finish reason, cache status, token usage and `costUsd`. Unmet requirements, budgets and deadlines come back as tool errors (`no_capable_provider`, `deadline_exceeded`) |
| `list_providers` | any key | providers with their model, circuit breaker state and recent latency |
| `gateway_stats` | admin keys | the numbers from `/admin/metrics` |

Tool failures (a blank prompt, a rate limit, every provider down) come back as results with `isError: true` and
a message the model can act on, for example `rate_limited: ... Try again in 2 s.`. Protocol problems (unknown
tool, bad headers) are JSON-RPC errors. An admin-only tool is hidden from `tools/list` for user keys and
rejected as "unknown tool" if called.

**Both protocol generations.** The current revision (2026-07-28) has no `initialize` handshake and no sessions:
every request carries its protocol version in `_meta` and mirrors it into the `MCP-Protocol-Version`,
`Mcp-Method` and `Mcp-Name` headers, which the server checks against the body (a mismatch is a 400 with code
`-32020`; an unknown version is a 400 with `-32022` and the list of versions it supports). Older clients
(2025-11-25, 2025-06-18, 2025-03-26) use `initialize`. The server answers both on the same endpoint, and never
assigns a session, so any instance behind a load balancer can serve any request. Replies are always plain JSON
(never an SSE stream), `GET` and `DELETE` get 405, and notifications get 202.

**Origin check.** A request with an `Origin` header (that is, from a web page) is refused with 403 unless the
origin is listed in `mesh.mcp.allowed-origins`. Command-line and agent clients send no Origin and are not
affected. Set `mesh.mcp.enabled=false` to remove the endpoint.

### Try it with the client

`tools/McpClient.java` is a small client written for this project (no libraries). Start the gateway, then:

```
java tools/McpClient.java demo
```

It discovers the server, lists the tools, calls `list_providers` and then `chat`. Other commands:

```
java tools/McpClient.java tools
java tools/McpClient.java call chat prompt="why is the sky blue" route_by=cost
java tools/McpClient.java call chat prompt="think it through" require=reasoning max_cost_usd=0.01 timeout_ms=800
java tools/McpClient.java --api-key=demo-admin-key call gateway_stats
java tools/McpClient.java --legacy discover
```

`--legacy` forces the older handshake; without it the client tries the current protocol first and falls back
to `initialize` if the server does not answer in kind. Add `--url=http://host:port/mcp` for another address.

With authentication on, give the client a key with `--api-key=`.

**Limits.** No streaming over MCP (the `chat` tool returns the whole answer; use `/v1/chat/stream` to stream),
no resources or prompts, no change notifications, and no OAuth: access is the gateway's API keys. MCP was
tested against this project's own client and the rules in the specification, not against a third-party MCP
client.

## Several instances, Kubernetes and failure tests (Phase 5)

### What has been checked, and what has not

| Piece | Status |
|---|---|
| Open-loop load generator `loadgen/LoadGen.java`, including timed commands (`--at`) and the exit code | **Run.** Used for every scenario below. |
| One shared rate limit across 3 instances | **Run** on 3 separate processes with a real Redis 7: a client with a 30-token bucket got exactly 30 answers out of 100 requests spread over the 3 instances (not 90). |
| One instance killed (`kill -9`) and restarted under load | **Run** on the same 3 processes, calling them directly with no load balancer: only the requests sent to the dead instance failed (about a third while it was down), and traffic returned after the restart. |
| Redis killed and restarted under load | **Run**: 0 of 1,000 requests failed. |
| Kubernetes manifests in `deploy/k8s` | **Schema-checked only**: rendered with kustomize 5.4.3 and validated with kubeconform (strict) against the Kubernetes 1.29 and 1.31 schemas. Never applied to a cluster. |
| Compose cluster (3 gateways, nginx, Redis) | **Run on a Windows 11 machine with Docker Desktop.** All containers started; a request through nginx came back with `X-Served-By: gateway1` and the `cluster` profile was active in the logs. |
| Docker image with a non-root user, `nginx.conf`, `X-Served-By` inside the real Spring app | **Run** (same machine): the image built and ran, nginx balanced across the gateways. |
| One gateway stopped and started again under load, through nginx | **Run**: `LoadGen` at 100 requests/s for 40 s, `gateway2` stopped at t=10 s and started at t=25 s. 3,999 of 4,000 requests succeeded. The one failure was a `502` for a request already inside `gateway2` when it stopped: nginx does not retry a POST that was already sent. `gateway1` and `gateway3` answered 1,671 requests each, `gateway2` answered 657. |
| Redis stopped under load on the compose cluster, health status `(healthy)` in `docker compose ps` | **Not reported yet.** The three-process Redis test above covers the behaviour; the compose run of it has not been recorded. |
| Pod behaviour: probes, rolling restart, disruption budget, graceful shutdown | **Not run.** No Kubernetes was available; the manifests are only schema-checked. |

The three-process runs used the gateway's core classes (the same `ChatService`, `Gateway`, Redis limiter and cache) in a
small HTTP wrapper, not the Spring Boot application itself.

### Load generator (`loadgen/LoadGen.java`)

A second tool next to `loadtest/LoadTest.java`. The old one is closed loop (workers wait for each reply), so when the gateway slows down it sends
less and hides the queueing. This one is **open loop**: it sends `--rate` requests per second on a fixed schedule, and latency is measured
from the moment each request was *supposed* to be sent. It can spread requests over several URLs, send headers (`--header=X-Require:reasoning`),
run shell commands at chosen seconds (`--at=20=COMMAND`), and it reports who answered (`X-Served-By`), a per-second timeline, and exits with status 1
if more than `--max-error-pct` of requests failed (429 is counted separately, not as failure).

```
java loadgen/LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=30 --out=loadgen-report.md --csv=loadgen-timeline.csv
```

The first second includes JVM warm-up on both sides, so look at the later seconds for steady state. `--prompts=20` reuses 20 prompts so the cache gets hits.

### Three instances behind a load balancer (Docker Compose)

```
docker compose -f deploy/compose/docker-compose.cluster.yml up --build -d
```

The load balancer (nginx) starts only after the three gateways report ready, so the first request does not get a 502. It is on port 8080, the instances on 8081, 8082 and 8083. Every response carries `X-Served-By: gateway1|gateway2|gateway3`.
They share one Redis (rate limit and cache). The `cluster` profile turns on `/actuator/health/liveness` and `/readiness`, graceful shutdown, and
makes only those paths and `/metrics` public when authentication is on.

Failure scenarios, each with the load running through the load balancer (Windows Command Prompt, from the repo folder):

```
java loadgen\LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=40 --max-error-pct=1 "--at=10=docker compose -f deploy\compose\docker-compose.cluster.yml stop gateway2" "--at=25=docker compose -f deploy\compose\docker-compose.cluster.yml start gateway2"
```

Expect `gateway2` to stop appearing in "Who answered" between the two events, and few or no failures, because nginx moves a refused connection to another
instance. A request that was already inside the stopped instance is not retried on purpose. (Not run: see the table above.)

```
java loadgen\LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=40 --prompts=20 --max-error-pct=1 "--at=10=docker compose -f deploy\compose\docker-compose.cluster.yml stop redis" "--at=25=docker compose -f deploy\compose\docker-compose.cluster.yml start redis"
```

Expect no failures while Redis is down: rate limits become per instance and the shared cache stops hitting until Redis is back.

Provider failure on one instance (the admin endpoints act on the instance you call, so use its own port):

```
curl -X POST "http://localhost:8082/admin/providers/mock-a/failure-rate?value=1.0"
```

Stop everything with `docker compose -f deploy/compose/docker-compose.cluster.yml down`.

### Kubernetes (Docker Desktop's built-in cluster)

**Status: the manifests pass schema validation (kustomize and kubeconform) and have never been started on a cluster by me; the first run is yours.**
Stop the Compose cluster first (both use port 8080): `docker compose -f deploy\compose\docker-compose.cluster.yml down`.
Turn Kubernetes on in Docker Desktop (Settings, Kubernetes, Enable; the first start takes a few minutes), check `kubectl get nodes`, then from the repo folder:

```
docker build -t modelmesh:local .
kubectl apply -k deploy/k8s
kubectl apply -f deploy/k8s/optional/service-loadbalancer.yaml
kubectl -n modelmesh rollout status deployment/modelmesh
kubectl -n modelmesh get pods
```

Wait until all `modelmesh` pods show `1/1 Running`. The gateways are then on `http://localhost:8080`. If a pod shows `ErrImagePull` or `ImagePullBackOff`,
Docker Desktop is using the "kind" cluster type, which cannot see your local images: switch Settings, Kubernetes, Cluster type to "kubeadm", or load the image with `kind load docker-image modelmesh:local`. What is in `deploy/k8s`:

- `gateway.yaml`: 3 replicas, rolling updates that never remove a ready pod first (`maxUnavailable: 0`), startup, readiness and liveness probes,
  a 5 s `preStop` sleep plus Spring's graceful shutdown inside a 40 s grace period, requests and limits, a non-root user, pods spread across nodes.
  The pod name is sent back as `X-Served-By`.
- `redis.yaml`: one Redis without persistence (a single point of failure for *sharing*, not for serving).
- `pdb.yaml`: at least 2 gateway pods stay up during a node drain. `configmap.yaml`: the settings, including the background jobs (every pod runs workers on the one Redis queue, 10 s lease). `service.yaml`: the cluster-internal Service.
- `kill-one-pod.cmd`: deletes one gateway pod at once, for the job kill test below.
- `optional/`: a CPU autoscaler (needs metrics-server), the LoadBalancer Service, and a Job that runs the load generator inside the cluster.
- Secrets are never in these files. To turn authentication on or add the Anthropic key:
  `kubectl -n modelmesh create secret generic modelmesh-secrets --from-literal=auth-enabled=true --from-literal=auth-keys=PUT_KEYS_HERE`
  (use the same `tenant:role:sha256hex` format as in Security above), then `kubectl -n modelmesh rollout restart deployment/modelmesh`.
- No tracing collector is started here (the Compose cluster has Jaeger); spans are only exported when `mesh.tracing.enabled` is set.

Failure scenarios on Kubernetes:

```
java loadgen\LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=60 --max-error-pct=1 "--at=10=kubectl -n modelmesh rollout restart deployment/modelmesh"
```

A rolling restart under load: the goal is zero failed requests and a "Who answered" table that shows the old pod names leaving and new ones arriving.

```
java loadgen\JobKillTest.java "--kill=deploy\k8s\kill-one-pod.cmd"
```

The job kill test on Kubernetes: one pod is deleted with no grace period while 300 jobs run; Kubernetes starts a replacement, and the jobs the dead pod held are taken over by the other pods after the 10 s lease. Expect `RESULT: PASS`.

```
java loadgen\LoadGen.java --url=http://localhost:8080/v1/chat --rate=100 --seconds=60 --prompts=20 --max-error-pct=1 "--at=10=kubectl -n modelmesh scale deployment redis --replicas=0" "--at=35=kubectl -n modelmesh scale deployment redis --replicas=1"
```

### Limits

- The rate limit and cache are only shared while Redis is up; during an outage each instance enforces its own limit, so the total allowed rate is up to N times higher.
- Provider on/off switches and chaos settings under `/admin` are per instance (in memory), not cluster-wide.
- The circuit breaker and latency statistics are per instance; each instance learns on its own that a provider is down.
- `/admin` is open when authentication is off. Anything beyond local use needs `mesh.auth.enabled=true`.
- A single Redis pod is not highly available; a Redis Sentinel or cluster setup is outside this project.

## Adaptive concurrency limits and load shedding (Phase 6)

A fixed `max-concurrent` needs someone to know the right number. This feature finds it. With `mesh.adaptive.enabled=true`
every provider gets its own limit on how many calls may be in flight, and the limit moves by itself:

- The gateway watches how long each provider takes. The lowest latency seen in the last two windows (10 s each by default) is the baseline, the speed of an unloaded provider.
- A call slower than baseline x `tolerance` (1.5) is a sign that calls are queueing at the provider. The limit is multiplied by `backoff` (0.9), at most once per baseline-length interval so one burst does not collapse it.
- A fast call, made while the provider is at least half full, adds `1/limit`. The limit grows only when it is being used.
- A provider timeout counts as overload. Retried calls, streams and calls cut short by a deadline release their slot and teach nothing.
- A call over the limit is refused at once, without waiting. The gateway tries the next provider; if all are full, the client gets `503` with code `overloaded` and `Retry-After: 1`. The metrics outcome is `shed`. An open circuit stays a plain `503 unavailable`.

This is the AIMD rule (additive increase, multiplicative decrease) that TCP congestion control uses, applied to a provider's concurrency.

### Measured: 400 requests/s against a provider that can do 200

Run with real HTTP and `LoadGen` (open loop, 15 s). The mock provider has a base latency of 40 ms and a capacity of 8
concurrent calls (`POST /admin/providers/{name}/capacity?value=8`): beyond 8 at once, every call slows down in proportion,
as a saturated server does. The gateway timeout is 1 s.

| | limits off | `mesh.adaptive.enabled=true` |
|---|---|---|
| Answered with 2xx | 996 of 6,000 (17%) | 2,600 of 6,000 (43%) |
| Failures | 504 x 3,372, 503 x 1,632 | 503 `overloaded` x 3,400 |
| 2xx latency p50 / p99 | 578 ms / 1,075 ms | 61 ms / 321 ms |
| Steady state (seconds 2 to 14) | 0 to 316 answers per second, most seconds zero | 192 to 195 answers per second, p99 about 70 ms |

Without limits the provider is flooded, everything queues, almost every call times out and throughput collapses
below the provider's real capacity. With the limit the gateway settles at about the provider's capacity (about 193 per
second out of 200), answers those quickly and refuses the rest immediately. The first two seconds are the learning
period: the limit starts at 20 and has to come down to about 8.

Run again on a Windows 11 machine with the two default mock providers and capacities of 3 and 5, same load: the limits
came down from 20 to 4.7 and 7.4 (shed 3,605 and 3,655 calls), and from the third second on the gateway answered about
89 requests per second with a p99 of about 220 ms while refusing the rest at once. The limits settle at about 1.5 times the
real capacity, which is the `tolerance` setting.

This was run on one machine against the mock provider, with the capacity model above. It shows the control loop works; it
does not show how a real model API behaves. See the limits below.

### Settings

| Setting | Default | Meaning |
|---|---|---|
| `mesh.adaptive.enabled` | `false` | turn adaptive limits on |
| `mesh.adaptive.initial-limit` | `20` | starting limit per provider |
| `mesh.adaptive.min-limit` / `.max-limit` | `2` / `500` | the limit never leaves this range |
| `mesh.adaptive.tolerance` | `1.5` | how much slower than the baseline counts as overload |
| `mesh.adaptive.backoff` | `0.9` | multiplier on overload |
| `mesh.adaptive.window-ms` | `10000` | window for the baseline (the lowest latency of the last two windows) |

`GET /admin/providers` shows `adaptiveLimit`, `shed` and `baselineMs` per provider (null when the feature is off). `/metrics`
has `mesh_provider_inflight{provider}` always and `mesh_provider_concurrency_limit{provider}` when the feature is on.

### Limits of this approach

- Latency is a noisy signal for language models, because a longer answer takes longer even when the provider is healthy. The tolerance of 1.5 and the baseline taken as the minimum make this work for the mock; real traffic with very different reply lengths may need a larger `tolerance`. Not tested against a real provider.
- Cold start: a provider that is already overloaded when the gateway starts has an inflated baseline and looks normal.
- Streams hold a slot but do not feed the latency estimate.
- The limit is per instance. With several instances each learns its own, so the provider sees the sum.

## Request ids and distributed tracing (Phase 6)

**Request ids are always on.** Every response carries `X-Request-Id`. If the caller sent a sensible `X-Request-Id`
(1 to 64 characters of letters, digits and `. _ - :`) it is kept; otherwise the id is the trace id (32 hex characters).
The id is in the log lines of the request, so one id finds a request in the client, the load balancer, the logs and the trace.
Health probes and `/metrics` are left out.

**Tracing is off by default.** With `mesh.tracing.enabled=true` the gateway records spans and sends them to an
OpenTelemetry collector (Jaeger, the OpenTelemetry Collector, Tempo) as OTLP over HTTP with a JSON body. No
OpenTelemetry library is used: the exporter is about 150 lines (`tracing/OtlpHttpExporter.java`).

What one request looks like in Jaeger:

```
POST /v1/chat                      (server span: status, tenant, cache result, provider)
  gateway.route                    (candidates, failovers, hedged)
    provider.call mock-a           (outcome, attempts, tokens)   <- failed, marked error
    provider.call mock-b           (outcome, attempts, tokens)   <- answered
```

Streams have `gateway.route_stream` and `provider.stream`. A provider call that is refused because the provider is full
or shedding load has `mesh.outcome` = `busy` or `shed` and is not an error (another provider is tried). Hedged calls run on
other threads and still appear under the same route span.

The gateway joins a trace if the caller sends a valid W3C `traceparent` header, and follows the caller's sampling flag.
A broken `traceparent` is ignored. Tracing never slows or breaks a request: spans go into a bounded queue (2,048) and a
background thread sends them in batches; when the queue is full or the collector is down, spans are dropped, counted, and
one warning is logged every 30 seconds.

### Try it with Docker Compose

The cluster file starts Jaeger next to the three gateways and turns tracing on (`TRACING=false` turns it off).

```
docker compose -f deploy/compose/docker-compose.cluster.yml up --build -d
curl -i -X POST http://localhost:8080/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"hello\",\"clientId\":\"c1\"}"
```

Copy the `X-Request-Id` from the response, then open http://localhost:16686, choose the service `modelmesh`, and find the trace
(its id is the request id when you did not send your own). To follow one request through your own id, send `traceparent`:
`-H "traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"` and search Jaeger for that trace id.

To put the request id in the logs of a gateway started with Maven, add `--logging.pattern.level="%5p [%X{requestId:-}]"`.
The `cluster` profile (compose, Kubernetes) already does.

### Settings

| Setting | Default | Meaning |
|---|---|---|
| `mesh.tracing.enabled` | `false` | record and export spans |
| `mesh.tracing.otlp-endpoint` | `http://localhost:4318` | collector (OTLP over HTTP); `/v1/traces` is added |
| `mesh.tracing.service-name` | `modelmesh` | service name shown in Jaeger |
| `mesh.tracing.sample-rate` | `1.0` | share of new traces recorded (a caller's `traceparent` sampling flag wins) |

### What has been checked, and what has not

- **Run (automated):** trace context parsing, span parent links across the gateway including hedged calls on other threads, the request id rules, the exporter against a real HTTP server (the body is parsed back and its ids, kinds, attributes, status and 64-bit numbers checked), a collector that is down or answers 500, a full queue, and the request spans for success, failover, shedding, streaming and cache hits.
- **Run (by hand):** the compose cluster with a real Jaeger 1.62.0. It accepted the exporter's OTLP/JSON: one request showed up as one trace with three spans, and a request that failed over to the second provider answered with `failovers` 1.
- Spans carry the tenant name (not the API key) and the provider and model names. Prompts and answers are never recorded.
- Not done: trace context towards the real model providers, metrics for the exporter's dropped spans (they are in the log warning), the Kubernetes manifests (they do not start a collector).

## Idempotency keys and background jobs (Phase 6)

### Idempotency keys

Send `Idempotency-Key: <1 to 128 characters of letters, digits and . _ - :>` on `POST /v1/chat` or `POST /v1/jobs`, and a
retry after a timeout or a dropped connection cannot do the work twice (the same idea as Stripe's header).

| You send | You get |
|---|---|
| a new key | the request runs; the answer is remembered for `mesh.idempotency.ttl-seconds` |
| the same key and the same request, after it finished | the remembered answer and the header `Idempotent-Replay: true`; no provider is called |
| the same key while the first request is still running | `409` `idempotency_in_progress` with `Retry-After: 1` |
| the same key with a different request | `422` `idempotency_key_reused` |
| a malformed key | `400` |

Keys belong to a tenant: two tenants can use the same key. Only successes are remembered, so a failed request frees its key
and can be retried. If the store (Redis) is down, the request runs without protection and is counted as `error` in
`mesh_idempotent_requests_total`. `POST /v1/chat/stream` ignores the key. The key is stored in Redis when
`mesh.redis.enabled=true` (so every instance sees it), otherwise in memory.

### Background jobs: `POST /v1/jobs`

For work that should not hold a connection open. The body and the headers (`X-Route-By`, `X-Require`, `X-Max-Cost-Usd`,
`X-Timeout-Ms`, `Cache-Control`) are the same as for `/v1/chat`, plus `Idempotency-Key`.

```
curl -i -X POST http://localhost:8080/v1/jobs -H "Content-Type: application/json" -H "Idempotency-Key: demo-1" -d "{\"prompt\":\"summarize this\",\"clientId\":\"c1\"}"
curl http://localhost:8080/v1/jobs/<id from the answer>
```

The submit answers `202` with `{"id":"job_...","status":"queued"}` and a `Location` header. `GET /v1/jobs/{id}` shows
`status` = `queued`, `running`, `succeeded` (with `result`, the same object `/v1/chat` returns) or `failed` (with
`error` = `code`, `message`, `status`). Another tenant's job is `404 not_found`. A full queue is `503 queue_full` with `Retry-After: 5`.
The rate limit is charged once, when the job is accepted. Finished jobs are kept for `mesh.jobs.retention-seconds`.

How it works:

- The jobs are in a Redis list (`mm:jobs:queue`); every gateway instance runs `mesh.jobs.workers` worker threads that take from it.
  Every change of state is one Lua script, so two instances can never take the same job.
- A worker holds a **lease** (`lease-ms`). If its instance dies, the lease runs out, another instance puts the job back in the queue
  (`recover-interval-ms`), and the job runs again: **delivery is at least once**. After `max-attempts` runs the job fails with `job_lost`.
- A worker that was too slow and finds its job given to someone else cannot overwrite the new owner's result (counted as `superseded`).
- A failed run with 502 or 503 (all providers down or busy) is retried with a growing pause, at the back of the queue, up to `max-attempts`.
  A request that can never work (422, 400, 504) fails at once.
- The job's span (`job.run`) joins the trace of the request that submitted it.

| Setting | Default | Meaning |
|---|---|---|
| `mesh.idempotency.ttl-seconds` | `86400` | how long a finished answer is remembered |
| `mesh.idempotency.in-progress-seconds` | `60` | how long a running request holds its key |
| `mesh.idempotency.max-entries` | `10000` | most keys kept in memory (without Redis) |
| `mesh.jobs.enabled` | `false` | serve `/v1/jobs` and run workers (the compose cluster turns it on, `JOBS=false` turns it off) |
| `mesh.jobs.workers` | `4` | worker threads per instance |
| `mesh.jobs.lease-ms` | `60000` | how long a job may run before it is taken as lost; keep it above your longest deadline |
| `mesh.jobs.max-attempts` | `3` | runs per job, including crash recoveries |
| `mesh.jobs.poll-ms` | `100` | how often an idle worker looks at the queue |
| `mesh.jobs.recover-interval-ms` | `5000` | how often each instance looks for expired leases |
| `mesh.jobs.retention-seconds` | `86400` | how long finished jobs are kept |
| `mesh.jobs.max-queued` | `10000` | queue length at which new jobs get `queue_full` |
| `mesh.jobs.submit-claim-seconds` | `10` | how long a key stays "in progress" while a job is being accepted; if the instance dies at that moment the client's retry gets `409` for this long |

Metrics: `mesh_idempotent_requests_total{result}`, `mesh_jobs_queued`, `mesh_jobs_running`,
`mesh_jobs_finished_total{outcome}` (`succeeded`, `failed`, `retried`, `superseded`).

### What has been checked, and what has not

- **Run (automated):** the key rules (replay, in progress, mismatch, tenants, a 24-thread race with exactly one winner), the job queue
  contract on the in-memory and the Redis backend (the Redis one needs a Redis on localhost:6379 and is skipped without one; CI starts it),
  claims by 8 competing threads, lease expiry, `job_lost`, a slow worker that cannot overwrite the new owner, retries, tenant isolation,
  the trace link, and two instances on one Redis (40 jobs, each done once; five jobs taken by an instance that "died" are finished by the other).
- **Run (by hand, compose cluster):** a job submitted to one instance, finished and read through the load balancer; the same key sent again was answered from another instance with `Idempotent-Replay: true` and queued nothing; a different request with the same key got `422`.
- **Not run yet:** killing a real container in the middle of jobs, see the kill test below.
- Limits: at-least-once means a job's provider call can happen twice after a crash (use `Idempotency-Key` on your side, not here, for side effects);
  workers poll instead of blocking on Redis; there is no way to cancel a job or to list jobs; results are kept in Redis memory.

### Kill test: stop an instance while it holds jobs

`loadgen/JobKillTest.java` submits jobs through the load balancer, runs a command you give it (kill a container) while they
are being worked on, then reads every job and checks that it succeeded, with the answer to its own prompt.

```
java loadgen\JobKillTest.java "--kill=docker kill compose-gateway2-1"
```

Options: `--jobs=300`, `--kill-after-ms=700`, `--url=http://localhost:8080`, `--timeout-s=90`, `--api-key=KEY`. It prints how many jobs
succeeded, failed or never finished, and **how many were taken over** (`attempts` above 1: their first worker died, another
instance finished them after the lease ran out). Exit code 0 only if every accepted job succeeded. The compose file uses a
10 second lease (`JOB_LEASE_MS`) so the test is quick; start the instance again afterwards with
`docker compose -f deploy\compose\docker-compose.cluster.yml start gateway2`.

What to expect: all jobs succeed; a handful (about as many as the killed instance had in hand, up to its 4 workers) show
`attempts` 2; the total time is a few seconds more than without the kill, because those jobs wait for the lease.
If the killed instance had no job in its hands at that moment the count is 0: run again with `--kill-after-ms=300`.
(The tool itself was checked against a fake server; the first run against the real cluster is yours.)

## Per-tenant budgets (Phase 6)

A tenant can have a spend limit in US dollars per period. When the tenant has used it, its requests get
`429 budget_exceeded` with `Retry-After` set to the seconds until the period ends, and no provider is called.

```
GET /v1/usage      (what the calling tenant has spent in this period)
{"tenant":"acme","budgetEnabled":true,"windowStart":"2026-12-22T00:00:00Z","windowEnd":"2026-12-23T00:00:00Z","spentUsd":0.000552,"limitUsd":0.0005,"remainingUsd":0.0}
```

- **Needs authentication** (`mesh.auth.enabled=true`): the tenant is the authenticated caller. Without a tenant nothing is limited.
- **What is charged:** the cost of each answer (tokens times the provider's prices, as in `costUsd`). A provider with no prices set costs 0
  and is never limited. Answers from the cache, and requests that share another request's answer, cost nothing and are still served
  when the budget is used up.
- **Where it is checked:** before a provider is called (chat, streaming, the MCP tool), and when a job is accepted; a job that already
  runs is charged like any answer. A refused job submit is `429`, not a failed job later.
- **A soft cap:** requests that were already running when the limit was reached finish and are charged, so a tenant can go over by
  what was in flight (its concurrent requests times the cost of one).
- **Shared by all instances** through Redis when `mesh.redis.enabled=true` (one counter per tenant and period, whole micro-dollars,
  atomic `INCRBY`); in memory otherwise. If Redis fails the request goes ahead and `mesh_budget_store_errors_total` counts it, like the rate limit.
- **The period** is `mesh.budget.window-seconds` long, aligned to the clock: the default 86,400 is a UTC day. There is no rolling window.

| Setting | Default | Meaning |
|---|---|---|
| `mesh.budget.enabled` | `false` | turn budgets on |
| `mesh.budget.window-seconds` | `86400` | length of a period |
| `mesh.budget.default-usd` | `0` | limit for every tenant (0 = no limit) |
| `mesh.budget.tenants` | empty | own limits: `acme:5.0,ops:20` (0 = no limit); a mistake stops the start with a message |

Metrics: `mesh_budget_rejected_total`, `mesh_budget_store_errors_total`, and refused requests show as `budget_exceeded` in the request outcomes.

### Try it with Docker Compose

Budgets need keys, so use the demo keys from the Security section (`demo-user-key` is tenant `acme`). In the Command Prompt:

```
set AUTH_ENABLED=true
set AUTH_KEYS=acme:user:c508c5bec6c75b75d0e4cce778a48f4bb251ced08f574dffc380f976311f21eb,ops:admin:ac5bb3526d3be432ba19fb1fc0712d350c160bd2169cd24401c9fcaeaac2d860
set BUDGET=true
set BUDGET_TENANTS=acme:0.0005
docker compose -f deploy\compose\docker-compose.cluster.yml up -d
```

The two mock providers charge about $0.00013 and $0.00007 per short answer, so `acme` gets roughly 4 to 8 answers and then `429`, whichever instance the load balancer picks (15 requests stay under the rate limit's burst of 20):

```
for /L %i in (1,1,15) do @curl -s -o nul -w "%{http_code} " -X POST http://localhost:8080/v1/chat -H "Authorization: Bearer demo-user-key" -H "Content-Type: application/json" -d "{\"prompt\":\"budget test %i\"}"
```

`GET /v1/usage` with the same key shows the spend; the `ops` tenant has no limit and keeps working.

### What has been checked, and what has not

- **Run (automated):** the stores (in memory and on a real Redis, including 12 threads adding at once), the limit and the reset at the end of the period (fake clock), per-tenant limits, a failing store, the pipeline (refused before a provider is called, cached answers still served, other tenants unaffected, jobs refused at submit and charged by workers), and the error mapping.
- **Not run:** the compose steps above until you run them.
- Not done: a hard cap (reserving the estimated cost before the call), rolling windows, a limit on tokens rather than dollars, changing a limit without a restart.

## Traffic splitting: canary and shadow (Phase 6)

Two ways to try a provider on real traffic before relying on it. Both are off by default and both are set per instance, with
properties or live through the admin endpoints (needs an admin key when authentication is on).

- **Canary:** a share of requests tries one provider first. Everything else is normal, so if the canary fails the request fails over to the next
  provider and the caller never notices (`mesh_canary_requests_total{provider}` counts the requests sent to it first).
  The share is chosen by a hash of the tenant and the prompt: the same request always gets the same variant, on every instance, and a cached answer is never
  from a different variant than the one that would be served now. The canary must already be a candidate for the request, so capabilities, tenant rules,
  price limits and `enabled` still apply.
- **Shadow:** after a request has been answered, a share of requests is sent again to the shadow provider in the background. The caller never waits for it and
  never sees its answer or its errors. It is **not** charged to the tenant's budget, not counted as the tenant's usage, and it does not touch circuit breakers,
  retries or the latency figures that routing uses. It runs on a small pool (`mesh.shadow.threads` 4, `mesh.shadow.queue` 64); when the pool is full the call is
  dropped and counted, so a slow candidate cannot slow the gateway. A shadow provider that may not serve the request for real (another tenant's provider, a missing
  capability) is not used. Streams are not shadowed.

```
GET  /admin/experiments
POST /admin/experiments/canary?provider=mock-b&percent=10      (percent=0 turns it off)
POST /admin/experiments/shadow?provider=mock-b&percent=25
```

| Setting | Default | Meaning |
|---|---|---|
| `mesh.canary.provider` / `mesh.canary.percent` | empty / `0` | provider to try first, and the share (0 to 100) |
| `mesh.shadow.provider` / `mesh.shadow.percent` | empty / `0` | provider to repeat requests on in the background, and the share |
| `mesh.shadow.threads` / `mesh.shadow.queue` | `4` / `64` | size of the shadow pool; calls beyond that are dropped |

An unknown provider name or a percent outside 0 to 100 stops the start, or is a `400` through the admin endpoint.

**What the shadow tells you.** `mesh_shadow_requests_total{provider,result}` counts `same` (identical text), `different`, `error` and `dropped`.
`mesh_shadow_sum{provider,what}` adds up, over the shadow calls that finished, the shadow's latency (`latency_ms`), cost (`cost_micro_usd`) and output tokens
(`output_tokens`) next to the same figures for the real answers to the same requests (`primary_latency_ms`, `primary_cost_micro_usd`, `primary_output_tokens`),
so a dashboard can show "the candidate is 30% slower and 2x the cost on the same traffic". Two different models almost never give identical text, so `same` is a crude check;
whether the answers are *good* needs a judge or a human, which is not built. The mock providers always differ (they put their own name in the text).

### Try it with Docker Compose

The admin endpoints work on one instance, so use gateway1 directly (port 8081). Make `mock-a` the canary for every request, so it always answers, and
shadow everything to `mock-b`:

```
curl -X POST "http://localhost:8081/admin/experiments/canary?provider=mock-a&percent=100"
curl -X POST "http://localhost:8081/admin/experiments/shadow?provider=mock-b&percent=100"
for /L %i in (1,1,10) do @curl -s -o nul -X POST http://localhost:8081/v1/chat -H "Content-Type: application/json" -d "{\"prompt\":\"shadow test %i\",\"clientId\":\"c%i\"}"
curl -s http://localhost:8081/metrics | findstr mesh_shadow
```

Expect `mesh_shadow_requests_total{provider="mock-b",result="different"} 10` and the `mesh_shadow_sum` lines. Turn them off with `percent=0`.

### What has been checked, and what has not

- **Run (automated):** the hash spread (10% gets 9% to 11% of 20,000 prompts), the same request always in the same variant, independent shares for canary and shadow,
  the canary going first with the others as failover, a failing canary costing the caller nothing, a shadow that fails or is slow never changing the answer,
  shadow calls not reaching circuit breakers or provider metrics, a full shadow pool dropping calls without holding callers up, tenant and capability rules.
- **Not run:** the compose steps above, until you run them.
- Not done: weights per tenant, an experiment that changes by itself (automatic promotion or rollback), scoring answers.

## Try it

Cache and rate limit (with authentication off, the default):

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

With authentication off, the admin endpoints are open: demos and load tests only. Turn authentication on (see Security) for anything else.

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
| `mesh.routing.assumed-output-tokens` | `256` | output size assumed when estimating cost before a call |
| `mesh.deadline.default-ms` | `0` | deadline for requests that send none (0 = none) |
| `mesh.deadline.max-ms` | `0` | ceiling on any deadline (0 = none) |
| `mesh.instance-id` | host name | name sent as the `X-Served-By` response header |
| `mesh.resilience.timeout-ms` | `1000` | per-attempt timeout |
| `mesh.resilience.max-attempts` | `3` | total tries per provider, including the first |
| `mesh.resilience.initial-backoff-ms` | `100` | backoff before the first retry |
| `mesh.resilience.max-backoff-ms` | `2000` | upper limit on backoff |
| `mesh.breaker.failure-threshold` | `5` | consecutive failed attempts that open a circuit |
| `mesh.breaker.open-ms` | `5000` | how long a circuit stays open before a trial call |
| `mesh.hedge.delay-ms` | `0` | send the request to the second provider too after this many ms (0 = off) |
| `mesh.auth.enabled` | `false` | require an API key (see Security) |
| `mesh.auth.keys` | empty | `tenant:role:sha256hex` entries, comma separated; required when auth is on |
| `mesh.auth.public-paths` | `/metrics` | paths that need no key, comma separated |
| `mesh.mcp.enabled` | `true` | serve the MCP endpoint `/mcp` |
| `mesh.mcp.allowed-origins` | empty | browser origins allowed to call `/mcp`, comma separated |
| `mesh.redis.enabled` | `false` | keep the rate limit and cache in Redis (shared by instances) |
| `mesh.redis.host` / `.port` | `localhost` / `6379` | where Redis is |
| `mesh.adaptive.*` | off | adaptive concurrency limits, see the Phase 6 section |
| `mesh.tracing.*` | off | request spans sent to an OTLP collector, see the tracing section |
| `mesh.idempotency.*`, `mesh.jobs.*` | see section | idempotency keys and background jobs, see the jobs section |
| `mesh.budget.*` | off | per-tenant spend limits, see the budgets section |
| `mesh.canary.*`, `mesh.shadow.*` | off | canary and shadow traffic splitting, see the traffic splitting section |
| `mesh.providers.claude.enabled` | `false` | add the real Claude provider (needs `ANTHROPIC_API_KEY`) |
| `mesh.providers.claude.model` | `claude-haiku-5-5` | model to call |
| `mesh.providers.claude.max-tokens` | `512` | longest reply |
| `mesh.providers.claude.input-usd-per-mtok` / `.output-usd-per-mtok` | `0` | token prices, to get cost figures |
| `mesh.providers.claude.cost` | `2.0` | relative price used by cost-based routing |

## Test

```
mvnw.cmd clean verify
```

CI runs the same build on every push (GitHub Actions), with a Redis service so the Redis integration tests run.
Those tests skip themselves when no Redis is on `localhost:6379`, so the command above works without Redis too.

## License

MIT
