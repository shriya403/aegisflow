# Java and distributed systems interview guide

## Resume-ready description

AegisFlow — Java 21, Spring Boot, PostgreSQL, React, TypeScript, Docker. Built a durable DAG-based workflow orchestrator with independent Java workers, fenced leases, retries, tenant-scoped sessions and real-time execution monitoring. Evaluated five scheduling policies over 500 seeded simulations and recorded distributed worker-loss and coordinator-restart experiments.

Use the recorded numbers with their workload conditions. Do not describe the application as production-certified or claim independent verification of unfinished release gates.

## Questions and answers

**Why a DAG?** Dependencies form a directed graph; cycles would make ordinary prerequisite execution impossible. DAG validation and topological layers expose ready work and parallelism.

**DFS vs Kahn?** DFS detects back edges and returns a concrete cycle. Kahn's algorithm consumes zero-indegree nodes to produce a topological order and parallel layers. Both run in expected O(V + E) time and space for adjacency lists and hash-based metadata.

**How is the critical path computed?** Reverse topological dynamic programming computes each node's duration plus the maximum remaining successor duration. This is a lower bound under estimated durations and unlimited capacity, not a guaranteed completion time.

**Why not use one priority queue?** Eligibility depends on worker capabilities, residual CPU/memory/slots and tenant quotas. The implementation scans a bounded snapshot and rechecks eligibility in the claim transaction.

**Why a database-backed lease?** A worker can disappear mid-task. Durable lease deadlines permit recovery without relying on process-local state. Fencing prevents old attempts from committing after reassignment.

**Exactly-once delivery?** No. A handler may perform an external effect and crash before acknowledging it. Submission idempotency deduplicates a command, while effect idempotency must be enforced at the destination.

**How are claims synchronized?** The current dispatcher uses a PostgreSQL advisory lock for selection and a run-row lock for state transitions. This simplifies capacity and quota invariants but limits throughput.

**What deadlock did you find?** The first recorded small-load test exposed a conflict between an exclusive tenant row lock and foreign-key checks during event publication. FOR NO KEY UPDATE allowed the foreign-key key-share check while still serializing submissions. A repeated run recorded zero new deadlocks; this is limited evidence, not a universal guarantee.

**How does the UI recover live events?** The server persists tenant-scoped events with the state transition. SSE resumes from a cursor. Clients can deduplicate event IDs and reload consistent read models.

**Why opaque sessions instead of JWT?** Session digests are persisted with expiry; authorization uses current membership and role. Server-side revocation is straightforward. HTTPS and secure cookie configuration are required for remote use.

**What did the scheduling research show?** Critical-path selection reduced mean simulated makespan for several graph profiles; wide DAGs improved 3.44% compared with FIFO. Weighted fair improved weight-adjusted Jain fairness from 0.807 to 0.982 on the wide profile, with a throughput trade-off. Deep graphs showed no makespan difference.

**How do you scale next?** First profile claim contention and establish repeatable saturation workloads. Evaluate sharded candidate admission or row-level claims with transactional tenant quota reservation; prove invariants using concurrent and crash tests before claiming improved throughput.

## Evidence to review

Read [algorithms](ALGORITHMS.md), [distributed systems](DISTRIBUTED_SYSTEMS.md), [research](RESEARCH_REPORT.md), [threat model](THREAT_MODEL.md) and [architecture](ARCHITECTURE.md) before interviews. Be prepared to explain the actual Java files and tests, not only these summaries.
