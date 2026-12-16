#!/usr/bin/env python3
"""Эксперимент: глубокий обход разреженного графа (цепочка) через /api/graph/benchmark/deep."""
import argparse
import base64
import csv
import json
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def int_list(raw):
    return [int(x) for x in raw.split(",") if x.strip()]


def call(base, path, auth, method="GET"):
    url = base.rstrip("/") + path
    req = Request(
        url,
        data=b"" if method == "POST" else None,
        method=method,
        headers={"Authorization": auth, "Accept": "application/json"},
    )
    try:
        with urlopen(req, timeout=300) as resp:
            raw = resp.read().decode("utf-8")
            return json.loads(raw) if raw.strip() else None
    except HTTPError as e:
        body = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {e.code} {url}: {body}") from e
    except URLError as e:
        raise RuntimeError(f"{url}: {e.reason}. Запущен ли docker compose?") from e


def main():
    p = argparse.ArgumentParser(description="Глубокий обход разреженного графа")
    p.add_argument("--base-url", default="http://localhost:8081")
    p.add_argument("--user", default="admin")
    p.add_argument("--password", default="admin123")
    p.add_argument("--vertices", type=int_list, default=int_list("1000"))
    p.add_argument("--depths", type=int_list, default=int_list("100,300,600,900"))
    p.add_argument("--runs", type=int, default=5)
    p.add_argument("--warmup", type=int, default=1)
    p.add_argument("--output", default="graph-deep-experiment-results.csv")
    p.add_argument("--json-output", default="")
    a = p.parse_args()

    auth = "Basic " + base64.b64encode(f"{a.user}:{a.password}".encode()).decode()
    api = lambda path, method="GET": call(a.base_url, path, auth, method)

    health = api("/api/graph/health")
    if not isinstance(health, dict) or not health.get("available"):
        print("ОШИБКА: граф недоступен (available=false)", file=sys.stderr)
        return 1

    rows, raw = [], []
    problems = []
    for vertices in a.vertices:
        for depth in a.depths:
            q = urlencode({"vertices": vertices, "depth": depth, "runs": a.runs, "warmup": a.warmup})
            t0 = time.perf_counter()
            r = api("/api/graph/benchmark/deep?" + q, "POST")
            wall_ms = (time.perf_counter() - t0) * 1000
            raw.append(r)

            ev = min(depth + 1, vertices)
            ee = min(depth, vertices - 1)
            if r.get("processedVertices") != ev or r.get("processedEdges") != ee:
                problems.append(f"vertices={vertices}, depth={depth}: V={r.get('processedVertices')}, E={r.get('processedEdges')}, ожидалось V={ev}, E={ee}")

            rows.append({
                "vertices": r.get("createdVertices"),
                "depth": r.get("requestedDepth"),
                "warmup": r.get("warmupRuns"),
                "runs": r.get("measuredRuns"),
                "processedVertices": r.get("processedVertices"),
                "processedEdges": r.get("processedEdges"),
                "minMs": round(r.get("minMs", 0), 3),
                "medianMs": round(r.get("medianMs", 0), 3),
                "meanMs": round(r.get("meanMs", 0), 3),
                "p95Ms": round(r.get("p95Ms", 0), 3),
                "maxMs": round(r.get("maxMs", 0), 3),
                "verticesPerSecond": round(r.get("verticesPerSecond", 0), 2),
                "wallMs": round(wall_ms, 3),
                "recordedAt": datetime.now(timezone.utc).isoformat(),
            })
            print(f"vertices={vertices} depth={depth}: V={r.get('processedVertices')} E={r.get('processedEdges')} "
                  f"median={rows[-1]['medianMs']}ms p95={rows[-1]['p95Ms']}ms")

    with Path(a.output).open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        writer.writeheader()
        writer.writerows(rows)
    print(f"CSV: {a.output}")

    if a.json_output:
        Path(a.json_output).write_text(json.dumps(raw, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"JSON: {a.json_output}")

    stats = api("/api/graph/statistics")
    if stats.get("benchmarkVertices", 0) != 0 or stats.get("benchmarkEdges", 0) != 0:
        problems.append(f"не очищены benchmark: V={stats.get('benchmarkVertices')}, E={stats.get('benchmarkEdges')}")

    if problems:
        for msg in problems:
            print("ПРОБЛЕМА:", msg, file=sys.stderr)
        return 2
    print("OK: benchmark-данные очищены.")
    return 0


if __name__ == "__main__":
    for s in (sys.stdout, sys.stderr):
        if hasattr(s, "reconfigure"):
            s.reconfigure(encoding="utf-8")
    try:
        sys.exit(main())
    except Exception as e:
        print(f"ОШИБКА: {e}", file=sys.stderr)
        sys.exit(1)
