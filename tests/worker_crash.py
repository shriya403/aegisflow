#!/usr/bin/env python3
"""Terminate a study-owned Java worker mid-task and verify recovery on a second process."""
import argparse
import json
import os
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from urllib.parse import urlsplit

from system_study import Api, authenticate, complete, elapsed_ms, event_types, launch, node, require, snapshot, tasks, until, workflow


def start_worker(java, jar, identifier, origin, memory, workdir):
    settings = {
        **os.environ,
        "WORKER_ID": identifier,
        "CONTROL_URL": origin,
        "WORKER_SLOTS": "1",
        "WORKER_MEMORY_MB": str(memory),
        "WORKER_HEALTH_FILE": str(Path(workdir) / f"{identifier}.health"),
    }
    return subprocess.Popen([java, "-jar", str(jar)], env=settings,
                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)


def stop_child(process):
    if process is None or process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=8)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8090")
    parser.add_argument("--jar", type=Path, default=Path("worker/target/worker-1.0.0.jar"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--report", type=Path)
    parser.add_argument("--timeout", type=int, default=90)
    args = parser.parse_args()
    if urlsplit(args.url).hostname not in {"localhost", "127.0.0.1", "::1"}:
        parser.error("choose a disposable loopback control plane")
    if not args.jar.is_file():
        parser.error(f"build the executable worker first; missing {args.jar}")

    origin = args.url.rstrip("/")
    owner = authenticate(Api(origin + "/api/v1"))
    # Reserve a large logical memory request so this exercise cannot be claimed by normal local workers.
    memory = 16384
    tag = uuid.uuid4().hex[:12]
    initial_id, successor_id = f"study-{tag}-a", f"study-{tag}-b"
    definition = node("interrupted", duration=4500, attempts=3)
    definition["memoryMb"] = memory
    workflow_id = workflow(owner, "hard worker loss", [definition], [])
    initial = recovery = run_id = None
    work = tempfile.TemporaryDirectory(prefix="aegis-crash-")
    try:
        initial = start_worker(args.java, args.jar, initial_id, origin, memory, work.name)
        run_id = launch(owner, workflow_id).data["id"]
        def observe_initial():
            require(initial.poll() is None, f"test worker exited {initial.returncode} during registration or claim")
            return tasks(snapshot(owner, run_id))["interrupted"]
        first = until("study worker to claim the memory-isolated task", observe_initial,
                      lambda t: t["status"] == "RUNNING", args.timeout)
        require(first["worker_id"] == initial_id, "another worker claimed the fixture; use a disposable cluster")
        require(first["attempt"] == 1, "initial worker did not receive the first attempt")
        initial.kill()
        initial.wait(timeout=5)
        start = time.monotonic()
        recovery = start_worker(args.java, args.jar, successor_id, origin, memory, work.name)
        def observe_successor():
            require(recovery.poll() is None, f"replacement exited {recovery.returncode} during recovery")
            return tasks(snapshot(owner, run_id))["interrupted"]
        successor = until("replacement claim after worker death", observe_successor,
                          lambda t: t["worker_id"] == successor_id and t["attempt"] >= 2, args.timeout)
        recovery_delay = elapsed_ms(start)
        final = complete(owner, run_id, args.timeout)
        task = tasks(final)["interrupted"]
        require(task["attempt"] == 2 and task["worker_id"] == successor_id, "worker death did not yield one replacement attempt")
        result = {"run": run_id, "terminated_worker": initial_id, "replacement_worker": successor_id,
                  "terminated_exit_code": initial.returncode, "recovered_attempt": successor["attempt"],
                  "process_exit_to_observed_reclaim_ms": recovery_delay,
                  "process_exit_to_observed_completion_ms": elapsed_ms(start), "event_types": event_types(final)}
        report = json.dumps(result, indent=2) + "\n"
        if args.report:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            args.report.write_text(report)
        print(report)
        return 0
    finally:
        stop_child(initial)
        stop_child(recovery)
        work.cleanup()
        if run_id and snapshot(owner, run_id)["status"] in {"QUEUED", "RUNNING", "PAUSED"}:
            owner.request("POST", f"/executions/{run_id}/cancel", {}, expected=(200, 204))


if __name__ == "__main__":
    sys.exit(main())
