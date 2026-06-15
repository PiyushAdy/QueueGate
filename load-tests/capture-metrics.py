#!/usr/bin/env python3

import json
import os
import sys
import urllib.parse
import urllib.request


QUERIES = {
    "replica_up": 'up{job="queuegate"}',
    "api_requests_per_second": (
        'sum by (instance) (rate(http_server_requests_seconds_count'
        '{job="queuegate",uri=~"/api/.*"}[30s]))'
    ),
    "workload_requests_by_replica": (
        'sum by (instance,uri) (increase(http_server_requests_seconds_count'
        '{job="queuegate",method=~"GET|POST",uri=~".*(/queue|/me|/confirm)"}[30s]))'
    ),
    "api_errors_per_second": (
        'sum by (status) (rate(http_server_requests_seconds_count'
        '{job="queuegate",uri=~"/api/.*",status=~"[45].."}[30s]))'
    ),
    "postgres_pool_pending": "hikaricp_connections_pending",
    "postgres_pool_acquire_seconds": (
        "rate(hikaricp_connections_acquire_seconds_sum[30s]) / "
        "rate(hikaricp_connections_acquire_seconds_count[30s])"
    ),
    "postgres_connection_usage_seconds": (
        "rate(hikaricp_connections_usage_seconds_sum[30s]) / "
        "rate(hikaricp_connections_usage_seconds_count[30s])"
    ),
    "redis_command_seconds": (
        "sum by (db_operation) (rate(lettuce_seconds_sum[30s])) / "
        "sum by (db_operation) (rate(lettuce_seconds_count[30s]))"
    ),
    "waiting_entries": "max(queuegate_queue_waiting)",
    "claimed_entries": "max(queuegate_queue_claimed)",
    "admission_outcomes": "sum by (result) (rate(queuegate_admission_outcomes_total[30s]))",
    "hold_expiry_delay_seconds": "max(queuegate_hold_expiry_delay_seconds)",
    "outbox_pending": "max(queuegate_outbox_pending)",
    "outbox_oldest_seconds": "max(queuegate_outbox_oldest_seconds)",
}


def capture(start, end):
    port = os.environ.get("QUEUEGATE_PROMETHEUS_PORT", "19090")
    result = {}
    for name, query in QUERIES.items():
        params = urllib.parse.urlencode({"start": start, "end": end, "step": 5, "query": query})
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/v1/query_range?{params}", timeout=15) as response:
            document = json.load(response)
        if document.get("status") != "success":
            raise RuntimeError(f"Prometheus did not evaluate {name}")
        result[name] = document["data"]["result"]
    return result


if __name__ == "__main__":
    timestamp_start, timestamp_end = sys.argv[1:]
    json.dump(capture(timestamp_start, timestamp_end), sys.stdout, indent=2)
    print()
