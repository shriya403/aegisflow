#!/usr/bin/env python3
"""Black-box reliability experiments for a running, disposable local AEGISFLOW stack."""

import argparse
import concurrent.futures
import datetime
import http.cookies
import dataclasses
import json
import math
import os
import platform
import statistics
import sys
import threading
import time
import uuid
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, build_opener, ProxyHandler

OPENER = build_opener(ProxyHandler({}))
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED"}


class CheckFailed(Exception):
    """The public API or a persisted workflow violated a test expectation."""


def require(condition, explanation):
    if not condition:
        raise CheckFailed(explanation)


def elapsed_ms(start):
    return round((time.monotonic() - start) * 1000, 2)


def percentile(samples, percent):
    return sorted(samples)[math.ceil(len(samples) * percent / 100) - 1]


def describe(samples):
    return {
        "sample_count": len(samples),
        "p50_ms": percentile(samples, 50),
        "p95_ms": percentile(samples, 95),
        "p99_ms": percentile(samples, 99),
        "mean_ms": round(statistics.mean(samples), 2),
    }


def host_details():
    def read(path):
        try:
            return Path(path).read_text().strip()
        except OSError:
            return None

    return {
        "os": platform.platform(),
        "architecture": platform.machine(),
        "python": platform.python_version(),
        "logical_cpus_visible": len(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else os.cpu_count(),
        "cpu_quota_period_us": read("/sys/fs/cgroup/cpu.max"),
        "memory_limit_bytes": read("/sys/fs/cgroup/memory.max"),
    }


@dataclasses.dataclass
class Reply:
    status: int
    data: object
    duration_ms: float
    cookies: str


class Api:
    def __init__(self, base, headers=None):
        self.base = base.rstrip("/")
        self.headers = headers or {}

    def request(self, method, path, body=None, headers=None, expected=(200,)):
        payload = None if body is None else json.dumps(body).encode()
        request = Request(
            self.base + path,
            method=method,
            data=payload,
            headers={"Content-Type": "application/json", **self.headers, **(headers or {})},
        )
        start = time.monotonic()
        try:
            response = OPENER.open(request, timeout=15)
        except HTTPError as exc:
            response = exc
        with response:
            raw = response.read()
            status = response.status
            cookie = http.cookies.SimpleCookie()
            for header in response.headers.get_all("Set-Cookie", []):
                cookie.load(header)
        require(status in expected, f"{method} {path} returned HTTP {status}, expected {expected}")
        if not raw:
            data = None
        else:
            try:
                data = json.loads(raw)
            except (ValueError, UnicodeDecodeError):
                data = raw.decode(errors="replace")
        return Reply(status, data, elapsed_ms(start), "; ".join(f"{c.key}={c.value}" for c in cookie.values()))


def burst(count, operation):
    """Synchronize client starts. Timings include loopback HTTP and backend processing."""
    gate = threading.Barrier(count)
    def invoke(index):
        gate.wait(timeout=10)
        return operation(index)
    with concurrent.futures.ThreadPoolExecutor(max_workers=count) as pool:
        return list(pool.map(invoke, range(count)))


def until(description, probe, predicate, timeout, interval=0.15):
    end = time.monotonic() + timeout
    while True:
        observation = probe()
        if predicate(observation):
            return observation
        if time.monotonic() >= end:
            raise CheckFailed(f"timed out after {timeout}s waiting for {description}")
        time.sleep(interval)


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:3000", help="Origin serving /api/v1")
    parser.add_argument("--clients", type=int, default=4, choices=range(2, 17), metavar="2..16")
    parser.add_argument("--timeout", type=int, default=90, help="Maximum seconds to wait for a run")
    parser.add_argument("--only", choices=[check.__name__ for check in CHECKS], help="Run one named check")
    parser.add_argument("--report", type=Path, help="Write a JSON report to this path")
    args = parser.parse_args()
    if urlsplit(args.url).hostname not in {"localhost", "127.0.0.1", "::1"}:
        parser.error("the disposable-stack study expects a loopback URL")
    if not 1 <= args.timeout <= 600:
        parser.error("--timeout must be between 1 and 600 seconds")
    return args

OK_WRITE = (200, 201, 202, 204)


def authenticate(public):
    result = public.request("POST", "/auth/demo", {}, expected=OK_WRITE)
    require(result.cookies, "demo session returned no authentication cookie")
    return Api(public.base, {"Cookie": result.cookies})


def node(key, kind="DELAY", duration=250, attempts=3):
    return {"id": key, "type": kind, "durationMs": duration, "maxAttempts": attempts, "priority": 0}


def workflow(api, label, nodes, pairs):
    definition = {
        "name": f"Study {label} {uuid.uuid4().hex[:8]}",
        "nodes": nodes,
        "edges": [{"from": source, "to": target} for source, target in pairs],
    }
    return api.request("POST", "/workflows", definition, expected=OK_WRITE).data["id"]


def launch(api, workflow_id, key=None):
    headers = {"Idempotency-Key": key or str(uuid.uuid4())}
    return api.request("POST", f"/workflows/{workflow_id}/run", {}, headers, OK_WRITE)


def snapshot(api, run_id):
    return api.request("GET", f"/executions/{run_id}").data


def complete(api, run_id, timeout, status="SUCCEEDED"):
    run = until(f"execution {run_id} to finish", lambda: snapshot(api, run_id),
                lambda item: item["status"] in TERMINAL, timeout)
    require(run["status"] == status, f"{run_id} reached {run['status']}, expected {status}")
    return run


def tasks(run):
    return {task["node_id"]: task for task in run["tasks"]}


def event_types(run):
    return sorted({event["kind"] for event in run["events"]})


def command(api, run_id, action):
    return api.request("POST", f"/executions/{run_id}/{action}", {}, expected=OK_WRITE)


def approval_and_pause(public, owner, guest, timeout, count):
    defs = [node("review", "APPROVAL"), node("publish", "END")]
    workflow_id = workflow(owner, "review", defs, [("review", "publish")])
    run_id = launch(owner, workflow_id).data["id"]
    until("approval gate to become eligible", lambda: snapshot(owner, run_id),
          lambda run: tasks(run)["review"]["status"] == "READY", timeout)
    command(owner, run_id, "pause")
    paused = snapshot(owner, run_id)
    require(paused["status"] == "PAUSED" and tasks(paused)["publish"]["attempt"] == 0, "pause released dependent work")
    owner.request("POST", f"/executions/{run_id}/approve/review", {}, expected=(409,))
    command(owner, run_id, "resume")
    command(owner, run_id, "approve/review")
    done = complete(owner, run_id, timeout)
    require(tasks(done)["review"]["status"] == "SUCCEEDED", "approved node did not settle")
    require("APPROVED" in event_types(done), "approval did not leave a durable event")
    owner.request("POST", f"/executions/{run_id}/resume", {}, expected=(409,))
    return {"run": run_id, "event_types": event_types(done)}


def retry_compensation(public, owner, guest, timeout, count):
    nodes = [node("fail", "FLAKY", attempts=1), node("undo", "COMPENSATION"), node("ordinary", "END")]
    workflow_id = workflow(owner, "compensation", nodes, [("fail", "undo"), ("fail", "ordinary")])
    run = complete(owner, launch(owner, workflow_id).data["id"], timeout, status="FAILED")
    by_id = tasks(run)
    require(by_id["fail"]["status"] == "DEAD_LETTERED" and by_id["undo"]["status"] == "SUCCEEDED",
            "failure did not release the compensating task")
    require(by_id["ordinary"]["status"] == "SKIPPED", "ordinary failed dependency was executed")
    return {"run": run["id"], "event_types": event_types(run)}


def task_timeout(public, owner, guest, timeout, count):
    slow = {**node("slow", duration=2200, attempts=1), "timeoutMs": 250}
    workflow_id = workflow(owner, "timeout", [slow], [])
    run = complete(owner, launch(owner, workflow_id).data["id"], timeout, status="FAILED")
    require("TIMEOUT" in event_types(run), "expired task did not record the timeout cause")
    require(tasks(run)["slow"]["status"] == "DEAD_LETTERED", "task timeout did not exhaust its budget")
    return {"run": run["id"], "event_types": event_types(run)}


def idempotency(public, owner, guest, timeout, count):
    workflow_id = workflow(owner, "idempotency", [node("once", duration=300)], [])
    key = str(uuid.uuid4())
    replies = burst(count, lambda _: launch(owner, workflow_id, key))
    ids = {reply.data["id"] for reply in replies}
    require(len(ids) == 1, f"same command key created {len(ids)} run IDs")
    run_id = ids.pop()
    require(launch(owner, workflow_id, key).data["id"] == run_id, "subsequent replay changed execution ID")
    run = complete(owner, run_id, timeout)
    require(tasks(run)["once"]["attempt"] == 1, "duplicate submission caused an extra task attempt")
    return {"run": run_id, "concurrent_submissions": count, "unique_executions": 1,
            "submission_latency": describe([r.duration_ms for r in replies])}


def parallel(public, owner, guest, timeout, count):
    lanes = [f"lane{i}" for i in range(4)]
    definition = [node("start", "START"), *[node(key, duration=1300) for key in lanes], node("join", "JOIN")]
    edges = [(source, dest) for key in lanes for source, dest in (("start", key), (key, "join"))]
    workflow_id = workflow(owner, "parallel", definition, edges)
    run_id = launch(owner, workflow_id).data["id"]
    peak = 0
    def observe():
        nonlocal peak
        run = snapshot(owner, run_id)
        by_id = tasks(run)
        peak = max(peak, sum(by_id[key]["status"] == "RUNNING" for key in lanes))
        if by_id["join"]["status"] in {"LEASED", "RUNNING", "SUCCEEDED"}:
            require(all(by_id[key]["status"] == "SUCCEEDED" for key in lanes), "fan-in released early")
        return run
    started = time.monotonic()
    run = until("parallel branches and join", observe, lambda r: r["status"] in TERMINAL, timeout, .08)
    require(run["status"] == "SUCCEEDED", f"parallel workflow ended {run['status']}")
    require(peak >= 2, f"observed only {peak} simultaneous branches; require two or more worker slots")
    require(all(t["attempt"] == 1 for t in run["tasks"]), "healthy parallel run repeated a task")
    return {"run": run_id, "parallel_branches": len(lanes), "polled_peak_running_branches": peak,
            "ack_to_terminal_ms": elapsed_ms(started), "event_types": event_types(run)}


def retries(public, owner, guest, timeout, count):
    workflow_id = workflow(owner, "retry", [node("flaky", "FLAKY", attempts=2), node("after", "END")], [("flaky", "after")])
    run_id = launch(owner, workflow_id).data["id"]
    run = complete(owner, run_id, timeout)
    tries = tasks(run)["flaky"]["attempt"]
    require(tries == 2, f"flaky handler ran {tries} attempts")
    exhausted_id = workflow(owner, "deadletter", [node("exhaust", "FLAKY", attempts=1)], [])
    failed = complete(owner, launch(owner, exhausted_id).data["id"], timeout, status="FAILED")
    require(tasks(failed)["exhaust"]["status"] == "DEAD_LETTERED", "exhausted task did not enter dead-letter state")
    return {"recovered_run": run_id, "attempts": tries, "exhausted_run": failed["id"],
            "recovered_event_types": event_types(run), "exhausted_event_types": event_types(failed)}


def lease_recovery(public, owner, guest, timeout, count):
    workflow_id = workflow(owner, "lease", [node("leased", duration=3000, attempts=3)], [])
    run_id = launch(owner, workflow_id).data["id"]
    first = until("worker to start target", lambda: snapshot(owner, run_id),
                  lambda run: tasks(run)["leased"]["status"] == "RUNNING", timeout)
    require(tasks(first)["leased"]["attempt"] == 1, "injection missed initial attempt")
    start = time.monotonic()
    command(owner, run_id, "inject/leased")
    recovered = until("expired lease to produce another attempt", lambda: snapshot(owner, run_id),
                      lambda run: tasks(run)["leased"]["attempt"] >= 2, timeout)
    delay = elapsed_ms(start)
    done = complete(owner, run_id, timeout)
    require(tasks(done)["leased"]["attempt"] == 2, "single abandonment did not produce two claims")
    return {"run": run_id, "injection_to_observed_reclaim_ms": delay,
            "injection_to_observed_completion_ms": elapsed_ms(start), "final_attempts": 2,
            "reclaim_status": tasks(recovered)["leased"]["status"], "event_types": event_types(done)}


def cancellation(public, owner, guest, timeout, count):
    workflow_id = workflow(owner, "cancel", [node("delay", duration=3000), node("child", "END")], [("delay", "child")])
    run_id = launch(owner, workflow_id).data["id"]
    until("running task to cancel", lambda: snapshot(owner, run_id),
          lambda run: tasks(run)["delay"]["status"] == "RUNNING", timeout)
    start = time.monotonic()
    command(owner, run_id, "cancel")
    run = complete(owner, run_id, timeout, status="CANCELLED")
    require(all(t["status"] == "CANCELLED" for t in run["tasks"]), "cancel left live tasks")
    delay = elapsed_ms(start)
    time.sleep(3.2)
    late = snapshot(owner, run_id)
    require(late["status"] == "CANCELLED" and tasks(late)["child"]["attempt"] == 0,
            "late completion advanced a cancelled graph")
    return {"run": run_id, "cancel_to_observed_terminal_ms": delay, "event_types": event_types(late)}


def immutable_versions(public, owner, guest, timeout, count):
    initial = workflow(owner, "versions", [node("first", "APPROVAL")], [])
    old_id = launch(owner, initial).data["id"]
    replacement = {"name": "Revised study flow", "nodes": [node("replacement")], "edges": []}
    saved = owner.request("PUT", f"/workflows/{initial}?baseVersion=1", replacement, expected=OK_WRITE)
    require(saved.data["version"] == 2, "version did not advance")
    owner.request("PUT", f"/workflows/{initial}?baseVersion=1", replacement, expected=(409,))
    command(owner, old_id, "approve/first")
    fixed = complete(owner, old_id, timeout)
    require(fixed["version"] == 1 and "first" in tasks(fixed), "existing execution changed its definition")
    newest = complete(owner, launch(owner, initial).data["id"], timeout)
    require(newest["version"] == 2 and "replacement" in tasks(newest), "new launch used a stale definition")
    replay = command(owner, old_id, "replay").data["id"]
    require(replay != old_id, "replay reused old run identity")
    command(owner, replay, "approve/first")
    rerun = complete(owner, replay, timeout)
    require(rerun["version"] == 1 and "first" in tasks(rerun), "replay used a newer definition")
    return {"original": old_id, "revision": newest["id"], "replay": replay}


def sse_reconnect(public, owner, guest, timeout, count):
    workflow_id = workflow(owner, "stream", [node("gate", "APPROVAL")], [])
    run_id = launch(owner, workflow_id).data["id"]
    latest = max(event["id"] for event in snapshot(owner, run_id)["events"])

    def stream(after, on_connect, expected_kind):
        request = Request(owner.base + "/events/stream", headers={
            **owner.headers, "Accept": "text/event-stream", "Last-Event-ID": str(after)})
        received = []
        end = time.monotonic() + min(timeout, 15)
        with OPENER.open(request, timeout=10) as response:
            require("text/event-stream" in response.headers.get("Content-Type", ""), "response is not SSE")
            on_connect()
            event_id = None
            while time.monotonic() < end:
                line = response.readline().decode().strip()
                if line.startswith("id:"):
                    event_id = int(line[3:].strip())
                elif line.startswith("data:"):
                    data = json.loads(line[5:].strip())
                    require(data["id"] == event_id and event_id > after, "stream skipped cursor semantics")
                    require(data["run_id"] == run_id, "stream exposed another run after fixture cursor")
                    received.append(event_id)
                    if data["kind"] == expected_kind:
                        require(received == sorted(set(received)), "stream replayed an ID out of order")
                        return received
            raise CheckFailed(f"stream did not emit {expected_kind}")

    first = stream(latest - 1, lambda: None, "READY")
    require(first == [latest], "first connection did not backfill its persisted event")
    def publish():
        other_workflow = workflow(guest, "foreign stream", [node("foreign", "END")], [])
        launch(guest, other_workflow)
        command(owner, run_id, "approve/gate")
    second = stream(first[-1], publish, "SUCCEEDED")
    return {"run": run_id, "backfilled_event_ids": first, "resumed_event_ids": second}


def contention(public, owner, guest, timeout, count):
    workflow_id = workflow(owner, "contention", [node("unit", duration=250)], [])
    start = time.monotonic()
    replies = burst(count, lambda _: launch(owner, workflow_id))
    ids = [reply.data["id"] for reply in replies]
    require(len(set(ids)) == count, "distinct commands collapsed into fewer executions")
    with concurrent.futures.ThreadPoolExecutor(max_workers=count) as pool:
        terminal = list(pool.map(lambda run_id: complete(owner, run_id, timeout), ids))
    wall = elapsed_ms(start)
    require(all(tasks(run)["unit"]["attempt"] == 1 for run in terminal), "single task got multiple assignments")
    return {"runs": ids, "successful_workflows": count, "wall_ms": wall,
            "observed_workflows_per_s": round(count * 1000 / wall, 3),
            "submission_latency": describe([r.duration_ms for r in replies])}


def concurrent_tenants(public, owner, guest, timeout, count):
    clients = [owner, guest]
    ids = [workflow(client, "two-tenant", [node("work", duration=400)], []) for client in clients]
    # Each client submits against its own tenant cookie. Work and arrival barriers are held constant.
    per_tenant = max(2, count // 2)
    def submit(index):
        tenant = index % 2
        reply = launch(clients[tenant], ids[tenant])
        return tenant, reply.data["id"]
    start = time.monotonic()
    jobs = burst(2 * per_tenant, submit)
    def collect(job):
        tenant, run_id = job
        run = complete(clients[tenant], run_id, timeout)
        task = tasks(run)["work"]
        require(task["attempt"] == 1, "healthy two-tenant workload retried")
        created = datetime.datetime.fromisoformat(run["created_at"])
        started = datetime.datetime.fromisoformat(task["started_at"])
        ended = datetime.datetime.fromisoformat(run["ended_at"])
        return tenant, (started - created).total_seconds() * 1000, (ended - created).total_seconds() * 1000
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(jobs)) as pool:
        results = list(pool.map(collect, jobs))
    report = {"tasks_per_tenant": per_tenant, "wall_ms": elapsed_ms(start), "tenants": []}
    for tenant in range(2):
        report["tenants"].append({
            "tenant": tenant + 1,
            "creation_to_task_start": describe([round(wait, 2) for t, wait, _ in results if t == tenant]),
            "execution_duration": describe([round(span, 2) for t, _, span in results if t == tenant]),
        })
    return report


CHECKS = [approval_and_pause, immutable_versions,
                  sse_reconnect, idempotency,
                  parallel, retries, retry_compensation, task_timeout, lease_recovery, cancellation, contention, concurrent_tenants]


def main():
    args = arguments()
    public = Api(args.url.rstrip("/") + "/api/v1")
    user, visitor = authenticate(public), authenticate(public)
    report = {"measured_at_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "host": host_details(), "clients": args.clients, "timeout_s": args.timeout, "checks": {}}
    for check in CHECKS:
        if args.only and args.only != check.__name__:
            continue
        start = time.monotonic()
        try:
            result = {"passed": True, "measurements": check(public, user, visitor, args.timeout, args.clients)}
        except (CheckFailed, OSError, ValueError, KeyError, TypeError) as exc:
            result = {"passed": False, "error": str(exc)}
        report["checks"][check.__name__] = {**result, "wall_ms": elapsed_ms(start)}
        print(f"{check.__name__}: {'PASS' if result['passed'] else 'FAIL'}", flush=True)
    output = json.dumps(report, indent=2) + "\n"
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(output)
    print(output)
    return 0 if all(check["passed"] for check in report["checks"].values()) else 1


if __name__ == "__main__":
    sys.exit(main())
