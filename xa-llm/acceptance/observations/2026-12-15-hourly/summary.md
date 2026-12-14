## XA LLM · hourly
2026-12-14T17:13:29.792738+00:00 · xa-llm-v1

Run **completed** · Evidence **complete** · Stage complete

### Quality

| Group | Passed | Correct | Tools | Complete streams | Coverage |
|---|---|---|---|---|---|
| Flash | 3/4 | 3/4 | 8/8 | 8/8 | 4/4 |
| coding | 1/2 | 1/2 | 4/4 | 4/4 | 2/2 |
| reconciliation | 2/2 | 2/2 | 4/4 | 4/4 | 2/2 |
| natural | 3/4 | 3/4 | 8/8 | 8/8 | 4/4 |

### Standardized cost (CNY)

Total 0.00966696 · per success 0.00322232 · failed tasks 0.00231624 · usage 8/8

- coding · 0.00459648 CNY
- reconciliation · 0.00507048 CNY
- natural · 0.00966696 CNY

### Cache

| Segment | Read / input tokens | Hit | Observed |
|---|---|---|---|
| overall | 1024 / 3781 | 27.1% | 8/8 |
| first | 512 / 1574 | 32.5% | 4/4 |
| followUp | 512 / 2207 | 23.2% | 4/4 |
| same | 0 / 0 | unknown | 0/0 |
| cross | 512 / 2207 | 23.2% | 4/4 |

### Scheduling and reference probes

- Deployment baseline · Runtime 4.23.0 · Host 4.22.0
- deepseek-direct/1 · 4 executions
- deepseek-direct/2 · 4 executions
- qwen3-0.6b · complete
- qwen3-1.7b · complete

### Tasks

- T01 · pagination · natural · passed
- T02 · batch-partition · natural · expression_rejected
- T03 · partial-refund · natural · passed
- T04 · split-payment · natural · passed

### Budget

- deepseek-flash · 8/8
- qwen3-0.6b · 1/1
- qwen3-1.7b · 1/1
