<p align="center"><img src="frontend/public/art/aegis-mark.svg" width="76" alt="AegisFlow logo"></p>

<h1 align="center">AEGISFLOW</h1>
<p align="center"><strong>Distributed Systems Mission Control</strong></p>
<p align="center">Orchestrate complexity. Engineer reliability.</p>
<p align="center"><a href="https://github.com/shriya403/aegisflow/actions/workflows/verify.yml"><img src="https://github.com/shriya403/aegisflow/actions/workflows/verify.yml/badge.svg" alt="Verification workflow status"></a></p>

AegisFlow is a Java 21 distributed workflow orchestration research and engineering project. It combines immutable DAG definitions, durable PostgreSQL coordination, standalone Java workers, scheduling experiments and an interactive React operations console.

![Mission Control](docs/screenshots/02_mission_control.png)

## Quick start

Prerequisites: Git, Docker Desktop (Linux containers on Windows) or Docker Engine with Compose v2, sufficient disk space for Maven/JDK images, and available ports 3000 and 8090.

```sh
git clone https://github.com/shriya403/aegisflow.git
cd aegisflow
docker compose config --quiet
docker compose up --build --wait
```

Open http://localhost:3000 and select **Try demo workspace**. The demo creates an isolated synthetic workspace and launches the seeded ETL workflow. Check health at http://localhost:8090/actuator/health. API and UI bind to loopback by default. No external AI subscription is required.

The clean-source Compose build is a release gate: an earlier managed runner ran out of disk during image extraction. Runtime-stage container checks succeeded; see [container verification](docs/CONTAINER_VERIFICATION.md).

```sh
docker compose ps
docker compose logs --tail=100 backend worker-a worker-b
docker compose down
```

Stopping services preserves the named database volumes. Do not use `down -v` unless you explicitly intend to erase that project's data.

## What to explore

| Surface | Purpose |
| --- | --- |
| [Workflow Studio](docs/screenshots/03_workflow_studio.png) | Compose, validate, version and execute DAGs visually |
| [Execution Inspector](docs/screenshots/04_execution_inspector.png) | Inspect dependency states, attempts, timing and recovery |
| [Scheduler Intelligence](docs/screenshots/05_scheduler_intelligence.png) | Compare five policies under reproducible synthetic workloads |
| [Worker Cluster](docs/screenshots/06_worker_cluster.png) | Observe registered worker processes, capacity and heartbeats |
| [Reliability Lab](docs/screenshots/07_failure_recovery_lab.png) | Exercise bounded failure scenarios in a demo workspace |
| [Observability](docs/screenshots/08_observability.png) | Inspect measured execution metrics and insights |
| [Audit Center](docs/screenshots/09_audit_center.png) | Inspect tenant-scoped operations and events |

## Engineering design

```mermaid
flowchart LR
  UI[React / Nginx] --> API[Spring Boot control plane]
  API --> PG[(PostgreSQL / Flyway)]
  W1[Java worker atlas-01] --> API
  W2[Java worker atlas-02] --> API
  API --> SSE[Durable event stream]
  SSE --> UI
  API --> M[Micrometer / OTLP]
  W1 --> M
  W2 --> M
```

The database is the source of truth. Claims use transactional eligibility checks and fenced leases. Delivery is at least once; external side effects would need their own durable idempotency contract. Authentication uses opaque server-side sessions rather than JWT. The default scheduler is critical-path-aware; FIFO, priority, weighted-fair and resource-aware alternatives are implemented.

## Measured evidence (December 1, 2026)

| Experiment | Recorded outcome |
| --- | --- |
| Distributed black-box scenarios | 12 passed |
| Security boundary scenarios | 13 passed |
| Real worker process loss | Reclaim observed after 6.97 s; completion after 11.47 s |
| Coordinator restart | Seven post-cursor events replayed in order |
| k6 repeated small-load run | 48/48 assertions, 98 HTTP requests, zero failed requests |
| Scheduling experiments | 500 seeded simulations and 100,000 timed selector calls |
| Wide DAG critical-path policy | 3.44% lower mean simulated makespan than FIFO |
| Wide DAG weighted fairness | Weight-adjusted Jain index 0.807 to 0.982 |

These are recorded development experiments, not independently reproduced release certification. Simulation results do not measure production capacity. The process-loss and load experiments ran on one host. See [distributed systems](docs/DISTRIBUTED_SYSTEMS.md), [benchmarks](docs/BENCHMARKS.md) and [research report](docs/RESEARCH_REPORT.md) for conditions and limitations.

## Verification

For a complete isolated release check, use the new cross-platform runner from the repository root (Docker, JDK 21, Node.js and Python must be installed):

```sh
python scripts/verify_release.py
# Also verify Prometheus and Grafana; ports 9090 and 3001 must be free.
python scripts/verify_release.py --observability
```

The runner uses a unique disposable Compose project, UI port 3300 and API port 8390 by default. It fails if the Spring integration tests were skipped and writes a stage-by-stage report under `work/`. Use `--keep-stack` to inspect a failed run. The observability option checks live Prometheus queries and Grafana provisioning; end-to-end trace correlation still needs separate verification. The runner itself awaits a full execution on a Docker-capable machine.

For source-level verification install JDK 21, Node.js 22, npm, Python 3 and Docker. Run from the repository root:

```sh
./mvnw verify
cd frontend
npm ci
npm run lint
npm test
npm run build
cd ..
```

On Windows use `mvnw.cmd verify` instead. With a disposable demo stack running:

```sh
python tests/security_boundaries.py --url http://127.0.0.1:8090
python tests/system_study.py --url http://127.0.0.1:8090
cd frontend
npx playwright install chromium
npm run e2e
```

The [verification workflow](.github/workflows/verify.yml) defines CI checks. See [implementation status](docs/IMPLEMENTATION_STATUS.md) for outstanding release gates. Tests create synthetic records; do not point them at a production installation.

## Repository guide

- `backend/` — control plane, graph analysis, scheduling, state transitions, persistence, security and APIs
- `worker/` — independent Java worker runtime
- `frontend/` — React/TypeScript console, DAG editor and browser tests
- `benchmarks/` — reproducible scheduling research
- `tests/` — black-box distributed and security experiments
- `infrastructure/`, `observability/` — container and telemetry configuration
- `docs/` — engineering evidence and screenshots

Read [architecture](docs/ARCHITECTURE.md), [algorithms](docs/ALGORITHMS.md), [threat model](docs/THREAT_MODEL.md), [demo guide](docs/DEMO_GUIDE.md) and [interview guide](docs/INTERVIEW_GUIDE.md).

## Deployment boundary

This is a research-oriented local platform, not a certified production service. The optional observability profile is not fully runtime-verified. Before exposing it externally, disable demo mode, configure TLS and secure cookies, provision secrets and authenticated monitoring, and validate backup/restore, rate limits, operational isolation and workload capacity. The current dispatcher serializes claims; horizontal scaling and heterogeneous multi-host testing remain engineering extensions.

See [LICENSE](LICENSE).
