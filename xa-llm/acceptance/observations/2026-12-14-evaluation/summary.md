## XA LLM · experiment
2026-12-14T14:49:37.128658+00:00 · xa-llm-v1

Run **completed** · Evidence **complete** · Stage complete

### Quality

| Group | Passed | Correct | Tools | Complete streams | Coverage |
|---|---|---|---|---|---|
| Flash | 15/18 | 15/18 | 36/36 | 36/36 | 18/18 |
| coding | 6/9 | 6/9 | 18/18 | 18/18 | 9/9 |
| reconciliation | 9/9 | 9/9 | 18/18 | 18/18 | 9/9 |
| cross | 5/6 | 5/6 | 12/12 | 12/12 | 6/6 |
| natural | 5/6 | 5/6 | 12/12 | 12/12 | 6/6 |
| same | 5/6 | 5/6 | 12/12 | 12/12 | 6/6 |

### Standardized cost (CNY)

Total 0.04553784 · per success 0.00303586 · failed tasks 0.00705672 · usage 36/36

### Cache

| Segment | Read / input tokens | Hit | Observed |
|---|---|---|---|
| overall | 4096 / 17271 | 23.7% | 36/36 |
| first | 2048 / 7161 | 28.6% | 18/18 |
| followUp | 2048 / 10110 | 20.3% | 18/18 |
| same | 640 / 3370 | 19.0% | 6/6 |
| cross | 1408 / 6740 | 20.9% | 12/12 |

### Scheduling and reference probes

- deepseek-direct/2 · 20 executions
- deepseek-direct/1 · 16 executions

### Tasks

- T01 · pagination · same · passed
- T02 · pagination · cross · passed
- T03 · pagination · natural · passed
- T04 · tiered-pricing · same · passed
- T05 · tiered-pricing · natural · passed
- T06 · tiered-pricing · cross · passed
- T07 · batch-partition · cross · test_failed
- T08 · batch-partition · same · test_failed
- T09 · batch-partition · natural · test_failed
- T10 · partial-refund · cross · passed
- T11 · partial-refund · natural · passed
- T12 · partial-refund · same · passed
- T13 · duplicate-events · natural · passed
- T14 · duplicate-events · same · passed
- T15 · duplicate-events · cross · passed
- T16 · split-payment · natural · passed
- T17 · split-payment · cross · passed
- T18 · split-payment · same · passed

### Budget

- deepseek-flash · 36/36
