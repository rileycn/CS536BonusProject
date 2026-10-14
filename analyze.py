#!/usr/bin/env python3
"""Usage: python3 analyze.py [raw_logs_dir] [figures_dir]
Reads every run CSV written by the phone app and produces figures + summary tables.
File names look like <scenario>_runNN.csv, so scenario = everything before _run."""
import glob, os, re, sys
from collections import defaultdict
import numpy as np
import pandas as pd
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

RAW = sys.argv[1] if len(sys.argv) > 1 else "raw_logs"
OUT = sys.argv[2] if len(sys.argv) > 2 else "figures"
os.makedirs(OUT, exist_ok=True)

def num(s):
    return pd.to_numeric(s, errors="coerce").dropna()

pool = defaultdict(lambda: defaultdict(list))   # scenario -> metric -> samples pooled over runs
runs = []

for f in sorted(glob.glob(os.path.join(RAW, "*.csv"))):
    name = os.path.splitext(os.path.basename(f))[0]
    m = re.match(r"(.+)_run(\d+)$", name)
    scen = m.group(1) if m else name
    df = pd.read_csv(f, dtype=str)
    if len(df) < 3:
        continue
    ev = lambda e: df[df.event == e]
    t = pd.to_numeric(df.t_ms, errors="coerce")
    dur = max((t.iloc[-1] - t.iloc[0]) / 1000.0, 1.0)

    sec = ev("sec")
    sec = sec[pd.to_numeric(sec.a, errors="coerce") > 0]          # seconds where video was flowing
    fps, up, dn = num(sec.a), num(sec.b) / 1e6, num(sec.c) / 1e3
    mj, jit = num(sec.d) / 1e6, num(sec.e)
    gaps = num(ev("frame").b)
    rtt = num(ev("rtt").a)
    n_ping = len(ev("ping_rx"))
    stall = num(ev("stall").a)
    discs = int((ev("conn").a == "disconnect").sum())
    se = ev("search")
    api = num(se.b)
    ok = pd.to_numeric(se.c, errors="coerce")
    ok_ids = set(se[ok == 1].a)
    t2 = ev("t2r")
    t2 = t2[t2.a.isin(ok_ids)]
    t2r = num(t2.b)

    for key, vals in [("up", up), ("down", dn), ("laptop", mj), ("jitter", jit), ("fps", fps),
                      ("gap", gaps), ("rtt", rtt), ("api", api), ("t2r", t2r)]:
        pool[scen][key].extend(vals.tolist())

    runs.append(dict(
        run=name, scenario=scen, duration_s=round(dur, 1),
        fps_mean=fps.mean(), up_mbps_mean=up.mean(), down_kbps_mean=dn.mean(),
        jitter_ms_mean=jit.mean(), gap_p95_ms=gaps.quantile(.95),
        rtt_median_ms=rtt.median(), rtt_p95_ms=rtt.quantile(.95),
        ping_loss_pct=100 * (1 - len(rtt) / max(1, n_ping)),
        stalls=len(stall), stalls_per_min=len(stall) / (dur / 60), stall_time_s=stall.sum() / 1000,
        disconnects=discs, searches=len(se),
        search_fail_pct=100 * (1 - ok.mean()) if len(se) else np.nan,
        api_median_ms=api.median(), tap_to_result_median_ms=t2r.median()))

if not runs:
    sys.exit(f"No usable CSVs found in {RAW}")

R = pd.DataFrame(runs)
R.to_csv(os.path.join(OUT, "summary_by_run.csv"), index=False)
scens = sorted(pool)

rows = []
for s in scens:
    for k, v in pool[s].items():
        if v:
            a = np.array(v)
            rows.append(dict(scenario=s, metric=k, n=len(a), mean=a.mean(), median=np.median(a),
                             p95=np.percentile(a, 95), max=a.max()))
pd.DataFrame(rows).to_csv(os.path.join(OUT, "pooled_stats.csv"), index=False)
R.groupby("scenario").mean(numeric_only=True).round(2).to_csv(os.path.join(OUT, "summary_by_scenario.csv"))

def finish(fig, fname):
    fig.tight_layout()
    fig.savefig(os.path.join(OUT, fname), dpi=200)
    plt.close(fig)

def cdf(metric, xlabel, fname, logx=False):
    fig, ax = plt.subplots(figsize=(5, 3.4))
    for s in scens:
        x = np.sort(pool[s][metric])
        if len(x):
            ax.plot(x, np.arange(1, len(x) + 1) / len(x), label=f"{s} (n={len(x)})")
    if logx: ax.set_xscale("log")
    ax.set_xlabel(xlabel); ax.set_ylabel("CDF"); ax.grid(alpha=.3); ax.legend(fontsize=7)
    finish(fig, fname)

def box_pool(metric, ylabel, fname):
    fig, ax = plt.subplots(figsize=(5, 3.4))
    data = [pool[s][metric] or [np.nan] for s in scens]
    ax.boxplot(data, showfliers=False); ax.set_xticklabels(scens, rotation=20, fontsize=8)
    ax.set_ylabel(ylabel); ax.grid(alpha=.3)
    finish(fig, fname)

def box_runs(col, ylabel, fname):
    fig, ax = plt.subplots(figsize=(5, 3.4))
    data = [R[R.scenario == s][col].dropna().tolist() or [np.nan] for s in scens]
    ax.boxplot(data); ax.set_xticklabels(scens, rotation=20, fontsize=8)
    ax.set_ylabel(ylabel); ax.grid(alpha=.3)
    finish(fig, fname)

box_pool("up", "Uplink throughput glasses->phone (Mbps)", "fig_uplink.png")
box_pool("down", "Downlink phone->glasses (kbps)", "fig_downlink.png")
box_pool("jitter", "Frame jitter: std of inter-arrival (ms, per second)", "fig_jitter.png")
box_pool("fps", "Received frame rate (fps)", "fig_fps.png")
cdf("rtt", "App-level RTT (ms)", "fig_rtt_cdf.png", logx=True)
cdf("gap", "Frame inter-arrival time (ms)", "fig_gap_cdf.png", logx=True)
cdf("t2r", "Tap -> result displayed (ms)", "fig_tap_to_result_cdf.png")
cdf("api", "API call time (ms)", "fig_api_cdf.png")
box_runs("stalls_per_min", "Stalls per minute (gap > 200 ms)", "fig_stalls.png")

fig, axs = plt.subplots(1, 3, figsize=(10, 3.2))
g = R.groupby("scenario").mean(numeric_only=True).reindex(scens)
for ax, col, lab in zip(axs, ["disconnects", "search_fail_pct", "ping_loss_pct"],
                        ["Disconnects per run", "Search failures (%)", "Ping loss (%)"]):
    ax.bar(range(len(scens)), g[col].fillna(0)); ax.set_xticks(range(len(scens)))
    ax.set_xticklabels(scens, rotation=20, fontsize=8); ax.set_ylabel(lab); ax.grid(alpha=.3, axis="y")
finish(fig, "fig_failures.png")

print(f"{len(R)} runs, {R.duration_s.sum() / 60:.1f} min total, scenarios: {scens}")
print(R.groupby("scenario").agg(runs=("run", "count"), minutes=("duration_s", lambda x: x.sum() / 60)).round(1))
print(f"Figures + tables written to {OUT}/")
