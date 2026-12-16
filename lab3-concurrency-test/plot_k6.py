# plot_k6.py
# Строит графики throughput(VU) и p95(VU) из сводки k6.
#
# Требуется: pip install matplotlib pandas
#
# Запуск:
#   python plot_k6.py scylla-benchmark-summary-write.csv write
#   python plot_k6.py scylla-benchmark-summary-read.csv read
#
# На выходе:
#   plot-<workload>.png — два графика рядом: throughput и p95/p50 по VU.

import csv
import sys
import os
import re
import matplotlib.pyplot as plt
import matplotlib.ticker as mticker

def vu_from_stage(stage):
    """measure_5 -> 5, warmup/cooldown/ramp_* -> None"""
    m = re.match(r'measure_(\d+)', stage)
    return int(m.group(1)) if m else None

def load_measure_rows(path):
    rows = []
    with open(path, newline='', encoding='utf-8') as f:
        for r in csv.DictReader(f):
            vu = vu_from_stage(r['stage'])
            if vu is None:
                continue
            rows.append({
                'vu': vu,
                'throughput': float(r['throughput_ops']),
                'avg': float(r['avg_ms']),
                'p50': float(r['p50_ms']),
                'p95': float(r['p95_ms']),
                'p99': float(r['p99_ms']),
                'err_pct': float(r['error_rate_pct']),
            })
    rows.sort(key=lambda x: x['vu'])
    return rows

def find_saturation(rows):
    """Точка, после которой throughput перестаёт расти >10% при следующем VU."""
    best_tp = 0.0
    best_vu = None
    for i, r in enumerate(rows):
        if r['throughput'] > best_tp:
            best_tp = r['throughput']
            best_vu = r['vu']
    return best_vu, best_tp

def plot(rows, workload, out_file):
    vus = [r['vu'] for r in rows]
    tp = [r['throughput'] for r in rows]
    avg = [r['avg'] for r in rows]
    p50 = [r['p50'] for r in rows]
    p95 = [r['p95'] for r in rows]
    p99 = [r['p99'] for r in rows]

    sat_vu, sat_tp = find_saturation(rows)

    fig, axes = plt.subplots(1, 2, figsize=(15, 6))
    fig.suptitle(f'k6 load experiment — {workload}', fontsize=15, fontweight='bold')

    # --- График 1: throughput(VU) ---
    ax1 = axes[0]
    ax1.plot(vus, tp, marker='o', linewidth=2, markersize=8, color='#1f77b4', label='throughput')
    ax1.set_xlabel('Concurrent VUs', fontsize=12)
    ax1.set_ylabel('Throughput, ops/s', fontsize=12)
    ax1.set_title('Throughput vs concurrency', fontsize=13)
    ax1.grid(True, alpha=0.3)
    ax1.set_xticks(vus)
    if sat_vu is not None:
        ax1.axvline(sat_vu, color='red', linestyle='--', alpha=0.7, label=f'saturation ≈ VU={sat_vu}')
        ax1.axhline(sat_tp, color='red', linestyle=':', alpha=0.4)
        ax1.annotate(f'max {sat_tp:.1f} ops/s',
                     xy=(sat_vu, sat_tp), xytext=(sat_vu, sat_tp * 0.85),
                     fontsize=10, color='red', ha='center',
                     bbox=dict(boxstyle='round,pad=0.3', fc='white', ec='red', alpha=0.8))
    ax1.legend(loc='lower right')

    # --- График 2: latency(VU) ---
    ax2 = axes[1]
    ax2.plot(vus, avg, marker='o', linewidth=2, markersize=7, color='#2ca02c', label='avg')
    ax2.plot(vus, p50, marker='s', linewidth=2, markersize=7, color='#17becf', label='p50')
    ax2.plot(vus, p95, marker='^', linewidth=2, markersize=7, color='#ff7f0e', label='p95')
    ax2.plot(vus, p99, marker='d', linewidth=2, markersize=7, color='#d62728', label='p99')
    ax2.set_xlabel('Concurrent VUs', fontsize=12)
    ax2.set_ylabel('Latency, ms', fontsize=12)
    ax2.set_title('Latency vs concurrency', fontsize=13)
    ax2.grid(True, alpha=0.3)
    ax2.set_xticks(vus)
    if sat_vu is not None:
        ax2.axvline(sat_vu, color='red', linestyle='--', alpha=0.7)
    ax2.legend(loc='upper left')

    plt.tight_layout()
    plt.savefig(out_file, dpi=150, bbox_inches='tight')
    print(f'График сохранён: {out_file}')
    plt.close()

def main():
    if len(sys.argv) < 3:
        print('Использование: python plot_k6.py <summary.csv> <write|read>')
        sys.exit(1)
    path, workload = sys.argv[1], sys.argv[2]
    if not os.path.exists(path):
        print(f'Файл не найден: {path}')
        sys.exit(1)
    rows = load_measure_rows(path)
    if not rows:
        print('Нет measure-ступеней в файле.')
        sys.exit(1)
    out = f'plot-{workload}.png'
    plot(rows, workload, out)

if __name__ == '__main__':
    main()