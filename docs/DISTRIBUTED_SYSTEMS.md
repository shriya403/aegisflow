# Execution and recovery

## Durable records

A run identifies an immutable definition by the pair `(workflow_id, version)`. PostgreSQL enforces that reference. Every task instance is identified by `(run_id, node_id)`. Attempts append a counter to that key so an observer can distinguish recovery from a second workflow invocation.

The execution table scopes submission keys to a tenant. A client retrying an ambiguous submission should reuse the original key. An intentional replay needs a fresh execution identity. Task delivery and submission idempotency address different failure windows. A worker can perform an effect and crash before the database acknowledges success, so a handler with an external effect would need a durable idempotency contract at its destination. The current demonstration workloads use local handlers.

Task rows carry the current attempt, worker, lease deadline, execution timeout and fencing value. Keeping the execution deadline separate from the lease deadline gives recovery two clocks. A healthy worker may renew ownership of a slow operation, while a task timeout still limits the duration of one attempt. A job with an expired ownership token must lose authority to advance the graph.

## Concurrent claims

Each claim transaction first tries a single PostgreSQL advisory lock. A contending worker releases its request and polls again. The holder computes residual slots, CPU and advertised memory, filters ready tasks against worker capabilities and tenant quotas, then ranks at most 256 candidates. It locks the chosen run row and updates the task only if its status is still `READY`. Assignment, attempt insertion and the lease event commit together.

The run-row lock serializes claims, completion, cancellation and recovery for one graph. A worker report must match the current worker and fencing value, be in a valid state, and arrive before both the task timeout and lease deadline. A task abandoned by the demo laboratory loses renewal and completion authority immediately. PostgreSQL's transaction time governs persisted leases. Clock skew between a worker and database cannot transfer ownership to a stale worker.

This dispatcher deliberately serializes claim selection across the cluster to enforce capacity and tenant quota checks across workers. The advisory lock and bounded candidate window limit dispatch throughput. Sharding the ready queue or introducing row-level parallel claims would require additional per-tenant quota coordination and policy evaluation under concurrency. Worker advertisements describe configured resource budgets. Per-task cgroup enforcement remains an operational extension.

## Failure paths

The dispatcher can repeatedly encounter the same durable task after a worker disappears. A task with attempts left moves to `RETRY_WAIT` and becomes `READY` after the persisted backoff. With attempt number `a`, the delay is `250 × 2^min(a,7)` milliseconds plus jitter in [0, 249] ms. The exhausted attempt records a reason in `dead_letter_tasks`. Normal descendants of a failed prerequisite are skipped. An explicit compensation successor can execute, and the original workflow retains its failed outcome.

```mermaid
sequenceDiagram
    participant A as Worker A
    participant C as Control plane
    participant D as PostgreSQL
    participant B as Worker B
    A->>C: Claim eligible task
    C->>D: Persist attempt and lease
    C-->>A: Task and ownership token
    Note over A: Process exits during execution
    C->>D: Sweep expired lease under run lock
    C->>D: End old attempt and persist retry delay
    C->>D: Make retry eligible
    B->>C: Claim eligible task
    C->>D: Persist new attempt and token
    B->>C: Report completion with new token
    C->>D: Advance dependencies and record events
```

Manual pause gates new work. A running task may settle during the pause, and the dependency evaluation continues after resume. An execution deadline can still expire while paused. Cancellation closes active attempts, clears ownership and settles outstanding tasks so a late report cannot dispatch children. The test suite measures this property beyond the original execution delay.

## Event replay

State changes and their events share a transaction. For each tenant, the writer acquires a PostgreSQL transaction-scoped advisory lock before allocating an event ID. This prevents a slow prior commit from appearing behind a cursor already delivered to a client. Workers and clients have no need for a global ordering across tenants. The stream reads committed rows by ascending ID, periodically checks the session digest, and resumes after the supplied `Last-Event-ID`. Consumers can deduplicate using that ID when a network failure leaves delivery uncertain. Execution inspection uses a repeatable-read snapshot to return mutually consistent task, attempt and event histories.

## Black-box study

The acceptance study uses the same HTTP endpoints as the browser. It creates two disposable demo tenants, persists small synthetic graphs, submits commands concurrently and polls durable executions. It requires a running control plane, PostgreSQL and at least two free worker slots. Each invocation creates new records so repeated experiments remain independently inspectable. Use a disposable local installation.

```sh
python3 tests/system_study.py --url http://127.0.0.1:3000 --clients 4 --report study.json
```

On Windows with Python Launcher, replace `python3` with `py -3`. The runner exits with status 1 when an assertion fails. It records only synthetic execution IDs, aggregate measurements, event types and host information. Authentication cookies stay in process memory.

