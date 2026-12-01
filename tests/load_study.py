#!/usr/bin/env python3
"""Run the finite k6 burst while sampling the matching PostgreSQL Docker container."""
import argparse
import datetime
import json
import os
import subprocess
import sys
import time
from pathlib import Path
from urllib.parse import urlsplit

SAMPLE_SQL = """
SELECT count(*) FILTER (WHERE state='active' AND pid<>pg_backend_pid()),
       count(*) FILTER (WHERE wait_event_type='Lock'),
       (SELECT deadlocks FROM pg_stat_database WHERE datname=current_database())
FROM pg_stat_activity WHERE datname=current_database()
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:3000")
    parser.add_argument("--database-container", required=True, help="Docker name or ID of this stack's PostgreSQL container")
    parser.add_argument("--database", default="aegisflow")
    parser.add_argument("--database-user", default="aegisflow")
    parser.add_argument("--k6", default="k6")
    parser.add_argument("--report-dir", type=Path, required=True)
    args = parser.parse_args()
    if urlsplit(args.url).hostname not in {"localhost", "127.0.0.1"}:
        parser.error("choose a disposable loopback control plane")
    args.report_dir.mkdir(parents=True, exist_ok=True)
    command = ["docker", "exec", args.database_container, "psql", "-U", args.database_user,
               "-d", args.database, "-XAt", "-F", ",", "-c", SAMPLE_SQL]

    def sample():
        values = subprocess.check_output(command, text=True, timeout=8).strip().split(",")
        return [int(value) for value in values]

    samples = [sample()]
    env = {**os.environ, "BASE_URL": args.url, "AEGIS_RESULT": str((args.report_dir / "k6-burst.json").resolve()),
           "K6_NO_USAGE_REPORT": "true"}
    script = Path(__file__).with_name("submission.k6.js")
    with subprocess.Popen([args.k6, "run", "--quiet", str(script)], env=env) as child:
        try:
            while child.poll() is None:
                samples.append(sample())
                time.sleep(.25)
        finally:
            if child.poll() is None:
                child.terminate()
    samples.append(sample())
    summary = {"sampled_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
               "samples": len(samples), "minimum_sample_interval_ms": 250,
               "max_other_active": max(row[0] for row in samples),
               "samples_with_lock_waits": sum(row[1] > 0 for row in samples),
               "max_waiters": max(row[1] for row in samples), "new_deadlocks": samples[-1][2] - samples[0][2]}
    output = json.dumps(summary, indent=2) + "\n"
    (args.report_dir / "k6-postgres.json").write_text(output)
    print(output)
    return child.returncode or int(summary["new_deadlocks"] > 0)


if __name__ == "__main__":
    sys.exit(main())
