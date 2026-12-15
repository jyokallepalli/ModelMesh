### ModelMesh failure test

- workers: 32, measured window: 30 s (after 3 s warmup)
- requests: 9246  succeeded: 9246  failed: 0  (100.00% success)
- throughput: 308 req/s
- latency ms: p50=124.3  p95=137.9  p99=142.6  max=283.6
- served by: {mock-a=3350, mock-b=5896}
- requests that failed over to another provider: 1273
- mock-a down from t=10s to t=20s

| second | ok | failed |
|---|---|---|
| 0 | 325 | 0 |
| 1 | 338 | 0 |
| 2 | 334 | 0 |
| 3 | 341 | 0 |
| 4 | 341 | 0 |
| 5 | 341 | 0 |
| 6 | 334 | 0 |
| 7 | 335 | 0 |
| 8 | 345 | 0 |
| 9 | 337 | 0 |
| 10 | 233 | 0 |
| 11 | 249 | 0 |
| 12 | 253 | 0 |
| 13 | 234 | 0 |
| 14 | 256 | 0 |
| 15 | 255 | 0 |
| 16 | 254 | 0 |
| 17 | 235 | 0 |
| 18 | 258 | 0 |
| 19 | 256 | 0 |
| 20 | 322 | 0 |
| 21 | 344 | 0 |
| 22 | 334 | 0 |
| 23 | 340 | 0 |
| 24 | 339 | 0 |
| 25 | 337 | 0 |
| 26 | 342 | 0 |
| 27 | 339 | 0 |
| 28 | 339 | 0 |
| 29 | 340 | 0 |
