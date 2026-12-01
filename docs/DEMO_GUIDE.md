# Demonstration guide

## Preflight

Start Docker Desktop or Docker Engine and run from the repository root:

```sh
docker compose up --build --wait
docker compose ps
```

Check http://localhost:8090/actuator/health and open http://localhost:3000. The local configuration enables demo workspaces. Use only disposable synthetic data for failure experiments. If a build fails, inspect the first failing stage and available Docker disk space; a previous managed runner exhausted storage during Maven image extraction.

## Five-minute walkthrough

| Time | Action | Explain |
| --- | --- | --- |
| 0:00–0:40 | Open welcome page; select Try demo workspace | A Java control plane with independent workers and a durable database |
| 0:40–1:30 | Overview and Execution Inspector | Live backend state, task attempts, dependency order, execution timeline |
| 1:30–2:20 | Workflow Studio; select a seeded workflow and Validate | DFS cycle detection, Kahn topological layers and critical path |
| 2:20–3:10 | Worker Cluster | Heartbeat, capacity, assignment and logical resource admission |
| 3:10–4:15 | Reliability Lab; launch Worker loss and interrupt the active imagery lease when enabled | Lease expiry, backoff, fencing and reassignment; wait for actual persisted results |
| 4:15–5:00 | Scheduler Intelligence; Compare policies | Identical seeded workloads; makespan and fairness trade-offs; simulation is not a load test |

If the reliability run takes longer than the allotted segment, extend the demonstration rather than claiming success before the state is terminal.

## Ten-minute deep dive

Follow the five-minute walkthrough, then inspect a run's version, attempts and event history. Show workflow versioning and replay; demonstrate a manual approval in the release pipeline. Explain the PostgreSQL transaction boundary and the duplicate-side-effect limitation. Open the audit center and the research report. Describe the observed deadlocks and the change to FOR NO KEY UPDATE. End with the current release gates and scaling limitations.

## Seeded examples

- Data engineering ETL — parallel validation/enrichment and join.
- Order fulfillment — independent payment validation and inventory processing.
- Transaction review — conditional route and manual approval.
- Release pipeline — flaky task retry and approval.
- Disaster response mapping — synthetic imagery delay and parallel reports, suitable for lease-loss experiments.

## Evidence and screenshots

[Landing](screenshots/01_landing_page.png) · [Overview](screenshots/02_mission_control.png) · [Studio](screenshots/03_workflow_studio.png) · [Inspector](screenshots/04_execution_inspector.png) · [Scheduler](screenshots/05_scheduler_intelligence.png) · [Cluster](screenshots/06_worker_cluster.png) · [Lab](screenshots/07_failure_recovery_lab.png)

Reference screenshots are committed snapshots; demonstrate the running application for live evidence.

## Troubleshooting

- Ports occupied: set UI_PORT and API_PORT in your local environment or .env, then restart. Set AEGIS_E2E_URL to match the UI when testing.
- Docker storage failure: inspect Docker Desktop disk allocation and `docker system df`. Do not delete unrelated images or volumes automatically.
- Backend unavailable: inspect `docker compose ps` and `docker compose logs --tail=150 backend postgres`.
- No workers: inspect `docker compose logs --tail=150 worker-a worker-b`.
- Browser test failure: use the private Playwright trace; it can include test session credentials.

Stop the stack with `docker compose down`; named volumes are retained.
