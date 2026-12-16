### ModelMesh load test

- slow tail: mock-a:0.05:800 (provider:share of calls:ms)
- hedging: on, after 150 ms
- hedges fired: 272, won by the second provider: 272
- workers: 32, measured window: 30 s (after 3 s warmup)
- requests: 9591  succeeded: 9591  failed: 0  (100.00% success)
- throughput: 320 req/s
- latency ms: p50=123.3  p95=139.1  p99=282.4  max=299.4
- served by: {mock-a=4554, mock-b=5037}
- requests that failed over to another provider: 0
