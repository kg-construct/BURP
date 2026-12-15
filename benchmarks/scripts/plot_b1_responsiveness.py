#!/usr/bin/env python3
"""Generate a Doumont-style two-panel responsiveness figure from B1 CSV results."""

import csv
from pathlib import Path
import matplotlib.pyplot as plt
import matplotlib.ticker as ticker


def read_csv(path: Path) -> list[dict[str, float | None]]:
    with path.open(newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        rows = []
        for row in reader:
            parsed: dict[str, float | None] = {}
            for k, v in row.items():
                if k == "sweep_type":
                    continue
                parsed[k] = float(v) if v != "" else None
            rows.append(parsed)
        return rows


def extract_series(
    rows: list[dict[str, float | None]],
    x_key: str,
    y_key: str,
    y95_key: str,
) -> tuple[list[float], list[float], list[float]]:
    xs, ys, y95s = [], [], []
    for r in rows:
        x_val = r[x_key]
        y_val = r[y_key]
        y95_val = r[y95_key]
        if x_val is not None and y_val is not None and y95_val is not None:
            xs.append(x_val)
            ys.append(y_val)
            y95s.append(y95_val)
    return xs, ys, y95s


def format_count_label(val: float) -> str:
    n = int(val)
    if n >= 1_000_000:
        return f"{n // 1_000_000}M" if n % 1_000_000 == 0 else f"{n / 1_000_000:.1f}M"
    if n >= 1_000:
        return f"{n // 1_000}k"
    return str(n)


def style_axes(ax: plt.Axes, show_y_ticks: bool) -> None:
    ax.spines["top"].set_visible(False)
    ax.spines["right"].set_visible(False)
    ax.spines["left"].set_color("#888888")
    ax.spines["left"].set_linewidth(0.7)
    ax.spines["bottom"].set_color("#888888")
    ax.spines["bottom"].set_linewidth(0.7)
    ax.grid(False)
    ax.minorticks_off()

    ax.set_yscale("log")
    ax.set_ylim(5.0, 32000.0)
    ax.set_yticks([10, 100, 1000, 10000])
    ax.yaxis.set_minor_locator(ticker.NullLocator())
    ax.minorticks_off()
    if show_y_ticks:
        ax.set_yticklabels(["10 ms", "100 ms", "1 s", "10 s"], fontsize=8, color="#333333")
        ax.tick_params(axis="y", which="major", length=3.5, width=0.7, color="#888888")
    else:
        ax.set_yticklabels([])
        ax.tick_params(axis="y", which="both", length=0)

    ax.tick_params(axis="x", which="major", length=3.5, width=0.7, color="#888888", labelsize=8, colors="#333333")

    # Quiet Nielsen threshold lines
    for y_val in (100.0, 1000.0):
        ax.axhline(y_val, color="#BBBBBB", linestyle="--", linewidth=0.65, zorder=1)


def main() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    results_dir = repo_root / "benchmarks" / "target" / "perf-results"
    out_path = repo_root / "docs" / "article" / "figures" / "b1_responsiveness.pdf"
    out_path.parent.mkdir(parents=True, exist_ok=True)

    ds_rows = read_csv(results_dir / "b1_dataset_size.csv")
    ms_rows = read_csv(results_dir / "b1_mapping_size.csv")

    plt.rcParams.update({
        "font.family": "sans-serif",
        "font.sans-serif": ["DejaVu Sans", "Helvetica", "Arial"],
        "pdf.fonttype": 42,
        "ps.fonttype": 42,
    })

    fig, (ax_a, ax_b) = plt.subplots(
        1, 2,
        figsize=(7.2, 2.75),
        gridspec_kw={"width_ratios": [1.25, 1.0], "wspace": 0.16},
    )

    c_blue = "#1B6CA8"
    c_teal = "#2A9D8F"
    c_orange = "#D96B27"
    c_gray = "#8C8C8C"

    # ------------------------------------------------------------------
    # Panel (a): Dataset size (log x)
    # ------------------------------------------------------------------
    style_axes(ax_a, show_y_ticks=True)
    x_warm_a, y_warm_a, y_warm_a_95 = extract_series(ds_rows, "rows", "edit_trace_p50_ms", "edit_trace_p95_ms")
    x_indep_a, y_indep_a, y_indep_a_95 = extract_series(ds_rows, "rows", "edit_indep_p50_ms", "edit_indep_p95_ms")
    x_cold_a, y_cold_a, y_cold_a_95 = extract_series(ds_rows, "rows", "cold_trace_p50_ms", "cold_trace_p95_ms")
    x_val_a, y_val_a, y_val_a_95 = extract_series(ds_rows, "rows", "sync_val_p50_ms", "sync_val_p95_ms")
    x_c1_a, y_c1_a, y_c1_a_95 = extract_series(ds_rows, "rows", "carml_first_iter_p50_ms", "carml_first_iter_p95_ms")
    x_cf_a, y_cf_a, y_cf_a_95 = extract_series(ds_rows, "rows", "carml_batch_p50_ms", "carml_batch_p95_ms")

    max_x_a = max(x_warm_a)
    base_ticks = [100, 1000, 10000, 100000, 1000000, 5000000]
    ticks_a = [t for t in base_ticks if t <= max_x_a]
    if all(abs(max_x_a / t - 1.0) > 0.25 for t in ticks_a):
        ticks_a.append(int(max_x_a))
    ax_a.set_xscale("log")
    ax_a.set_xlim(75, max_x_a * 35)
    ax_a.set_xticks(ticks_a)
    ax_a.set_xticklabels([format_count_label(t) for t in ticks_a])
    ax_a.xaxis.set_minor_locator(ticker.NullLocator())

    ax_a.fill_between(x_cf_a, y_cf_a, y_cf_a_95, color=c_gray, alpha=0.14, linewidth=0, zorder=2)
    ax_a.fill_between(x_c1_a, y_c1_a, y_c1_a_95, color=c_gray, alpha=0.12, linewidth=0, zorder=2)
    ax_a.fill_between(x_val_a, y_val_a, y_val_a_95, color=c_orange, alpha=0.16, linewidth=0, zorder=2)
    ax_a.fill_between(x_cold_a, y_cold_a, y_cold_a_95, color=c_blue, alpha=0.14, linewidth=0, zorder=2)
    ax_a.fill_between(x_indep_a, y_indep_a, y_indep_a_95, color=c_teal, alpha=0.14, linewidth=0, zorder=2)
    ax_a.fill_between(x_warm_a, y_warm_a, y_warm_a_95, color=c_blue, alpha=0.18, linewidth=0, zorder=2)

    ax_a.plot(x_cf_a, y_cf_a, color=c_gray, lw=1.35, marker="o", ms=2.8, zorder=3)
    ax_a.plot(x_c1_a, y_c1_a, color=c_gray, lw=1.25, ls=":", marker="s", ms=2.6, zorder=3)
    ax_a.plot(x_val_a, y_val_a, color=c_orange, lw=1.6, marker="o", ms=3.0, zorder=4)
    ax_a.plot(x_cold_a, y_cold_a, color=c_blue, lw=1.5, ls="--", marker="o", ms=3.0, zorder=4)
    ax_a.plot(x_indep_a, y_indep_a, color=c_teal, lw=1.4, ls="-.", marker="o", ms=2.5, zorder=4)
    ax_a.plot(x_warm_a, y_warm_a, color=c_blue, lw=1.8, marker="o", ms=3.2, zorder=5)

    # Threshold annotations in empty upper-left whitespace
    ax_a.text(95, 118, "100 ms (instant.)", fontsize=7, color="#777777", va="bottom", ha="left")
    ax_a.text(95, 1180, "1 s (flow)", fontsize=7, color="#777777", va="bottom", ha="left")

    # Direct end-of-line labels relative to each series' last point
    ax_a.text(x_cf_a[-1] * 1.25, y_cf_a[-1], "CARML full", fontsize=7.5, color="#555555", va="center")
    ax_a.text(x_c1_a[-1] * 1.25, y_c1_a[-1] * 1.15, "CARML 1st iter.", fontsize=7.5, color="#555555", va="center")
    ax_a.text(x_val_a[-1] * 1.25, y_val_a[-1] * 0.90, "Cold validation", fontsize=7.5, color=c_orange, fontweight="bold", va="center")
    ax_a.text(x_cold_a[-1] * 1.25, y_cold_a[-1], "Cold open", fontsize=7.5, color=c_blue, va="center")
    ax_a.text(x_warm_a[-1] * 1.25, y_warm_a[-1] * 1.15, "Warm edit (coherent)", fontsize=7.5, color=c_blue, fontweight="bold", va="center")
    ax_a.text(x_indep_a[-1] * 1.25, y_indep_a[-1] * 0.65, "Warm edit (indep.)", fontsize=7.5, color=c_teal, va="center")

    ax_a.set_xlabel("Dataset size [rows]", fontsize=8.5, color="#222222", labelpad=5)
    ax_a.text(-0.14, 1.04, "Latency", transform=ax_a.transAxes, fontsize=8.5, color="#222222", ha="left", va="bottom")
    ax_a.set_title("(a) Dataset scaling (2 TMs, 1× join)", fontsize=8.5, color="#222222", pad=12, loc="center")

    # ------------------------------------------------------------------
    # Panel (b): Mapping size (linear x)
    # ------------------------------------------------------------------
    style_axes(ax_b, show_y_ticks=False)
    x_b = [r["num_triples_maps"] for r in ms_rows]
    ax_b.set_xlim(-2, 92)
    ax_b.set_xticks([1, 10, 25, 50])
    ax_b.set_xticklabels(["1", "10", "25", "50"])

    y_warm_b = [r["edit_trace_p50_ms"] for r in ms_rows]
    y_warm_b_95 = [r["edit_trace_p95_ms"] for r in ms_rows]
    y_indep_b = [r["edit_indep_p50_ms"] for r in ms_rows]
    y_indep_b_95 = [r["edit_indep_p95_ms"] for r in ms_rows]
    y_val_b = [r["sync_val_p50_ms"] for r in ms_rows]
    y_val_b_95 = [r["sync_val_p95_ms"] for r in ms_rows]
    y_cf_b = [r["carml_batch_p50_ms"] for r in ms_rows]
    y_cf_b_95 = [r["carml_batch_p95_ms"] for r in ms_rows]

    ax_b.fill_between(x_b, y_cf_b, y_cf_b_95, color=c_gray, alpha=0.14, linewidth=0, zorder=2)
    ax_b.fill_between(x_b, y_val_b, y_val_b_95, color=c_orange, alpha=0.16, linewidth=0, zorder=2)
    ax_b.fill_between(x_b, y_indep_b, y_indep_b_95, color=c_teal, alpha=0.14, linewidth=0, zorder=2)
    ax_b.fill_between(x_b, y_warm_b, y_warm_b_95, color=c_blue, alpha=0.18, linewidth=0, zorder=2)

    ax_b.plot(x_b, y_cf_b, color=c_gray, lw=1.35, marker="o", ms=2.8, zorder=3)
    ax_b.plot(x_b, y_val_b, color=c_orange, lw=1.6, marker="o", ms=3.0, zorder=4)
    ax_b.plot(x_b, y_indep_b, color=c_teal, lw=1.4, ls="-.", marker="o", ms=2.5, zorder=4)
    ax_b.plot(x_b, y_warm_b, color=c_blue, lw=1.8, marker="o", ms=3.2, zorder=5)

    lx_b = 52.5
    ax_b.text(lx_b, y_cf_b[-1], "CARML full", fontsize=7.5, color="#555555", va="center")
    ax_b.text(lx_b, y_val_b[-1], "Cold validation", fontsize=7.5, color=c_orange, fontweight="bold", va="center")
    ax_b.text(lx_b, y_warm_b[-1] * 1.12, "Warm edit (coherent)", fontsize=7.5, color=c_blue, fontweight="bold", va="center")
    ax_b.text(lx_b, y_indep_b[-1] * 0.62, "Warm edit (indep.)", fontsize=7.5, color=c_teal, va="center")

    ax_b.set_xlabel("Mapping size [TriplesMaps]", fontsize=8.5, color="#222222", labelpad=5)
    ax_b.set_title("(b) Mapping scaling (1k rows)", fontsize=8.5, color="#222222", pad=12, loc="center")

    fig.subplots_adjust(left=0.10, right=0.98, top=0.84, bottom=0.20)
    fig.savefig(out_path, format="pdf")
    print(f"Wrote {out_path}")


if __name__ == "__main__":
    main()
