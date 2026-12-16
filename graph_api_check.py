#!/usr/bin/env python3
"""Быстрая проверка API и графовой части: python graph_api_check.py"""
import argparse
import base64
import json
import sys
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def call(base, path, auth, method="GET"):
    url = base.rstrip("/") + path
    req = Request(
        url,
        data=b"" if method == "POST" else None,
        method=method,
        headers={"Authorization": auth, "Accept": "application/json"},
    )
    try:
        with urlopen(req, timeout=120) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw) if raw.strip() else None
    except HTTPError as e:
        return e.code, e.read().decode("utf-8", errors="replace")
    except URLError as e:
        raise RuntimeError(f"{url}: {e.reason}. Запущен ли docker compose?") from e


def main():
    p = argparse.ArgumentParser(description="Проверка API и графа")
    p.add_argument("--base-url", default="http://localhost:8081")
    p.add_argument("--user", default="admin")
    p.add_argument("--password", default="admin123")
    p.add_argument("--no-sync", action="store_true")
    p.add_argument("--profile-output", default="")
    a = p.parse_args()

    auth = "Basic " + base64.b64encode(f"{a.user}:{a.password}".encode()).decode()
    api = lambda path, method="GET": call(a.base_url, path, auth, method)
    results = []

    def check(name, ok, info=""):
        results.append(bool(ok))
        print(f"[{'OK' if ok else 'FAIL'}] {name}" + (f" — {info}" if info else ""))

    st, health = api("/api/graph/health")
    check("GET /api/graph/health", st == 200 and health.get("available"), f"HTTP {st}")
    if not results[-1]:
        print("Граф недоступен, остальные проверки пропущены.")
        return 1

    st, events = api("/api/events")
    check("GET /api/events", st == 200 and isinstance(events, list), f"HTTP {st}, {len(events) if isinstance(events, list) else 0} events")
    st, _ = api("/api/action-history/health")
    check("GET /api/action-history/health", st == 200, f"HTTP {st}")

    if not a.no_sync:
        st, sync = api("/api/graph/sync", "POST")
        ok = st == 200 and sync.get("syncMode") == "incremental-upsert"
        check("POST /api/graph/sync", ok, f"HTTP {st}, vertices={sync.get('vertices') if isinstance(sync, dict) else '?'}")

    st, rec = api("/api/graph/reconcile")
    check("GET /api/graph/reconcile", st == 200 and rec.get("consistent"), f"consistent={rec.get('consistent') if isinstance(rec, dict) else '?'}")

    st, perms = api("/api/graph/users/admin/permissions")
    expected = {"EVENT_CREATE", "EVENT_DELETE", "EVENT_READ", "EVENT_UPDATE", "ROLE_MANAGE", "USER_MANAGE"}
    check("GET /api/graph/users/admin/permissions", st == 200 and set(perms) == expected, f"{len(perms) if isinstance(perms, list) else '?'} прав")

    q1 = urlencode({"vertexId": "user:admin", "depth": 1, "direction": "out"})
    st, n1 = api("/api/graph/neighbors?" + q1)
    check("GET /api/graph/neighbors depth=1 out", st == 200 and any(x.get("stableId") == "role:ADMIN" for x in n1), f"{len(n1) if isinstance(n1, list) else '?'} соседей")

    q2 = urlencode({"vertexId": "user:admin", "depth": 2, "direction": "both"})
    st, n2 = api("/api/graph/neighbors?" + q2)
    check("GET /api/graph/neighbors depth=2 both", st == 200 and any(x.get("depth") == 2 for x in n2), f"{len(n2) if isinstance(n2, list) else '?'} соседей")

    st, comps = api("/api/graph/components")
    check("GET /api/graph/components", st == 200 and isinstance(comps, list) and comps, f"{len(comps) if isinstance(comps, list) else '?'} компонент")

    st, prof = api("/api/graph/profile?" + urlencode({"vertexId": "user:admin"}))
    prof_ok = st == 200 and prof.get("index") == "byStableId" and prof.get("steps") and isinstance(prof.get("durationMs"), (int, float))
    check("GET /api/graph/profile", prof_ok, f"index={prof.get('index') if isinstance(prof, dict) else '?'}, durationMs={prof.get('durationMs') if isinstance(prof, dict) else '?'}")
    if prof_ok and a.profile_output:
        Path(a.profile_output).write_text(json.dumps(prof, ensure_ascii=False, indent=2), encoding="utf-8")

    st, stats = api("/api/graph/statistics")
    ok = st == 200 and stats.get("domainVertices", 0) > 0 and stats.get("benchmarkVertices") == 0 and stats.get("benchmarkEdges") == 0
    check("GET /api/graph/statistics", ok, f"domainV={stats.get('domainVertices') if isinstance(stats, dict) else '?'}, domainE={stats.get('domainEdges') if isinstance(stats, dict) else '?'}")

    passed = sum(results)
    print(f"\nИтого: {passed}/{len(results)} проверок успешно.")
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    for s in (sys.stdout, sys.stderr):
        if hasattr(s, "reconfigure"):
            s.reconfigure(encoding="utf-8")
    try:
        sys.exit(main())
    except Exception as e:
        print(f"ОШИБКА: {e}", file=sys.stderr)
        sys.exit(1)
