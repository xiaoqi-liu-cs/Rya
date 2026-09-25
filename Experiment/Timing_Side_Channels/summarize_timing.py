#!/usr/bin/env python3
"""Summarize new runtime CSVs or historical per-worker CSVs from the Timing JARs."""

import argparse
import csv
import re
import statistics
from collections import defaultdict
from pathlib import Path


parser = argparse.ArgumentParser()
parser.add_argument("inputs", nargs="+", type=Path,
                    help="result_per_worker_runtime.csv files (historical result_per_worker.csv also works)")
parser.add_argument("--pattern", default="", help="Regex applied to InputFile")
parser.add_argument("--output", type=Path, help="Write a summary CSV here instead of stdout")
args = parser.parse_args()

groups = defaultdict(lambda: defaultdict(dict))
for input_path in args.inputs:
    with input_path.open(newline="") as source:
        for row in csv.DictReader(source):
            if args.pattern and not re.search(args.pattern, row["InputFile"]):
                continue
            if not row["Worker"].isdigit():
                continue
            key = (row["Baseline"], row["InputFile"], row["ReducerJob"],
                   row["NumWorkers"], row["Alpha"], row["Repetition"])
            groups[key][int(row["Worker"])][row["Phase"]] = row

fields = ["Arm", "InputFile", "Job", "Workers", "Alpha", "Repetition",
          "ProtocolMax(s)", "ProtocolMedian(s)", "ProtocolMin(s)",
          "HistMedian(s)", "AllocMedian(s)", "ReducerMax(s)",
          "ReducerMedian(s)", "ReducerMin(s)", "RealRecordsByWorker",
          "ProtocolCPUByWorker(s)", "ReducerCPUByWorker(s)"]

rows = []
for (arm, name, job, workers, alpha, repetition), by_worker in groups.items():
    count = int(workers)
    hist_phase, alloc_phase = ("OHIST", "OALLOC") if arm.lower() == "rya" else ("HIST", "ALLOC")
    if any(w not in by_worker or any(p not in by_worker[w] for p in (hist_phase, alloc_phase, "REDUCER"))
           for w in range(count)):
        continue

    def cpus(phase):
        return [float(by_worker[w][phase].get("COMPUTE_WALL(s)") or
                      by_worker[w][phase]["CPU(s)"]) for w in range(count)]

    hist = cpus(hist_phase)
    alloc = cpus(alloc_phase)
    reducer = cpus("REDUCER")
    protocol = [h + a for h, a in zip(hist, alloc)]
    # The new runtime CSV keeps the timing breakdown; only historical CSVs carry REALS_OWNED.
    reals = [by_worker[w]["REDUCER"].get("REALS_OWNED", "") for w in range(count)]
    rows.append(dict(zip(fields, (arm, name, job, workers, alpha, repetition,
                                  max(protocol), statistics.median(protocol), min(protocol),
                                  statistics.median(hist), statistics.median(alloc),
                                  max(reducer), statistics.median(reducer), min(reducer),
                                  ";".join(reals) if any(reals) else "",
                                  ";".join(f"{v:.6f}" for v in protocol),
                                  ";".join(f"{v:.6f}" for v in reducer)))))

rows.sort(key=lambda row: (row["Arm"], row["InputFile"], row["Job"], row["Repetition"]))
if args.output:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    destination = args.output.open("w", newline="")
else:
    import sys
    destination = sys.stdout
try:
    writer = csv.DictWriter(destination, fieldnames=fields)
    writer.writeheader()
    writer.writerows(rows)
finally:
    if args.output:
        destination.close()
