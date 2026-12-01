"""Rebuild both experiments using Python 3.9+ and a Java 21 JDK. No Python packages required."""
import argparse
import csv
import os
import random
import shutil
import statistics
import subprocess
import tempfile
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
POLICIES = ["FIFO", "PRIORITY", "CRITICAL_PATH", "WEIGHTED_FAIR", "RESOURCE_AWARE"]


def executable(name):
    if os.environ.get("JAVA_HOME"):
        suffix = ".exe" if os.name == "nt" else ""
        return str(Path(os.environ["JAVA_HOME"]) / "bin" / (name + suffix))
    value = shutil.which(name)
    if not value:
        raise SystemExit("A Java 21 JDK with java and javac on PATH or JAVA_HOME is required")
    return value


def summarize(directory):
    groups = defaultdict(lambda: defaultdict(dict))
    with (directory / "simulation.csv").open(newline="", encoding="utf-8") as source:
        for row in csv.DictReader(source):
            groups[row["profile"]][row["policy"]][int(row["seed"])] = row
    fields = ["profile", "policy", "makespan_mean_ms", "makespan_sd_ms", "mean_paired_change_pct",
              "change_ci_low_pct", "change_ci_high_pct", "mean_p95_wait_ms", "mean_throughput_tasks_s",
              "mean_weighted_jain", "mean_slot_utilization", "mean_retry_rate", "mean_deadline_violations"]
    with (directory / "summary.csv").open("w", newline="", encoding="utf-8") as output:
        writer = csv.writer(output, lineterminator="\n")
        writer.writerow(fields)
        for profile, policies in groups.items():
            fifo = policies["FIFO"]
            for policy in POLICIES:
                rows = policies[policy]
                values = [int(r["makespan_ms"]) for r in rows.values()]
                changes = [100 * (int(row["makespan_ms"]) / int(fifo[seed]["makespan_ms"]) - 1)
                           for seed, row in sorted(rows.items())]
                rng = random.Random(73)
                samples = sorted(statistics.mean(rng.choices(changes, k=len(changes))) for _ in range(2000))
                metrics = [statistics.mean(values), statistics.stdev(values), statistics.mean(changes),
                           samples[49], samples[1949]]
                for key in ["p95_wait_ms", "throughput_tasks_s", "weighted_jain", "slot_utilization",
                            "retry_rate", "deadline_violations"]:
                    metrics.append(statistics.mean(float(row[key]) for row in rows.values()))
                writer.writerow([profile, policy, *[f"{value:.5f}" for value in metrics]])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "benchmarks" / "results")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    scheduler = ROOT / "backend/src/main/java/dev/aegisflow/scheduler"
    sources = [scheduler / name for name in ("Scheduling.java", "Simulator.java")]
    with tempfile.TemporaryDirectory() as folder:
        subprocess.run([executable("javac"), "--release", "21", "-d", folder, *sources,
                        ROOT / "benchmarks/SchedulingStudy.java"], check=True)
        for name, flags in [("simulation", []), ("selector", ["--selector"])]:
            with (args.output / (name + ".csv")).open("wb") as out:
                subprocess.run([executable("java"), "-Xms64m", "-Xmx256m", "-cp", folder,
                                "SchedulingStudy", *flags], stdout=out, check=True)
    summarize(args.output)


if __name__ == "__main__":
    main()
