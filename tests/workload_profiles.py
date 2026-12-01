#!/usr/bin/env python3
"""Measure queueing, makespan and occupied slot time for real small, deep, wide and mixed-priority DAGs."""
import argparse
import datetime
import json
import random
import sys
from pathlib import Path
from urllib.parse import urlsplit

from system_study import Api, authenticate, complete, describe, host_details, launch, node, require, workflow


def shape(profile, seed):
    randomizer = random.Random(seed)
    count = {"small": 3, "deep": 24, "wide": 24, "mixed": 16}[profile]
    nodes = [node("n" + str(i), duration=randomizer.randint(80, 200)) for i in range(count)]
    if profile in {"small", "deep"}:
        edges = [(nodes[i - 1]["id"], nodes[i]["id"]) for i in range(1, count)]
    elif profile == "wide":
        edges = [(nodes[0]["id"], n["id"]) for n in nodes[1:-1]]
        edges.extend((n["id"], nodes[-1]["id"]) for n in nodes[1:-1])
    else:
        edges = []
        for index, n in enumerate(nodes):
            n["priority"] = [5, 50, 90][index % 3]
            if index > 3:
                edges.append((nodes[randomizer.randrange(index)]["id"], n["id"]))
    return nodes, edges


def millis(end, start):
    return (datetime.datetime.fromisoformat(end) - datetime.datetime.fromisoformat(start)).total_seconds() * 1000


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--url", default="http://127.0.0.1:3000")
    p.add_argument("--seed", type=int, default=1807)
    p.add_argument("--repeats", type=int, default=3, choices=range(1, 11))
    p.add_argument("--report", type=Path, required=True)
    args = p.parse_args()
    if urlsplit(args.url).hostname not in {"127.0.0.1", "localhost", "::1"}:
        p.error("choose a disposable loopback control plane")
    owner = authenticate(Api(args.url.rstrip("/") + "/api/v1"))
    workers = [w for w in owner.request("GET", "/workers").data if w["online"] and not w["draining"]]
    slots = sum(w["slots"] for w in workers)
    require(slots > 0, "study requires online workers")
    report = {"seed": args.seed, "sampled_at_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "workers": [{"id": w["id"], "slots": w["slots"]} for w in workers], "host": host_details(), "profiles": {}}
    for profile in ["small", "deep", "wide", "mixed"]:
        nodes, edges = shape(profile, args.seed)
        workflow_id = workflow(owner, profile, nodes, edges)
        results = []
        for _ in range(args.repeats):
            run = complete(owner, launch(owner, workflow_id).data["id"], 120)
            tasks = run["tasks"]
            require(len(tasks) == len(nodes) and all(t["attempt"] == 1 and t["status"] == "SUCCEEDED" for t in tasks),
                    "healthy profile did not complete every task on its first attempt")
            makespan = millis(run["ended_at"], run["started_at"])
            slot_ms = sum(millis(t["ended_at"], t["started_at"]) for t in tasks)
            results.append({"run": run["id"], "makespan_ms": round(makespan, 2),
                            "tasks_per_second": round(len(tasks) * 1000 / makespan, 3),
                            "estimated_slot_utilization": round(slot_ms / (makespan * slots), 4),
                            "ready_to_first_lease": describe([round(millis(t["started_at"], t["ready_at"]), 2) for t in tasks])})
        report["profiles"][profile] = {"nodes": len(nodes), "edges": len(edges), "runs": results,
                                       "makespan": describe([r["makespan_ms"] for r in results])}
        print(f"{profile}: {len(results)} measurements", flush=True)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
