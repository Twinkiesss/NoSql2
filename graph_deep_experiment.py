#!/usr/bin/env python3
"""Эксперимент: глубокий обход разреженного графа (цепочка) через /api/graph/benchmark/suite."""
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
        with urlopen(req, timeout=900) as resp:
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
    p.add_argument("--vertices", type=int_list, default=int_list("5000"))
    p.add_argument("--depths", type=int_list, default=int_list("100,500,1000,2000,4000"))
    p.add_argument("--runs", type=int, default=50)
    p.add_argument("--warmup", type=int, default=5)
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
        q = urlencode({
            "vertices": vertices,
            "depths": ",".join(str(d) for d in a.depths),
            "runs": a.runs,
            "warmup": a.warmup,
        })
        t0 = time.perf_counter()
        suite = api("/api/graph/benchmark/suite?" + q, "POST")
        wall_ms = (time.perf_counter() - t0) * 1000
        raw.append(suite)

        for point in suite.get("results", []):
            depth = point.get("depth")
            ev = min(depth + 1, vertices)
            ee = min(depth, vertices - 1)
            pv = point.get("processedVertices")
            pe = point.get("processedEdges")
            if pv != ev or pe != ee:
                problems.append(
                    f"vertices={vertices}, depth={depth}: V={pv}, E={pe}, ожидалось V={ev}, E={ee}"
                )

            row = {
                "vertices": suite.get("createdVertices"),
                "depth": depth,
                "warmup": suite.get("warmupRuns"),
                "runs": suite.get("measuredRuns"),
                "processedVertices": pv,
                "processedEdges": pe,
                "minMs": round(point.get("minMs", 0), 3),
                "medianMs": round(point.get("medianMs", 0), 3),
                "meanMs": round(point.get("meanMs", 0), 3),
                "p95Ms": round(point.get("p95Ms", 0), 3),
                "maxMs": round(point.get("maxMs", 0), 3),
                "verticesPerSecond": round(point.get("verticesPerSecond", 0), 2),
                "setupMs": round(suite.get("setupMs", 0), 3),
                "cleanupMs": round(suite.get("cleanupMs", 0), 3),
                "wallMs": round(wall_ms, 3),
                "recordedAt": datetime.now(timezone.utc).isoformat(),
            }
            rows.append(row)
            print(
                f"vertices={vertices} depth={depth}: V={pv} E={pe} "
                f"median={row['medianMs']}ms p95={row['p95Ms']}ms "
                f"setup={row['setupMs']}ms cleanup={row['cleanupMs']}ms"
            )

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
