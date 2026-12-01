# Architecture and engineering decisions

## Control plane and workers

```mermaid
flowchart TB
  B[Browser / React] -->|Same-origin REST| N[Nginx]
  N --> C[Spring Boot control plane]
  C --> G[DAG validation and versioning]
  C --> E[Execution state machine]
  E --> S[Scheduling and claim transaction]
  G --> P[(PostgreSQL)]
  E --> P
  S --> P
  C -->|Committed events / SSE| B
  W1[Independent worker A] -->|Claim, heartbeat, renew, report| C
  W2[Independent worker B] -->|Claim, heartbeat, renew, report| C
  C --> O[Metrics / trace export]
  W1 --> O
  W2 --> O
```

A modular control plane avoids premature service boundaries. Standalone Java worker processes form the distributed execution data plane. Workers advertise logical capacity and capabilities; PostgreSQL owns workflow definitions, versions, run/task state, attempt history, authorization and replayable events. Redis is not a required component.

## Logical data model

```mermaid
erDiagram
  TENANTS ||--o{ TENANT_MEMBERSHIPS : grants
  USERS ||--o{ TENANT_MEMBERSHIPS : belongs
  TENANTS ||--o{ WORKFLOWS : owns
  WORKFLOWS ||--o{ WORKFLOW_VERSIONS : versions
  WORKFLOW_VERSIONS ||--o{ WORKFLOW_EXECUTIONS : instantiates
  WORKFLOW_EXECUTIONS ||--o{ TASK_EXECUTIONS : contains
  TASK_EXECUTIONS ||--o{ TASK_ATTEMPTS : records
  WORKFLOW_EXECUTIONS ||--o{ EXECUTION_EVENTS : emits
  TENANTS ||--o{ AUDIT_LOGS : records
```

This is a conceptual relationship diagram, not a complete SQL schema. Refer to the Flyway migrations for exact table names, keys and columns. Each run retains the immutable definition version. A task instance has an attempt counter and a fencing value. Lease deadlines and attempt timeouts are distinct.

## Request and execution lifecycle

1. A user validates and publishes a workflow definition. DAG validation rejects cycles and invalid edges.
2. Submission uses a tenant-scoped idempotency key. The execution references a fixed definition version.
3. Dependency analysis identifies eligible tasks. The dispatcher checks capacity, capabilities, priority and quota.
4. A claim transaction records worker assignment, attempt, lease and event together.
5. The worker executes an allowlisted handler, renews ownership and reports a result.
6. Completion revalidates ownership and deadlines before advancing dependencies. Failure can schedule a retry, dead-letter the task, skip dependent work or release an explicit compensation branch.
7. Tenant-scoped events are replayable using the SSE cursor; the UI reloads relevant read models.

## Reliability and consistency

See [distributed systems](DISTRIBUTED_SYSTEMS.md) for the actual recovery sequence, transaction locking and recorded crash tests.

- At-least-once delivery: duplicate effects remain possible if a handler acts before durable acknowledgement.
- Fencing: stale ownership cannot advance the graph.
- Claim serialization: a PostgreSQL advisory lock coordinates selection; run-row locks protect per-run transitions.
- Event ordering: tenant-specific transactional locking prevents cursor gaps from reordered commits.
- No claim of a separate message broker, exactly-once execution, verified transactional outbox relay, or multi-coordinator high availability.

## Decisions and trade-offs

| Decision | Reason | Cost / follow-up |
| --- | --- | --- |
| PostgreSQL-backed coordination | Durability and explicit transactional invariants | Single database and lock contention constrain scale |
| Modular control plane + standalone workers | Clear failure boundary without unnecessary services | Multi-replica control-plane validation remains |
| Bounded candidate window | Limits claim cost | Global ordering is approximate across windows |
| Opaque server-side sessions | Revocation and membership checks | Requires durable session store and secure transport |
| SSE | One-way operational updates and cursor replay | Reconnection and proxy behavior need verification |
| Deterministic scheduling heuristics | Explainable decisions and reproducible study | Not a trained ML predictor |
| Local allowlisted handlers | Safe, repeatable experiments | External adapters require separate security and idempotency design |

## Release and research boundaries

The current evidence supports a single-host multi-process demonstration. The scheduler is not yet a demonstrated large-scale distributed high-availability service. Future work includes concurrent admission without global lock bottlenecks, multi-host experiments, per-task resource enforcement, backup/restore, TLS deployment, full observability verification and controlled external integrations.

See [algorithm complexity](ALGORITHMS.md), [threat model](THREAT_MODEL.md), [benchmarks](BENCHMARKS.md) and [implementation status](IMPLEMENTATION_STATUS.md).
