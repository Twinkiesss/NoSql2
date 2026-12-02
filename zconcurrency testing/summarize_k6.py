# summarize_k6.py
# Восстанавливает stage по времени с начала прогона,
# т.к. тег stage в CSV отсутствует.

import csv
import sys
import os
from collections import defaultdict

# Структура stages (должна совпадать с buildStages() в scylla-benchmark.js)
STAGES_LAYOUT = [
    ('warmup', 20),
    ('ramp_1', 10), ('measure_1', 60),
    ('ramp_2', 10), ('measure_2', 60),
    ('ramp_3', 10), ('measure_3', 60),
    ('ramp_5', 10), ('measure_5', 60),
    ('ramp_10', 10), ('measure_10', 60),
    ('ramp_15', 10), ('measure_15', 60),
    ('ramp_20', 10), ('measure_20', 60),
    ('ramp_25', 10), ('measure_25', 60),
    ('cooldown', 10),
]

def percentile(sorted_vals, p):
    if not sorted_vals:
        return 0.0
    idx = int(round((p / 100.0) * (len(sorted_vals) - 1)))
    return sorted_vals[idx]

def stage_for_offset(offset_sec):
    """offset_sec — секунды от старта прогона. Возвращает (label, vu)."""
    acc = 0.0
    for label, dur in STAGES_LAYOUT:
        if offset_sec < acc + dur:
            vu = None
            if label.startswith('measure_'):
                vu = int(label.split('_')[1])
            elif label.startswith('ramp_'):
                vu = int(label.split('_')[1])
            return label, vu
        acc += dur
    return 'beyond', None

def summarize(input_file, workload):
    rows = []
    with open(input_file, newline='', encoding='utf-8') as f:
        for row in csv.DictReader(f):
            rows.append(row)

    # Игнорируем ::setup — это не нагрузка
    rows = [r for r in rows if r.get('group', '') != '::setup']

    # Определяем t0 = минимальный timestamp среди http_reqs с scenario
    ts_values = []
    for r in rows:
        if r.get('metric_name') == 'http_reqs' and r.get('scenario'):
            try:
                ts_values.append(float(r['timestamp']))
            except (ValueError, KeyError):
                pass
    if not ts_values:
        # fallback: любой timestamp
        for r in rows:
            try:
                ts_values.append(float(r['timestamp']))
            except (ValueError, KeyError):
                pass
    if not ts_values:
        print("Не найдено timestamp.")
        return
    t0 = min(ts_values)

    # Единицы: проверяем величину
    if t0 > 1e14:
        ts_div = 1e6  # микросекунды
    elif t0 > 1e11:
        ts_div = 1e3  # миллисекунды
    else:
        ts_div = 1.0  # секунды

    # Собираем по stage
    lat_by_stage = defaultdict(list)
    err_by_stage = defaultdict(int)
    reqs_by_stage = defaultdict(int)
    ts_by_stage = defaultdict(list)

    for r in rows:
        metric = r.get('metric_name', '')
        if metric not in ('http_req_duration', 'http_req_failed', 'http_reqs'):
            continue
        if not r.get('scenario'):
            continue  # только нагрузочные запросы
        try:
            ts = float(r['timestamp']) / ts_div
            val = float(r.get('metric_value', 0))
        except (ValueError, KeyError):
            continue
        offset = ts - t0 / ts_div if t0 > 1e11 else ts - t0
        # аккуратно: если ts_div=1, t0 уже в секундах
        if ts_div == 1.0:
            offset = ts - t0
        else:
            offset = ts - (t0 / ts_div)

        label, _ = stage_for_offset(offset)

        if metric == 'http_req_duration':
            lat_by_stage[label].append(val)
            ts_by_stage[label].append(ts)
        elif metric == 'http_reqs':
            reqs_by_stage[label] += int(val)
            ts_by_stage[label].append(ts)
        elif metric == 'http_req_failed' and val >= 0.5:
            err_by_stage[label] += 1

    # Сводка
    result = []
    order = ['warmup'] + [s[0] for s in STAGES_LAYOUT if s[0] != 'warmup']
    for label in order:
        lat = sorted(lat_by_stage.get(label, []))
        if not lat:
            continue
        ts = ts_by_stage.get(label, [])
        duration = (max(ts) - min(ts)) if len(ts) >= 2 else 0.0
        reqs = reqs_by_stage.get(label, 0) or len(lat)
        errors = err_by_stage.get(label, 0)
        throughput = reqs / duration if duration > 0 else 0.0
        err_rate = (errors / reqs * 100.0) if reqs > 0 else 0.0
        result.append({
            'workload': workload,
            'stage': label,
            'duration_s': round(duration, 1),
            'requests': reqs,
            'throughput_ops': round(throughput, 2),
            'avg_ms': round(sum(lat)/len(lat), 2),
            'p50_ms': round(percentile(lat, 50), 2),
            'p95_ms': round(percentile(lat, 95), 2),
            'p99_ms': round(percentile(lat, 99), 2),
            'max_ms': round(max(lat), 2),
            'errors': errors,
            'error_rate_pct': round(err_rate, 2),
        })

    out = f"scylla-benchmark-summary-{workload}.csv"
    if result:
        with open(out, 'w', newline='', encoding='utf-8') as f:
            w = csv.DictWriter(f, fieldnames=list(result[0].keys()))
            w.writeheader()
            w.writerows(result)
        print(f"Сводка: {out}\n")
        print(f"{'stage':>12} {'dur_s':>7} {'reqs':>7} {'ops/s':>8} "
              f"{'avg':>7} {'p50':>7} {'p95':>7} {'p99':>7} {'max':>7} "
              f"{'err':>4} {'err%':>5}")
        for r in result:
            print(f"{r['stage']:>12} {r['duration_s']:>7} {r['requests']:>7} "
                  f"{r['throughput_ops']:>8} {r['avg_ms']:>7} {r['p50_ms']:>7} "
                  f"{r['p95_ms']:>7} {r['p99_ms']:>7} {r['max_ms']:>7} "
                  f"{r['errors']:>4} {r['error_rate_pct']:>5}")
    else:
        print("Нет данных для сводки.")

if __name__ == '__main__':
    if len(sys.argv) < 3:
        print("Использование: python summarize_k6.py <input.csv> <write|read>")
        sys.exit(1)
    inp, wl = sys.argv[1], sys.argv[2]
    if wl not in ('write', 'read'):
        print("workload должен быть 'write' или 'read'")
        sys.exit(1)
    if not os.path.exists(inp):
        print(f"Файл не найден: {inp}")
        sys.exit(1)
    summarize(inp, wl)