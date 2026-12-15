# XA LLM Streaming Performance

Commit cb096ff20c2a17e0a384db974a20da596a7b3787 · release · 12th Gen Intel(R) Core(TM) i7-12700H
Direct calibration up to 1250/s. Highest stable main rate 250.
Stable requires three achieved windows. QPS counts verified stops in the window.

## 1,000/s main challenge

- Repeat 1 **saturated** · 294.00/s · 29.40% · 30000/30000 submitted, 8821 reached origin, 8821 receipts, 8821 complete after drain. Outcomes {'runtime_429': 21132, 'complete': 8821, 'http_504_no_binding_observed': 45, 'http_502_no_binding_observed': 2}. Validity issues [].
  model-a 142.73/s, 4282/15000 complete · model-b 151.27/s, 4539/15000 complete
- Repeat 2 **saturated** · 300.33/s · 30.03% · 30000/30000 submitted, 9011 reached origin, 9011 receipts, 9011 complete after drain. Outcomes {'runtime_429': 20957, 'complete': 9011, 'http_504_no_binding_observed': 32}. Validity issues [].
  model-a 146.67/s, 4400/15000 complete · model-b 153.67/s, 4611/15000 complete
- Repeat 3 **saturated** · 291.93/s · 29.19% · 30000/30000 submitted, 8759 reached origin, 8759 receipts, 8759 complete after drain. Outcomes {'complete': 8759, 'runtime_429': 21220, 'http_504_no_binding_observed': 21}. Validity issues [].
  model-a 140.60/s, 4233/15000 complete · model-b 151.33/s, 4526/15000 complete

## Individual windows

|Case|Rep|Verdict|Planned|Submitted|Verified/s¹|Cohort success|p99 ms|CPU ms/success|Redis/success|Limits|
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---|
|direct-1250|1|achieved|25000|25000|1249.90|100.00%|10.571|—|—||
|sdk-control|1|achieved|250|250|24.80|100.00%|258.109|45.427|79.034||
|light-control|1|achieved|250|250|25.10|100.00%|218.814|34.001|80.263||
|stream-100|1|achieved|3000|3000|100.00|100.00%|209.977|12.337|60.622||
|stream-250|1|achieved|7500|7500|249.83|100.00%|213.463|8.623|57.297||
|stream-500|1|saturated|15000|15000|311.30|62.21%|910.261|8.431|65.085|http_504_no_binding_observed, runtime_429|
|stream-1000|1|saturated|30000|30000|294.00|29.40%|885.678|10.512|64.501|http_502_no_binding_observed, http_504_no_binding_observed, runtime_429|
|default-ingress-100|1|saturated|3000|3000|30.03|30.00%|213.409|25.190|75.629|gateway_429|
|expanded-candidates-500|1|saturated|15000|15000|342.33|68.49%|456.395|10.038|60.224|runtime_429|
|expanded-candidates-1000|1|saturated|30000|30000|344.33|34.43%|467.216|9.368|58.076|runtime_429|
|stream-250|2|achieved|7500|7500|250.17|100.00%|213.814|9.783|57.298||
|stream-500|2|saturated|15000|15000|314.43|62.86%|870.006|8.351|64.081|http_504_no_binding_observed, runtime_429|
|stream-1000|2|saturated|30000|30000|300.33|30.04%|918.285|10.255|63.642|http_504_no_binding_observed, runtime_429|
|stream-100|2|achieved|3000|3000|100.23|100.00%|209.376|7.720|60.327||
|default-ingress-100|2|saturated|3000|3000|30.03|30.00%|209.526|22.347|75.406|gateway_429|
|expanded-candidates-500|2|saturated|15000|15000|341.80|68.33%|459.353|9.632|60.325|runtime_429|
|expanded-candidates-1000|2|saturated|30000|30000|349.67|34.97%|497.705|9.144|58.713|runtime_429|
|stream-500|3|saturated|15000|15000|313.33|62.67%|675.471|11.812|62.913|runtime_429|
|stream-1000|3|saturated|30000|30000|291.93|29.20%|803.658|13.502|62.343|http_504_no_binding_observed, runtime_429|
|stream-100|3|achieved|3000|3000|100.23|100.00%|212.803|9.552|60.483||
|stream-250|3|achieved|7500|7500|249.70|100.00%|212.947|7.318|57.104||
|default-ingress-100|3|saturated|3000|3000|30.03|30.00%|213.185|26.488|75.974|gateway_429|
|expanded-candidates-500|3|saturated|15000|15000|327.87|65.61%|419.630|12.472|59.197|runtime_429|
|expanded-candidates-1000|3|saturated|30000|30000|334.33|33.44%|527.761|11.411|58.101|runtime_429|

¹ Direct rows count client completions only. Invalid windows are excluded from comparisons.
CPU includes Runtime and Hosts. The cohort includes drain. All failed attempts consume resources.

## Changes from comparable scheduled runs

Matching records 0. Exclusions {}. History retrieval incomplete False.
Insufficient comparable history.
