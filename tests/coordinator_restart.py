#!/usr/bin/env python3
"""Crash a test-owned control plane with an active lease, restart it, and check worker fencing."""
import argparse
import json
import os
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from urllib.error import URLError
from urllib.request import Request

from system_study import Api, OK_WRITE, OPENER, authenticate, burst, elapsed_ms, event_types, launch, node, require, snapshot, until, workflow


def port_number():
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        return server.getsockname()[1]


def run_control(java, jar, port, db_port, password, key, logs):
    env = {
        **os.environ, "PORT": str(port), "SERVER_ADDRESS": "127.0.0.1",
        "DATABASE_URL": f"jdbc:postgresql://127.0.0.1:{db_port}/aegisflow",
        "DATABASE_USER": "aegisflow", "SPRING_DATASOURCE_PASSWORD": password, "WORKER_SECRET": key,
        "PROMETHEUS_TOKEN": secrets.token_urlsafe(36), "DEMO_ENABLED": "true", "SECURE_COOKIE": "false",
        "ADMIN_USERNAME": "", "ADMIN_PASSWORD": "", "LEASE_SECONDS": "3",
    }
    return subprocess.Popen([java, "-Xmx256m", "-jar", str(jar)], env=env, stdin=subprocess.DEVNULL,
                            stdout=logs, stderr=subprocess.STDOUT)


def await_control(process, origin):
    def health():
        require(process.poll() is None, f"test control plane exited during startup ({process.returncode})")
        try:
            return Api(origin).request("GET", "/actuator/health").data["status"]
        except (OSError, URLError):
            return None
    until("control-plane health", health, lambda status: status == "UP", 75, .25)


