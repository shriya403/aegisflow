#!/usr/bin/env python3
"""Run the AegisFlow release gates in an isolated local Compose project.

Requires Python 3.9+, JDK 21, Node/npm, Git, Docker + Compose v2.
No existing Compose project or named volume is removed.
The report is private, contains stage outcomes only, and is written under work/.
"""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import urllib.request
import urllib.parse
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]


def integration_gate():
    reports = list((ROOT / "backend" / "target" / "surefire-reports").glob(
        "TEST-*ControlPlaneIntegrationTest.xml"))
    if not reports:
        raise RuntimeError("No ControlPlaneIntegrationTest Surefire report found")
    suites = [ET.parse(p).getroot() for p in reports]
    counts = {key: sum(int(s.attrib.get(key, "0")) for s in suites)
              for key in ("tests", "skipped", "errors", "failures")}
    if counts["tests"] == 0 or any(counts[k] for k in ("skipped", "errors", "failures")):
        raise RuntimeError("Integration tests did not fully pass: " + str(counts))
    print("Integration gate:", counts, flush=True)


def request_json(url):
    with urllib.request.urlopen(url, timeout=5) as response:
        return json.load(response)


def observability_gate(timeout=90):
    """Verify the Prometheus scrape, worker metric, and Grafana dashboard provisioning."""
    def query(expression):
        q = urllib.parse.urlencode({"query": expression})
        body = request_json("http://127.0.0.1:9090/api/v1/query?" + q)
        if body.get("status") != "success":
            raise RuntimeError("Prometheus query failed")
        return body["data"]["result"]

    deadline = time.monotonic() + timeout
    while True:
        try:
            up = query('up{job="aegisflow"}')
            if not up or any(float(row["value"][1]) != 1 for row in up):
                raise RuntimeError("AegisFlow scrape target is not UP")
            workers = query("aegis_workers_online")
            if not workers or max(float(row["value"][1]) for row in workers) < 2:
                raise RuntimeError("Expected two online workers in telemetry")
            for name in ("aegis_tasks_ready", "aegis_events_retry", "aegis_events_expired"):
                if not query(name):
                    raise RuntimeError("Metric missing: " + name)
            dashboard = request_json("http://127.0.0.1:3001/api/dashboards/uid/aegis-control")
            if dashboard.get("dashboard", {}).get("uid") != "aegis-control":
                raise RuntimeError("Provisioned Grafana dashboard not found")
            print("Prometheus scrape, four metrics and Grafana dashboard verified", flush=True)
            return
        except (OSError, ValueError, KeyError, RuntimeError) as error:
            if time.monotonic() >= deadline:
                raise RuntimeError("Observability gate failed: " + str(error)) from error
            time.sleep(3)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ui-port", type=int, default=3300)
    parser.add_argument("--api-port", type=int, default=8390)
    parser.add_argument("--observability", action="store_true",
                        help="Also start and check local Prometheus/Grafana on ports 9090/3001")
    parser.add_argument("--keep-stack", action="store_true",
                        help="Keep this disposable project's containers and data for debugging")
    args = parser.parse_args()
    if not (1024 <= args.ui_port <= 65535 and 1024 <= args.api_port <= 65535):
        parser.error("Ports must be between 1024 and 65535")
    if args.ui_port == args.api_port:
        parser.error("UI and API ports must differ")
    project = "aegisflow-verify-" + uuid.uuid4().hex[:10]
    report_dir = ROOT / "work" / project
    report_dir.mkdir(parents=True, exist_ok=False)
    report = {"project": project, "started_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
              "stages": [], "status": "RUNNING"}
    env = dict(os.environ, UI_PORT=str(args.ui_port), API_PORT=str(args.api_port),
               DEMO_ENABLED="true", SECURE_COOKIE="false", ADMIN_USERNAME="",
               ADMIN_PASSWORD="", TRACE_SAMPLE="1" if args.observability else "0", SCHEDULING_POLICY="CRITICAL_PATH",
               AEGIS_E2E_URL=f"http://127.0.0.1:{args.ui_port}")
    # Do not inherit a user-specified Compose file, project name or profiles.
    for key in ("COMPOSE_FILE", "COMPOSE_PROJECT_NAME", "COMPOSE_PROFILES", "AEGIS_SCREENSHOTS"):
        env.pop(key, None)
    compose = ["docker", "compose", "-f", str(ROOT / "docker-compose.yml"), "-p", project]
    if args.observability:
        compose += ["--profile", "observability"]
    api = f"http://127.0.0.1:{args.api_port}"
    stack_attempted = False

    def save():
        (report_dir / "release-report.json").write_text(json.dumps(report, indent=2) + "\n",
                                                         encoding="utf-8")

    def stage(name, operation):
        print("\n== " + name + " ==", flush=True)
        start = time.monotonic()
        result = {"stage": name, "status": "FAILED"}
        try:
            operation()
            result["status"] = "PASSED"
        finally:
            result["seconds"] = round(time.monotonic() - start, 3)
            report["stages"].append(result)
            save()

    def run(command, cwd=ROOT):
        # Windows npm/npx and Maven Wrapper are batch files, not executables.
        # Arguments are fixed by this script; no user-supplied shell syntax is used.
        if os.name == "nt" and Path(command[0]).suffix.lower() == ".cmd":
            command = ["cmd.exe", "/d", "/c", *command]
        subprocess.run(command, cwd=cwd, env=env, check=True)

    npm = "npm.cmd" if os.name == "nt" else "npm"
    npx = "npx.cmd" if os.name == "nt" else "npx"
    mvn = "mvnw.cmd" if os.name == "nt" else "./mvnw"
    front = ROOT / "frontend"

    try:
        stage("Docker engine", lambda: run(["docker", "info", "--format", "{{.ServerVersion}}"]))
        stage("Compose validation", lambda: run(compose + ["config", "--quiet"]))
        stage("Java clean verification", lambda: run([mvn, "--batch-mode", "--no-transfer-progress", "clean", "verify"]))
        stage("Integration tests actually executed", integration_gate)
        stage("Frontend locked install", lambda: run([npm, "ci"], front))
        stage("Frontend lint", lambda: run([npm, "run", "lint"], front))
        stage("Frontend unit tests", lambda: run([npm, "test"], front))
        stage("Frontend production build", lambda: run([npm, "run", "build"], front))
        stack_attempted = True
        stage("Clean-source Compose startup", lambda: run(compose + ["up", "-d", "--build", "--wait", "--wait-timeout", "240"]))
        def health():
            if request_json(api + "/actuator/health").get("status") != "UP":
                raise RuntimeError("Control plane is not UP")
        stage("Backend health", health)
        stage("Security boundaries", lambda: run([sys.executable, "tests/security_boundaries.py", "--url", api]))
        stage("Distributed system study", lambda: run([sys.executable, "tests/system_study.py", "--url", api,
                                                     "--report", str(report_dir / "system-study.json")]))
        stage("Chromium installation", lambda: run([npx, "playwright", "install", "chromium"], front))
        stage("Browser end-to-end tests", lambda: run([npm, "run", "e2e"], front))
        if args.observability:
            stage("Prometheus and Grafana runtime", observability_gate)
        report["status"] = "PASSED"
    except (Exception, KeyboardInterrupt) as error:
        report["status"] = "FAILED"
        report["failure_type"] = type(error).__name__
        print(f"Release verification stopped: {error}", file=sys.stderr)
    finally:
        if stack_attempted:
            try:
                run(compose + ["ps", "-a"])
            except Exception:
                pass
            if not args.keep_stack:
                try:
                    # Only volumes owned by this unique disposable project.
                    run(compose + ["down", "-v", "--remove-orphans"])
                except Exception:
                    report["cleanup_failed"] = True
                    report["status"] = "FAILED"
        report["finished_utc"] = dt.datetime.now(dt.timezone.utc).isoformat()
        save()
        print("Report:", report_dir / "release-report.json", flush=True)
        if args.keep_stack and stack_attempted:
            print("Retained project:", project)
            print("Cleanup:", "docker compose -p", project, "--profile observability down -v" if args.observability else "down -v")
    return 0 if report["status"] == "PASSED" else 1


if __name__ == "__main__":
    sys.exit(main())
