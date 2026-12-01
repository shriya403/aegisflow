# Scheduling heterogeneous DAGs

## Research question and hypotheses

How do critical-path, priority and resource-aware selection affect makespan, throughput and tenant service shares relative to FIFO? A fifth policy explicitly prioritizes weighted service fairness. Critical-path selection should matter most when parallel branches compete for workers. Resource packing could increase slot use when memory or CPU fits constrain admission. Weighted service allocation could improve short-horizon fairness at the cost of delaying a critical branch. A deep graph with ample provisioned capacity serves as a control where ranking should have little effect.

## Experimental design

The independent variables are scheduling policy, workload profile and workload seed. Each of 20 fixed seeds generates a 72-task batch of three tenant DAGs. All five policies receive identical inputs for each seed and profile, yielding 500 simulation runs. The seeds are the first 20 primes, from 2 through 71. Varying the seed changes task durations, priorities, resource requests, layer widths and eligible first-attempt failures.

Every batch arrives at time zero. Balanced DAGs have layers up to four tasks wide. Deep DAGs consist of three chains. Wide DAGs fork from a root and join at a sink. Mixed-tenant batches assign tasks in a 3:2:1 ratio. Failure batches use balanced layers with a deterministic first failure for task zero and a 1-in-8 draw for each remaining task. A failed attempt consumes its full duration, waits 250 ms, then succeeds on its second attempt. The same failure schedule applies to every policy within a trial.

Each simulated worker has three slots. The first and third have six cores and 2048 MiB each, the middle worker has four cores and 1536 MiB. Each task requests one to four cores and 64–1024 MiB, has a priority from zero to nine, and takes 120–1800 simulated milliseconds. Admission has a shared per-tenant limit of eight concurrent tasks. Weights for Atlas, Boreal and Cirrus are 1, 2 and 1. The deterministic placement loop visits workers in identifier order.

## Outcomes

| Workload | FIFO mean makespan, s | Critical path vs FIFO | Resource aware vs FIFO | Priority vs FIFO | Weighted fair vs FIFO |
| --- | ---: | ---: | ---: | ---: | ---: |
| Balanced | 15.453 | −2.21% | +1.36% | +4.51% | +3.42% |
| Deep | 25.346 | 0.00% | 0.00% | 0.00% | 0.00% |
| Wide | 13.328 | −3.44% | −2.87% | +1.84% | +2.60% |
| Mixed tenant | 19.341 | −3.68% | +0.10% | −0.76% | +2.17% |
| Failure | 20.052 | −3.56% | −1.38% | +0.60% | −0.17% |

Percentages are arithmetic means of within-seed percentage changes. On wide graphs, the paired percentile bootstrap interval for critical path was −5.41% to −1.58%, and for resource aware it was −4.91% to −0.72%. Wide FIFO makespan had a sample standard deviation of 1.144 s across seeds. Bootstrap estimates use 2,000 resamples of the 20 paired outcomes with replacement and random seed 73. Intervals describe the model's variation across sampled workloads. Multiple comparisons are exploratory.

On wide graphs, weighted fair raised the mean weight-adjusted Jain index from 0.807 to 0.982, while mean throughput fell from 5.441 to 5.312 tasks/s. Critical path reached 5.635 tasks/s but increased mean p95 task wait from 8.915 s to 10.009 s. A policy that completes the batch sooner can still keep some ready tasks waiting longer. Deep workloads had zero queue wait under every policy in this configuration, explaining their equal makespans. In failure workloads the mean retry rate was 12.29% for every policy, as expected when injected failures are held constant.

## Metric definitions

- Makespan is the last successful completion time minus batch arrival. Average workflow completion is the mean finish time of the three tenant DAGs.
- P95 wait takes each logical task's total time ready before dispatch across all attempts, then reports the nearest-rank 95th percentile. Backoff and unmet dependencies are excluded.
- Throughput is the number of succeeded logical tasks divided by makespan in seconds. Slot utilization divides total attempt slot-time, including failed attempts, by provisioned slot-time.
- Retry rate divides extra attempts by all attempts. Deadline violations count tenant DAGs finishing later than twice their initial critical duration.
- Fairness uses Jain's index on service divided by configured tenant weight, measured halfway through that run's makespan. In-flight service is clipped to the observation window. One means equal weight-normalized service. Completed or dependency-blocked tenants can reduce the index, so it also reflects demand.

## Threats to validity and further experiments

The workloads are synthetic, simultaneous and bounded. The scheduler knows task durations exactly, worker order is fixed, the fairness horizon changes with makespan, and no network delays or storage contention enter virtual time. Real control-plane admission also has a finite candidate snapshot. The experiment does not estimate production failure probability, absolute service capacity, claim latency or PostgreSQL lock behavior.

Repeat with staggered arrivals, inaccurate runtime estimates, bursty tenants, saturation sweeps and an equal-wall-time fairness horizon. A deployment study should replay fixed definitions through independent workers and separately record API latency, claim contention, queue wait, observed worker loss and recovery latency. The local selector timing provides a smaller measured baseline for interpreting that work. [Reproduction and machine details](BENCHMARKS.md) · [All paired outcomes](../benchmarks/results/summary.csv)