def check(java, jar, db_port, password, logs):
    port, key = port_number(), secrets.token_urlsafe(48)
    origin = f"http://127.0.0.1:{port}"
    internal = Api(origin + "/internal/workers", {"Authorization": "Bearer " + key})
    control = run_control(java, jar, port, db_port, password, key, logs)
    agents = ["restart-a", "restart-b"]

    def register(worker):
        internal.request("POST", "/heartbeat", {
            "worker": worker, "slots": 1, "cpu": 1, "memoryMb": 128, "capabilities": ["TRANSFORM"], "draining": False,
        }, expected=OK_WRITE)

    def claim(worker):
        return internal.request("POST", "/claim", {"worker": worker}, expected=OK_WRITE).data

    def report(claimed):
        return {k: claimed[k] for k in ["run", "node", "worker", "fence"]}

    try:
        await_control(control, origin)
        owner = authenticate(Api(origin + "/api/v1"))
        definition = workflow(owner, "restart", [node("stage", "TRANSFORM", duration=300, attempts=2)], [])
        run_id = launch(owner, definition).data["id"]
        for worker in agents:
            register(worker)
        concurrent = [c for c in burst(2, lambda i: claim(agents[i])) if c]
        require(len(concurrent) == 1, "concurrent claims produced a non-unique owner")
        first = concurrent[0]
        require(first["run"] == run_id and first["attempt"] == 1, "initial lease does not match the fixture")
        old = report(first)
        internal.request("POST", "/start", old, expected=OK_WRITE)
        cursor = max(e["id"] for e in snapshot(owner, run_id)["events"])
        control.kill()
        control.wait(timeout=5)
        killed = control.returncode
        start = time.monotonic()
        control = run_control(java, jar, port, db_port, password, key, logs)
        await_control(control, origin)
        startup_ms = elapsed_ms(start)
        successor = next(worker for worker in agents if worker != first["worker"])
        register(successor)
        current = until("reclaim after coordinator restart", lambda: claim(successor), bool, 30)
        require(current["attempt"] == 2 and current["run"] == run_id and current["fence"] != first["fence"],
                "replacement lease failed to change ownership")
        reclaim_ms = elapsed_ms(start)
        denied = {}
        for action in ["renew", "complete"]:
            denied[action] = internal.request("POST", "/" + action, {**old, "success": True}, expected=(409,)).status
        active = report(current)
        internal.request("POST", "/start", active, expected=OK_WRITE)
        internal.request("POST", "/renew", active, expected=OK_WRITE)
        done = {**active, "success": True, "output": {"records": 7, "private_field": "redaction-fixture"}}
        internal.request("POST", "/complete", done, expected=OK_WRITE)
        denied["duplicate_complete"] = internal.request("POST", "/complete", done, expected=(409,)).status
        final = snapshot(owner, run_id)
        outcomes = [a["outcome"] for a in final["attempts"]]
        require(final["status"] == "SUCCEEDED" and outcomes == ["LEASE_EXPIRED", "SUCCEEDED"], "attempt history did not survive restart")
        require(final["tasks"][0]["output"] == {"records": 7}, "output projection contained an unknown field")
        remaining = [e["id"] for e in final["events"] if e["id"] > cursor]
        request = Request(owner.base + "/events/stream", headers={**owner.headers, "Last-Event-ID": str(cursor)})
        observed = []
        with OPENER.open(request, timeout=8) as stream:
            deadline = time.monotonic() + 15
            while len(observed) < len(remaining) and time.monotonic() < deadline:
                line = stream.readline().decode().strip()
                if line.startswith("data:"):
                    event = json.loads(line[5:].strip())
                    require(event["run_id"] == run_id, "unexpected run in isolated stream")
                    observed.append(event["id"])
        require(observed == remaining, "post-restart SSE did not reproduce all persisted events after the cursor")
        return {
            "run": run_id, "coordinator_kill_exit_code": killed, "workers_racing": len(agents),
            "initial_successful_claims": len(concurrent), "restart_health_ms": startup_ms,
            "kill_to_second_claim_ms": reclaim_ms, "attempt_outcomes": outcomes, "rejected_stale_reports": denied,
            "post_restart_events_replayed": len(observed), "event_types": event_types(final),
        }
    finally:
        if control.poll() is None:
            control.terminate()
            try:
                control.wait(timeout=10)
            except subprocess.TimeoutExpired:
                control.kill()
                control.wait(timeout=5)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--jar", type=Path, default=Path("backend/target/backend-1.0.0.jar"))
    p.add_argument("--java", default="java")
    p.add_argument("--report", type=Path, required=True)
    args = p.parse_args()
    if not args.jar.is_file():
        p.error("build the backend executable JAR first")
    name = "aegis-restart-study-" + uuid.uuid4().hex[:12]
    password = secrets.token_urlsafe(36)
    env = {**os.environ, "POSTGRES_USER": "aegisflow", "POSTGRES_DB": "aegisflow", "POSTGRES_PASSWORD": password}
    subprocess.run(["docker", "run", "--detach", "--rm", "--name", name, "--publish", "127.0.0.1::5432",
                    "--tmpfs", "/var/lib/postgresql/data", "--env", "POSTGRES_USER", "--env", "POSTGRES_DB",
                    "--env", "POSTGRES_PASSWORD", "postgres:16-alpine"], check=True, stdout=subprocess.DEVNULL, env=env)
    try:
        address = subprocess.check_output(["docker", "port", name, "5432/tcp"], text=True)
        db_port = int(address.strip().rsplit(":", 1)[1])
        until("test PostgreSQL readiness", lambda: subprocess.run(["docker", "exec", name, "pg_isready", "-q",
              "-h", "127.0.0.1", "-p", "5432", "-U", "aegisflow"], check=False).returncode,
              lambda code: code == 0, 45, .25)
        with tempfile.TemporaryFile() as logs:
            results = check(args.java, args.jar, db_port, password, logs)
        output = json.dumps(results, indent=2) + "\n"
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(output)
        print(output)
        return 0
    finally:
        subprocess.run(["docker", "rm", "-f", name], check=True, stdout=subprocess.DEVNULL)


if __name__ == "__main__":
    sys.exit(main())
