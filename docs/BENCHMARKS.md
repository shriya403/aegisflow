# Scheduling benchmarks

Two experiments use the Java source that the control plane imports. The discrete-event study measures virtual workload completion under controlled scheduling choices. The selector benchmark measures elapsed JVM time for local scheduling decisions.

## Reproduce on Windows, Linux or macOS

From the repository root with a Java 21 JDK on PATH (or JAVA_HOME) and Python 3.9 or later, run:

```sh
python benchmarks/run_study.py --output benchmarks/local-results
```

Use `python3` on systems that expose that executable. The driver compiles into a temporary directory, runs the Java study twice and writes three CSV files. No Spring server, database, third-party Python modules or network connection is needed for this experiment. Each Java process uses a 64 MiB initial heap and a 256 MiB maximum heap.

| Output | Contents |
| --- | --- |
| simulation.csv | Each profile, seed and policy with all eight simulation metrics |
| summary.csv | Means, makespan sample standard deviation and paired bootstrap intervals |
| selector.csv | Real selector latency and calls per second for each policy |

The checked-in result set used Eclipse Temurin 21.0.12.1 on Linux x86-64. The host exposed three AMD EPYC 9V74 virtual CPUs, a two-CPU cgroup quota and an 8 GiB memory limit. Other work on this shared machine can affect wall-clock results.

## Selector timing

Each call considers the same 128 seeded candidates across three tenants, a single worker snapshot and changing logical eligibility times. Each policy runs 5,000 warm-ups and 20,000 timed calls in one JVM. Returned identifiers contribute to an observable checksum. Quantiles use the nearest-rank method. Throughput includes loop overhead and checksum updates. The fixed policy order, timer overhead, possible JIT/GC activity and single process limit cross-policy inference.

| Policy | p50 μs | p95 μs | p99 μs | Decisions/s |
| --- | ---: | ---: | ---: | ---: |
| FIFO | 1.983 | 4.837 | 8.453 | 288,733 |
| Priority | 1.773 | 2.093 | 3.305 | 444,844 |
| Critical path | 1.823 | 3.004 | 3.425 | 484,635 |
| Weighted fair | 2.704 | 3.916 | 5.308 | 310,799 |
| Resource aware | 2.724 | 4.056 | 4.957 | 331,808 |

These timings cover the pure selection function. Database locks, API transport, actual workflow throughput, contention and recovery latency require a running-stack experiment. They cannot be inferred by multiplying the rates above by worker count.

The comparative study, metric definitions and seed-level observations are in the research report and result files. [Research report](RESEARCH_REPORT.md) · [Selector measurements](../benchmarks/results/selector.csv) · [Simulation trials](../benchmarks/results/simulation.csv) · [Summary](../benchmarks/results/summary.csv)
