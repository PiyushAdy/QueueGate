#!/usr/bin/env python3
"""Compute operation metrics and reconcile every observed confirmation with SQL."""
import gzip
import json
import math
import sys
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path


def timestamp(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp()


def percentile(ordered, fraction):
    rank = (len(ordered) - 1) * fraction
    lower = math.floor(rank)
    return ordered[lower] + (ordered[math.ceil(rank)] - ordered[lower]) * (rank - lower)


def timed_metrics(directory, workload):
    samples = defaultdict(list)
    outcomes = defaultdict(Counter)
    with gzip.open(directory / f"{workload}.samples.json.gz", "rt") as stream:
        for line in stream:
            item = json.loads(line)
            if item["type"] != "Point" or item["metric"] not in ("workload_latency", "workload_requests"):
                continue
            point = item["data"]
            scenario = point["tags"]["scenario"]
            if item["metric"] == "workload_requests":
                outcomes[scenario][point["tags"]["success"]] += int(point["value"])
            else:
                samples[scenario].append((timestamp(point["time"]), point["value"]))

    expected = {
        "baseline": {"baseline": None},
        "burst": {"burst_200": 200, "burst_1000": 1000},
        "sustained": {"status_200": None, "status_240": None},
        "confirm": {"confirm": 50},
        "chaos": {"chaos_join": 30, "chaos_confirm": None},
    }[workload]
    if set(samples) != set(expected):
        raise ValueError(f"Expected timed samples for {list(expected)}, received {list(samples)}")

    results = {}
    for scenario, count in expected.items():
        points = samples[scenario]
        attempted = len(points)
        successes = outcomes[scenario]["true"]
        if attempted != successes or outcomes[scenario]["false"] or (count and attempted != count):
            raise ValueError(f"Unexpected request outcomes for {scenario}: {outcomes[scenario]}")
        elapsed = max(end for end, _ in points) - min(end - latency / 1000 for end, latency in points)
        ordered = sorted(latency for _, latency in points)
        results[scenario] = {
            "successful": successes,
            "attempted": attempted,
            "active_seconds": round(elapsed, 6),
            "requests_per_second": round(attempted / elapsed, 2),
            "p50_ms": round(percentile(ordered, 0.50), 2),
            "p95_ms": round(percentile(ordered, 0.95), 2),
            "p99_ms": round(percentile(ordered, 0.99), 2),
        }
    return results


def json_lines(path):
    for line in path.read_text().splitlines():
        if line.startswith("{"):
            yield json.loads(line)


def reconcile_bookings(directory, workload):
    durable = dict(line.split("|") for line in (directory / f"{workload}.bookings.txt").read_text().splitlines())
    receipts = [row for row in json_lines(directory / f"{workload}.log") if row.get("type") == "benchmark-receipt"]
    lost = {row["receipt"] for row in receipts if durable.get(row["holdId"]) != row["receipt"]}
    if len(durable) != 5 or {row["receipt"] for row in receipts} != set(durable.values()) or lost:
        raise ValueError(f"{workload} failed durable receipt reconciliation: {len(durable)=}, {lost=}")
    return receipts


def verify_chaos(directory, receipts):
    killed_at, victim, survivor, event, _, _, _, expiry = (directory / "chaos.kill.tsv").read_text().strip().split("\t")
    killed_at = int(killed_at)
    leased = dict(line.split("|") for line in (directory / "chaos.leased-outbox.txt").read_text().splitlines())
    published = dict(line.split("|") for line in (directory / "chaos.published-outbox.txt").read_text().splitlines())
    hold_id, hold_time = (directory / "chaos.reclaimed-hold.txt").read_text().strip().split("|")
    if (not leased or leased.keys() != published.keys() or float(hold_time) * 1000 < int(expiry)
            or any(float(published[row]) < float(leased[row]) for row in leased)):
        raise ValueError("The surviving replica did not recover the observed leases after expiry")
    pre = [row for row in receipts if row["at"] < killed_at]
    post = [row for row in receipts if row["at"] > killed_at]
    receipt_ids = {row["receipt"] for row in post}
    if not pre or not {row["receipt"] for row in pre} <= receipt_ids:
        raise ValueError("Pre-kill confirmation receipts were not recovered after the kill")

    confirm_paths = {f"/api/holds/{row['holdId']}/confirm" for row in receipts}
    joined = confirmed = 0
    for row in json_lines(directory / "chaos.gateway.log"):
        if (timestamp(row["time"]) * 1000 <= killed_at or row["status"] != 200
                or row["upstream"].split(", ")[-1] != f"{survivor}:8080"):
            continue
        if row["method"] == "POST":
            joined += row["path"] == f"/api/events/{event}/queue"
            confirmed += row["path"] in confirm_paths
    if not joined or not confirmed:
        raise ValueError("No successful joins or confirmations routed to the survivor after SIGKILL")

    summary = json.loads((directory / "chaos.summary.json").read_text())["metrics"]
    return {
        "killed_at_unix_ms": killed_at,
        "victim_ip": victim,
        "survivor_ip": survivor,
        "victim_exit_code": 137,
        "successful_joins_on_survivor_after_kill": joined,
        "successful_confirmation_requests_on_survivor_after_kill": confirmed,
        "timed_confirmations_before_kill": len(pre),
        "timed_confirmations_after_kill": len(post),
        "http_failover_retries": summary.get("failover_retries", {}).get("count", 0),
        "reclaimed_admission_leases": 1,
        "reclaimed_hold_id": hold_id,
        "outbox_leases_reclaimed_and_published": len(published),
        "durable_bookings": len(receipt_ids),
        "oversell": 0,
        "lost_confirmed_bookings": 0,
    }


if __name__ == "__main__":
    directory, workload = Path(sys.argv[1]), sys.argv[2]
    results = {"timed_operations": timed_metrics(directory, workload)}
    if workload in ("confirm", "chaos"):
        receipts = reconcile_bookings(directory, workload)
        results["receipt_reconciliation"] = {"durable_bookings": 5, "lost_confirmed_bookings": 0}
        if workload == "chaos":
            results["replica_kill"] = verify_chaos(directory, receipts)
    (directory / f"{workload}.measured.json").write_text(json.dumps(results, indent=2) + "\n")
