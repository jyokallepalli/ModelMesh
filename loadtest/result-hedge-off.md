### ModelMesh load test

- slow tail: mock-a:0.05:800 (provider:share of calls:ms)
- hedging: off
- workers: 32, measured window: 30 s (after 3 s warmup)
- requests: 8354  succeeded: 8354  failed: 0  (100.00% success)
- throughput: 278 req/s
- latency ms: p50=123.2  p95=139.1  p99=811.8  max=821.7
- served by: {mock-a=4177, mock-b=4177}
- requests that failed over to another provider: 0
