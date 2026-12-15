#!/usr/bin/env python3
"""Generate a Doumont-style horizontal bar chart comparing edit operations at the largest swept row count."""

import csv
from pathlib import Path
import matplotlib.pyplot as plt


def read_largest_row(path: Path) -> dict[str, float]:
    with path.open(newline="", encoding="utf-8") as f:
        rows = [{k: float(v) for k, v in row.items()} for row in csv.DictReader(f)]
    return rows[-1]


def main() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    results_dir = repo_root / "benchmarks" / "target" / "perf-results"
    out_path = repo_root / "docs" / "article" / "figures" / "b1_edit_locality.pdf"
    out_path.parent.mkdir(parents=True, exist_ok=True)

    row = read_largest_row(results_dir / "b1_edit_locality.csv")
    row_count = int(row["rows"])
    row_label = f"{row_count // 1000}k" if row_count >= 1000 else str(row_count)

    items = [
        ("Cold open / source edit", row["cold_open_p50_ms"], "#8C8C8C"),
        ("Join key edit", row["join_key_edit_p50_ms"], "#D96B27"),
        ("Leaf POM edit", row["leaf_pom_edit_p50_ms"], "#1B6CA8"),
        ("Parent subject edit", row["parent_subject_edit_p50_ms"], "#2A9D8F"),
    ]
    # Sort descending so largest bar is at top
    items.sort(key=lambda t: t[1], reverse=True)

    labels = [t[0] for t in items]
    values = [t[1] for t in items]
    colors = [t[2] for t in items]

    plt.rcParams.update({
        "font.family": "sans-serif",
        "font.sans-serif": ["DejaVu Sans", "Helvetica", "Arial"],
        "pdf.fonttype": 42,
        "ps.fonttype": 42,
    })

    fig, ax = plt.subplots(figsize=(5.4, 2.05))

    y_pos = list(range(len(items)))
    ax.barh(y_pos, values, height=0.52, color=colors, edgecolor="none", zorder=3)
    ax.invert_yaxis()

    ax.axvline(100.0, color="#BBBBBB", linestyle="--", linewidth=0.75, zorder=2)
    ax.text(108.0, 3.28, "100 ms (instant.)", fontsize=7.5, color="#777777", va="center", ha="left")

    for i, val in enumerate(values):
        ax.text(
            val + 14.0, i, f"{val:.1f} ms",
            fontsize=8, color="#222222", va="center", ha="left", zorder=4,
            bbox={"facecolor": "white", "edgecolor": "none", "pad": 1.0},
        )

    ax.set_yticks(y_pos)
    ax.set_yticklabels(labels, fontsize=8.5, color="#222222")
    ax.tick_params(axis="y", which="both", length=0, pad=6)

    ax.set_xlim(0, max(values) * 1.18)
    ax.set_xticks([])
    ax.tick_params(axis="x", which="both", length=0)

    for spine in ("top", "right", "bottom"):
        ax.spines[spine].set_visible(False)
    ax.spines["left"].set_color("#888888")
    ax.spines["left"].set_linewidth(0.7)

    ax.set_title(f"Median latency by edit scope ({row_label} rows, 2 TMs) [ms]", fontsize=8.5, color="#222222", loc="left", pad=10)

    fig.subplots_adjust(left=0.31, right=0.97, top=0.80, bottom=0.08)
    fig.savefig(out_path, format="pdf")
    print(f"Wrote {out_path}")


if __name__ == "__main__":
    main()
