#!/usr/bin/env python3
"""Строит график по результатам graph_deep_experiment.py.

Пример:
    python plot_graph_experiment.py
    python plot_graph_experiment.py --input graph-deep-experiment-results.csv --output graph-deep-experiment-plot.png
"""
import argparse
import csv
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt


def main():
    parser = argparse.ArgumentParser(description="График эксперимента глубокого обхода")
    parser.add_argument("--input", default="graph-deep-experiment-results.csv")
    parser.add_argument("--output", default="graph-deep-experiment-plot.png")
    args = parser.parse_args()

    with Path(args.input).open(encoding="utf-8-sig", newline="") as handle:
        rows = list(csv.DictReader(handle))
    if not rows:
        raise SystemExit(f"Нет строк в {args.input}")

    rows.sort(key=lambda row: (int(row["vertices"]), int(row["depth"])))
    depths = [int(row["depth"]) for row in rows]
    stats = {
        key: [float(row[key]) for row in rows]
        for key in ("minMs", "medianMs", "meanMs", "p95Ms", "maxMs")
    }
    processed_vertices = [int(row["processedVertices"]) for row in rows]
    processed_edges = [int(row["processedEdges"]) for row in rows]

    vertices_label = rows[0]["vertices"] if len({r["vertices"] for r in rows}) == 1 else "разные N"
    runs_label = rows[0]["runs"]
    warmup_label = rows[0]["warmup"]

    fig, (ax_latency, ax_elements) = plt.subplots(1, 2, figsize=(13, 5.2))

    ax_latency.plot(depths, stats["medianMs"], marker="o", linewidth=2.4, label="median")
    ax_latency.plot(depths, stats["meanMs"], marker="o", linestyle="--", label="mean")
    ax_latency.plot(depths, stats["p95Ms"], marker="o", linestyle="-.", label="p95")
    ax_latency.plot(depths, stats["maxMs"], marker="o", linestyle=":", label="max")
    ax_latency.plot(depths, stats["minMs"], marker="o", linestyle=":", label="min")
    ax_latency.set_title(f"Задержка обхода (N={vertices_label}, runs={runs_label}, warmup={warmup_label})")
    ax_latency.set_xlabel("Глубина обхода, depth")
    ax_latency.set_ylabel("Задержка, мс")
    ax_latency.set_xticks(depths)
    ax_latency.grid(True, alpha=0.3)
    ax_latency.legend(fontsize=8)

    ax_elements.plot(depths, processed_vertices, marker="o", linewidth=2.2, label="processedVertices")
    ax_elements.plot(depths, processed_edges, marker="s", linestyle="--", linewidth=2.2, label="processedEdges")
    ax_elements.set_title("Обработанные элементы разреженного графа")
    ax_elements.set_xlabel("Глубина обхода, depth")
    ax_elements.set_ylabel("Количество элементов")
    ax_elements.set_xticks(depths)
    ax_elements.grid(True, alpha=0.3)
    ax_elements.legend(fontsize=8)

    fig.suptitle("Эксперимент JanusGraph: глубокий обход разреженного графа", fontsize=13)
    fig.tight_layout(rect=(0, 0, 1, 0.95))
    output = Path(args.output)
    fig.savefig(output, dpi=160)
    plt.close(fig)
    print(f"График сохранён: {output}")


if __name__ == "__main__":
    main()
