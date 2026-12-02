#!/usr/bin/env python3
"""
Бенчмарк ScyllaDB: N write + N read с заданным consistency level.
Замер per-request latency через time.perf_counter().
Возвращает JSON: {consistency, op_count, write: {...}, read: {...}}.
"""
import argparse
import json
import time
import uuid
import sys
import math
import warnings
from datetime import datetime, timezone

warnings.filterwarnings("ignore", category=DeprecationWarning)

from cassandra.cluster import Cluster
from cassandra import ConsistencyLevel
from cassandra.policies import DCAwareRoundRobinPolicy

BUCKET_COUNT = 16
KEYSPACE = "library_events"

CONSISTENCY_MAP = {
    "QUORUM": ConsistencyLevel.QUORUM,
    "ALL": ConsistencyLevel.ALL,
    "ONE": ConsistencyLevel.ONE,
    "LOCAL_QUORUM": ConsistencyLevel.LOCAL_QUORUM,
}


def java_hash(s: str) -> int:
    h = 0
    for ch in s:
        h = (31 * h + ord(ch)) & 0xFFFFFFFF
        if h >= 0x80000000:
            h -= 0x100000000
    return h


def object_hash(object_id: str) -> int:
    return java_hash(object_id) % BUCKET_COUNT


def stats(latencies):
    if not latencies:
        return {"avg_ms": 0.0, "p95_ms": 0.0, "min_ms": 0.0, "max_ms": 0.0}
    s = sorted(latencies)
    avg = sum(s) / len(s)
    idx = max(0, int(math.ceil(0.95 * len(s)) - 1))
    return {
        "avg_ms": round(avg, 3),
        "p95_ms": round(s[idx], 3),
        "min_ms": round(s[0], 3),
        "max_ms": round(s[-1], 3),
    }


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--host", default="scylla1")
    p.add_argument("--datacenter", default="datacenter1")
    p.add_argument("--consistency", default="QUORUM")
    p.add_argument("--op-count", type=int, default=100)
    p.add_argument("--object-id", default=None)
    args = p.parse_args()

    if args.consistency not in CONSISTENCY_MAP:
        print(f"Unknown consistency: {args.consistency}", file=sys.stderr)
        sys.exit(1)

    cl = CONSISTENCY_MAP[args.consistency]
    object_id = args.object_id or f"raw-{args.consistency}-{uuid.uuid4().hex[:8]}"
    obj_hash = object_hash(object_id)
    bucket_date = datetime.now(timezone.utc).date()

    cluster = Cluster(
        contact_points=[args.host],
        load_balancing_policy=DCAwareRoundRobinPolicy(local_dc=args.datacenter),
    )
    session = cluster.connect(KEYSPACE)

    insert_cql = (
        f"INSERT INTO {KEYSPACE}.action_by_object_bucket "
        "(bucket_date, object_hash, object_id, event_time, event_id, user_id, action) "
        "VALUES (?, ?, ?, ?, ?, ?, ?)"
    )
    select_cql = (
        f"SELECT * FROM {KEYSPACE}.action_by_object_bucket "
        "WHERE bucket_date=? AND object_hash=? AND object_id=?"
    )

    insert_ps = session.prepare(insert_cql)
    insert_ps.consistency_level = cl
    select_ps = session.prepare(select_cql)
    select_ps.consistency_level = cl

    # --- WRITE ---
    write_lat = []
    write_ok = 0
    write_err = 0
    write_total_start = time.perf_counter()
    for _ in range(args.op_count):
        eid = str(uuid.uuid4())                  # ← str, не UUID
        now = datetime.now(timezone.utc)
        t0 = time.perf_counter()
        try:
            session.execute(insert_ps, (bucket_date, obj_hash, object_id, now, eid, "raw-bench", "VIEW"))
            t1 = time.perf_counter()
            write_lat.append((t1 - t0) * 1000.0)
            write_ok += 1
        except Exception as e:
            t1 = time.perf_counter()
            write_err += 1
            if write_err <= 3:
                print(f"WRITE ERROR: {type(e).__name__}: {e}", file=sys.stderr)
    write_total_elapsed = time.perf_counter() - write_total_start

    # --- READ ---
    read_lat = []
    read_ok = 0
    read_err = 0
    read_total_start = time.perf_counter()
    for _ in range(args.op_count):
        t0 = time.perf_counter()
        try:
            list(session.execute(select_ps, (bucket_date, obj_hash, object_id)))
            t1 = time.perf_counter()
            read_lat.append((t1 - t0) * 1000.0)
            read_ok += 1
        except Exception:
            t1 = time.perf_counter()
            read_err += 1
    read_total_elapsed = time.perf_counter() - read_total_start

    cluster.shutdown()

    ws = stats(write_lat)
    rs = stats(read_lat)

    result = {
        "consistency": args.consistency,
        "op_count": args.op_count,
        "object_id": object_id,
        "object_hash": obj_hash,
        "bucket_date": str(bucket_date),
        "write": {
            "success": write_ok,
            "errors": write_err,
            "elapsed_sec": round(write_total_elapsed, 3),
            "throughput": round(write_ok / write_total_elapsed, 2) if write_total_elapsed > 0 else 0,
            "avg_ms": ws["avg_ms"],
            "p95_ms": ws["p95_ms"],
            "min_ms": ws["min_ms"],
            "max_ms": ws["max_ms"],
            "availability": round(100.0 * write_ok / args.op_count, 2),
        },
        "read": {
            "success": read_ok,
            "errors": read_err,
            "elapsed_sec": round(read_total_elapsed, 3),
            "throughput": round(read_ok / read_total_elapsed, 2) if read_total_elapsed > 0 else 0,
            "avg_ms": rs["avg_ms"],
            "p95_ms": rs["p95_ms"],
            "min_ms": rs["min_ms"],
            "max_ms": rs["max_ms"],
            "availability": round(100.0 * read_ok / args.op_count, 2),
        },
    }
    print(json.dumps(result))


if __name__ == "__main__":
    main()