| Check | Observable acceptance condition |
| --- | --- |
| Manual gate | A paused approval blocks the successor, a resumed approval succeeds, and invalid transitions receive 409. |
| Compensation and timeout | An exhausted source releases its compensation and skips an ordinary successor. A separate overlong task records a timeout and dead letter. |
| Immutable versions and replay | Editing with a stale base version receives 409. A fresh launch uses the revision. An older run and its replay both use the original definition. |
| SSE reconnection | A client backfills a persisted event, disconnects, then resumes from its ID while both tenants publish. Cursor ordering and tenant isolation hold across the reconnect. |
| Concurrent idempotent submission | Clients start together and submit one workflow with the same key. Every response identifies one execution, and its healthy task finishes on attempt one. |
| Fan-out and fan-in | At least two of four independent delays are observed running simultaneously. The join can advance only once all four parents succeed. |
| Retry and exhaustion | A synthetic transient handler succeeds on attempt two. A separate workflow with a budget of one fails and records a dead-lettered task. |
| Abandoned lease | The lab interrupts an active lease, a second attempt appears, then the task succeeds. The report includes time from acknowledged injection to observed reclaim and completion. |
| Cancellation race | Cancelling a running delay cancels the graph. After the original handler duration, no successor has started and the execution is still cancelled. |
| Concurrent distinct commands | Each client submits a unique key for the same definition. All executions succeed with exactly one observed attempt each. |
| Concurrent tenants | Two authenticated tenants submit identical work at one barrier. The report breaks out creation-to-start and execution-duration samples by tenant using persisted timestamps. |

The separate `tests/security_boundaries.py` suite exercises cross-tenant reads, commands and feeds, invalid permissions, input rejection and session revocation.

The submitting machine's monotonic clock measures request latency and end-to-end elapsed time. Polling adds observation lag and itself consumes API capacity. Nearest-rank percentiles describe the finite sample. Four submissions yield a p95 and p99 equal to the slowest observation, so the report is a correctness and small-load measurement. Estimating service tail latency requires sustained load and larger samples.

The additional k6 scenario runs 24 submissions across four virtual users. It reports HTTP request metrics and a workflow round-trip trend that includes queueing, execution and polling. k6 checks make a failed execution or rejected submission fail the scenario.

```sh
k6 run tests/submission.k6.js
```

### Terminating a real worker

With an executable worker JAR and a disposable running control plane, set `WORKER_SECRET_FILE` to a local file containing that control plane's worker credential. Run:

```sh
python3 tests/worker_crash.py --url http://127.0.0.1:8090 --jar worker/target/worker-1.0.0.jar --report worker-crash.json
```

The fixture advertises 16,384 MB of logical memory and requests that budget on one delay task. Ordinary local workers advertise less. The harness starts a one-slot Java worker, observes it running attempt one, kills **that child process**, starts a replacement with a distinct identity, and waits for attempt two. It verifies the worker identities and persisted terminal state. It cleans up both test children. The elapsed interval includes replacement startup, remaining lease time, maintenance polling, retry backoff and HTTP observation. It measures loss of one worker process on one machine.

### Inspecting PostgreSQL contention

During a larger load run, sample this read-only query from a second connection to the same database. Record the sampling interval, active client count and samples containing lock waits. Compare `deadlocks` before and after the experiment. These counters are shared by all traffic to the database. A zero lock-wait sample can miss a short wait.

```sql
SELECT clock_timestamp() AS sampled_at,
       count(*) FILTER (WHERE state = 'active' AND pid <> pg_backend_pid()) AS active_backends,
       count(*) FILTER (WHERE wait_event_type = 'Lock') AS waiting_on_lock,
       (SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()) AS deadlocks
FROM pg_stat_activity
WHERE datname = current_database();
```

### Live workload profiles

Run four fixed graph shapes through actual workers. The `small` and `deep` graphs are chains of three and 24 tasks. The `wide` graph has 22 parallel lanes between a source and sink. The `mixed` graph has 16 tasks, seeded dependencies and three priorities. A local seeded generator chooses 80–200 ms task durations. Runs submit one graph at a time with the same definition for each repeated measurement.

```sh
python3 tests/workload_profiles.py --seed 1807 --repeats 3 --report workload-profiles.json
```

The report uses PostgreSQL timestamps for workflow makespan, ready-to-first-lease latency and assigned slot time. Its slot utilization estimate divides summed task assignment durations by the product of makespan and the online, non-draining slot count at study start. For synthetic delays, assigned-slot occupancy and CPU utilization measure different things. Concurrent traffic or a changing fleet also affects this estimate.

## Recorded live results

The checked-in runs used a single Linux 6.18.64 x86-64 Cloud machine with an AMD EPYC 9V74 host processor, three CPUs visible to the process, a two-CPU cgroup quota and an 8 GiB memory ceiling. PostgreSQL 16.16, the Java 21 Spring control plane, two Java workers, and the clients shared the machine. Each worker advertised four slots, four logical CPU units and 2,048 MB. The active dispatch policy was `CRITICAL_PATH`. CPU-unit advertisements are admission parameters. Per-handler CPU measurements and cross-machine network measurements remain future experiments.

The 12 distributed scenarios passed. Four of four independent delay tasks were observed running simultaneously. Four clients submitting one idempotency key obtained one execution and one attempt. A simulated abandonment took 7.05 s from injection to observed reclaim and 10.16 s to observed completion. A separate real process test killed the owning worker with SIGKILL. A replacement with a different identity claimed attempt two after 6.97 s and completed after 11.47 s with a six-second configured lease. [Distributed measurements](../tests/results/system-study.json) · [Process-kill measurements](../tests/results/worker-crash.json)

### Load and contention

The first four-user, 24-iteration k6 run completed every workflow, yet PostgreSQL recorded three deadlocks. A submission transaction held an exclusive tenant row lock while waiting for the tenant event-ordering lock. An event writer held the latter and needed a foreign-key key-share lock on the same tenant row. PostgreSQL aborted a transaction to break each cycle. The resulting delays were visible in client latency even though the workflows eventually completed.

Changing the submission guard to `FOR NO KEY UPDATE` kept concurrent submissions serialized while allowing foreign-key checks. A second run recorded zero new deadlocks. The sampler observed one lock wait in 14 samples. The load client issued 98 HTTP requests with zero failed requests and passed 48/48 assertions. Its 24 workflows completed at 5.56 iterations/s. Observed workflow round-trip latency was 583 ms at p50, 985 ms at p95, and 1,075 ms at p99. These percentiles include 250 ms completion polling. Each variant ran once while other development traffic shared the machine. The before/after provides a reproduction and a regression check for the lock order. A causal throughput comparison would require repeated randomized trials on isolated compute. [Initial k6 measurement](../tests/results/k6-before-fix.json) · [Initial database measurement](../tests/results/postgres-before-fix.json) · [Repeated k6 measurement](../tests/results/k6-burst.json) · [Repeated database measurement](../tests/results/k6-postgres.json)

To run the same check with a local Compose stack, identify its PostgreSQL container with `docker compose ps -q postgres`, then supply that container ID. The sampler requires the Docker CLI and the k6 executable. Sampling every 250 ms plus the query round-trip adds observable load. The command exits with failure if k6 fails any threshold or the database records a new deadlock.

```sh
python3 tests/load_study.py --database-container CONTAINER_ID --report-dir work/live-load
```

### Graph-shape measurements

Each cell summarizes three runs of one fixed definition under the same policy, with random seed 1807. The waiting-time column gives the median of the per-run p95 ready-to-first-lease times. The occupancy column gives the median of per-run estimates across eight available slots. [Profile measurements and run IDs](../tests/results/workload-profiles.json)

| Graph | Tasks | Median makespan | Median p95 ready wait | Median assigned-slot occupancy |
| --- | ---: | ---: | ---: | ---: |
| Small chain | 3 | 812 ms | 151 ms | 8.3% |
| Deep chain | 24 | 6,785 ms | 210 ms | 8.9% |
| Wide fan-out and join | 24 | 1,907 ms | 1,224 ms | 27.1% |
| Mixed dependencies and priorities | 16 | 1,020 ms | 295 ms | 31.5% |

The wide graph shared the eight slots among 22 parallel lanes and showed a longer ready queue than the deep chain. The deep graph only exposed one task at a time. The number of samples and shared host limit generalization. The scheduling simulator and its controlled policy comparisons are documented in the research report.


### Coordinator restart and stale acknowledgements

The isolated restart exercise starts its own PostgreSQL 16 container with a temporary data directory, a Java control plane and two protocol clients acting as workers. Both clients race to claim the only task. The test kills the control-plane process after worker A starts the task and launches a fresh JVM against the same database. It validates the second lease, submits late messages carrying the first token, retries an already committed completion, and reconnects to SSE using the cursor saved before the crash. The harness removes its temporary database at the end.

```sh
python3 tests/coordinator_restart.py --report work/coordinator-restart.json
```

Exactly one of two simultaneous claims obtained attempt one. After SIGKILL, the fresh control plane became healthy in 7.90 s and the replacement claimed attempt two 8.51 s after the crash. The stale renewal, stale completion and duplicate final acknowledgement each received HTTP 409. PostgreSQL retained both attempt outcomes (`LEASE_EXPIRED`, `SUCCEEDED`). The resumed stream replayed all seven post-cursor events in order. These two worker protocol clients are fixtures. The separate worker-loss study above uses real worker JVMs. [Isolated restart evidence](../tests/results/coordinator-restart.json)
