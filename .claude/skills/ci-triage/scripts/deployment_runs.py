#!/usr/bin/env python3

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

"""Recent GitHub Actions workflow runs of canton-network-internal: a swim-lane HTML page and JSON lines.

The deployments and cluster tests of canton-network-internal moved from CircleCI to GitHub Actions in 2026-11
(canton-network-internal #8425, #8515). This lists the runs of the workflows whose file name matches --workflow, passed
runs included: one lane per workflow in the HTML (the swim-lane view of scripts/deployments.py, splice 2492dd0f53),
one JSON object per run in the JSONL file.

Needs a gh login that can read the Actions runs of DACH-NY/canton-network-internal; in the sandbox the proxy
provides it if its token has that access. Usage, from the repo root:
  direnv exec . .claude/skills/ci-triage/scripts/deployment_runs.py                       # deploy_* and ciperiodic_*, last 7 days
  direnv exec . .claude/skills/ci-triage/scripts/deployment_runs.py --days 3 --workflow 'ciperiodic_.*' --excerpts --open
Writes log/ci-triage-export/deployment-runs-<UTC date>.{html,jsonl} of this checkout and prints the command that
opens the page (--open opens it).

Per run: workflow (file, name), run (id, number, attempt, event, status, created, started, stopped, url), head
(branch, revision, commit subject) and actor; for runs that did not succeed, their jobs (name, id, status, started,
stopped, url). With --excerpts, each failed job also gets its failed steps and, from its log, the last lines before
its first `##[error]` (ANSI codes and timestamps stripped), the cn-test-failures issue URL printed by its notification
step, and the splice commit its checkout logged; `log_unavailable` if GitHub has no log for the job (a runner that
died, or an expired log).
"""
import argparse
import datetime
import html
import json
import pathlib
import re
import shlex
import subprocess
import sys
import time
import webbrowser
from typing import Any

from export_dir import export_root

REPO = "DACH-NY/canton-network-internal"
DEFAULT_WORKFLOWS = r"(deploy|ciperiodic)_.*"
# The runs endpoint returns at most 1000 runs for a filtered query.
RUNS_CAP = 1000
FAILED = ("failure", "timed_out", "startup_failure")
NOT_SUCCESSFUL_JOB = FAILED + ("cancelled",)
ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
TIMESTAMP = re.compile(r"^\d{4}-\d\d-\d\dT[\d:.]+Z ")
ISSUE_URL = re.compile(r"https://github\.com/DACH-NY/cn-test-failures/issues/\d+")
SPLICE_COMMIT = re.compile(r"(?:Submodule path 'splice': checked out '|Set Splice commit to:?\s*)([0-9a-f]{7,40})")

PX_PER_HOUR = 100
STATUS_COLORS = {
    "success": "#2ecc71",
    "in_progress": "#3498db",
    "queued": "#9b59b6",
    "waiting": "#9b59b6",
    "action_required": "#9b59b6",
    "failure": "#e74c3c",
    "timed_out": "#e74c3c",
    "startup_failure": "#c0392b",
    "cancelled": "#95a5a6",
    "skipped": "#bdc3c7",
    "neutral": "#bdc3c7",
    "unknown": "#34495e",
}
LEGEND = [
    ("success", "success"),
    ("in_progress", "running"),
    ("queued", "queued/waiting"),
    ("failure", "failure/timed out"),
    ("startup_failure", "startup failure"),
    ("cancelled", "cancelled"),
    ("skipped", "skipped"),
]


def gh(args: list[str]) -> str:
    """Run `gh api` and return its output; retries server errors and rate limits."""
    for attempt in range(4):
        res = subprocess.run(["gh", "api", *args], capture_output=True, text=True)
        if res.returncode == 0 or not re.search(r"HTTP 5\d\d|rate limit", res.stderr):
            break
        time.sleep(5 * (attempt + 1))
    # range(4) always assigns res; mypy does not infer nonempty ranges.
    if res.returncode != 0:  # type: ignore[possibly-undefined]
        raise SystemExit(f"gh api {' '.join(args)} failed ({res.returncode}):\n{res.stderr.strip()}")
    return res.stdout


def gh_items(path: str, field: str) -> list[dict[str, Any]]:
    """All items of the list `field` of a paginated endpoint."""
    out = gh(["--paginate", path, "--jq", f".{field}[]"])
    return [json.loads(line) for line in out.splitlines() if line.strip()]


def job_log(job_id: int) -> str | None:
    """The plain-text log of a job, or None once GitHub has expired it."""
    # Newer gh refuses to print a response with terminal escape codes without this flag; older gh does not know it.
    for flags in (["--allow-escape-sequences"], []):
        res = subprocess.run(["gh", "api", *flags, f"repos/{REPO}/actions/jobs/{job_id}/logs"],
                             capture_output=True, text=True, errors="replace")
        if res.returncode == 0:
            return res.stdout
        if "unknown flag" not in res.stderr:
            return None
    return None


def parse_time(s: str | None) -> datetime.datetime | None:
    if not s:
        return None
    try:
        dt = datetime.datetime.fromisoformat(s.replace("Z", "+00:00"))
    except ValueError:
        return None
    return dt if dt.tzinfo else dt.replace(tzinfo=datetime.timezone.utc)


def run_status(run: dict[str, Any]) -> str:
    """The conclusion of a completed run, else its status (queued, in_progress, waiting, ...)."""
    if run.get("status") == "completed":
        return str(run.get("conclusion") or "unknown")
    return str(run.get("status") or "unknown")


def log_details(log: str, failed_steps: list[str], lines: int) -> dict[str, Any]:
    text = [TIMESTAMP.sub("", ANSI.sub("", ln)) for ln in log.replace("\r", "\n").split("\n")]
    first_error = next((i for i, ln in enumerate(text) if ln.startswith("##[error]")), len(text) - 1)
    tail = [ln[:300] for ln in text[: first_error + 1] if ln.strip()][-lines:]
    issue = ISSUE_URL.search(log)
    commit = SPLICE_COMMIT.search(log)
    return {
        "failed_steps": failed_steps,
        "excerpt": tail,
        "issue_url": issue.group(0) if issue else None,
        "splice_commit": commit.group(1) if commit else None,
    }


def collect_runs(name_re: re.Pattern[str], since: datetime.datetime, excerpts: bool, lines: int) -> list[dict[str, Any]]:
    workflows = [
        w for w in gh_items(f"repos/{REPO}/actions/workflows?per_page=100", "workflows")
        if name_re.fullmatch(pathlib.PurePosixPath(w.get("path") or "").stem)
    ]
    print(f"{len(workflows)} workflows match", file=sys.stderr)
    created = f">={since:%Y-%m-%dT%H:%M:%SZ}"
    runs: list[dict[str, Any]] = []
    for w in workflows:
        file = pathlib.PurePosixPath(w["path"]).stem
        wf_runs = gh_items(f"repos/{REPO}/actions/workflows/{w['id']}/runs?per_page=100&created={created}",
                           "workflow_runs")
        if len(wf_runs) >= RUNS_CAP:
            print(f"  warn: {file} has at least {RUNS_CAP} runs, older ones are missing", file=sys.stderr)
        for r in wf_runs:
            status = run_status(r)
            run: dict[str, Any] = {
                "workflow_file": file,
                "workflow": r.get("name") or w.get("name"),
                "run_id": r.get("id"),
                "run_number": r.get("run_number"),
                "attempt": r.get("run_attempt"),
                "event": r.get("event"),
                "branch": r.get("head_branch"),
                "revision": r.get("head_sha"),
                "commit_subject": ((r.get("head_commit") or {}).get("message") or "").split("\n")[0] or None,
                "actor": (r.get("triggering_actor") or r.get("actor") or {}).get("login"),
                "status": status,
                "created_at": r.get("created_at"),
                "started_at": r.get("run_started_at"),
                "stopped_at": r.get("updated_at") if r.get("status") == "completed" else None,
                "url": r.get("html_url"),
            }
            if status != "success":
                jobs = []
                for j in gh_items(f"repos/{REPO}/actions/runs/{r['id']}/jobs?per_page=100&filter=latest", "jobs"):
                    job: dict[str, Any] = {
                        "name": j.get("name"),
                        "job_id": j.get("id"),
                        "status": run_status(j),
                        "started_at": j.get("started_at"),
                        "stopped_at": j.get("completed_at"),
                        "url": j.get("html_url"),
                    }
                    if excerpts and job["status"] in FAILED and j.get("id"):
                        steps = [s.get("name") for s in j.get("steps") or [] if s.get("conclusion") in FAILED]
                        log = job_log(int(j["id"]))
                        # No log (and often no failed step) when the runner died before uploading it.
                        job.update(log_details(log, steps, lines) if log is not None
                                   else {"failed_steps": steps, "log_unavailable": True})
                    jobs.append(job)
                run["jobs"] = jobs
            runs.append(run)
        print(f"  {file}: {len(wf_runs)} runs", file=sys.stderr)
    runs.sort(key=lambda r: (r["workflow_file"], r["created_at"] or ""))
    return runs


# ---------------------------------------------------------------- HTML


def fmt_time(dt: datetime.datetime) -> str:
    return dt.astimezone().strftime("%b %d %H:%M")


def fmt_duration(delta: datetime.timedelta) -> str:
    m, s = divmod(int(delta.total_seconds()), 60)
    h, m = divmod(m, 60)
    return f"{h}h {m}m" if h else f"{m}m {s}s"


def px(delta: datetime.timedelta) -> float:
    return delta.total_seconds() * PX_PER_HOUR / 3600


def tooltip(r: dict[str, Any], start: datetime.datetime, end: datetime.datetime) -> str:
    rows = [
        f'<div class="tip-title">{html.escape(r["workflow"] or "")} #{r["run_number"]}'
        + (f' (attempt {r["attempt"]})' if (r.get("attempt") or 1) > 1 else "") + "</div>",
        f'<div><span class="tip-k">status</span> {html.escape(r["status"])}</div>',
        f'<div><span class="tip-k">start</span> {html.escape(fmt_time(start))}</div>',
        f'<div><span class="tip-k">end</span> {html.escape(fmt_time(end)) if r["stopped_at"] else "running"}</div>',
        f'<div><span class="tip-k">duration</span> {html.escape(fmt_duration(end - start))}</div>',
        f'<div><span class="tip-k">event</span> {html.escape(r.get("event") or "?")}</div>',
    ]
    if r.get("branch"):
        rows.append(f'<div><span class="tip-k">branch</span> {html.escape(r["branch"])} '
                    f'({html.escape((r.get("revision") or "")[:8])})</div>')
    if r.get("commit_subject"):
        subj = r["commit_subject"]
        rows.append(f'<div><span class="tip-k">commit</span> '
                    f'{html.escape(subj if len(subj) <= 70 else subj[:67] + "…")}</div>')
    if r.get("actor"):
        rows.append(f'<div><span class="tip-k">by</span> {html.escape(r["actor"])}</div>')
    jobs = r.get("jobs") or []
    if jobs:
        counts: dict[str, int] = {}
        for j in jobs:
            counts[j["status"]] = counts.get(j["status"], 0) + 1
        parts = ", ".join(f"{v} {html.escape(k)}" for k, v in sorted(counts.items()))
        rows.append(f'<div><span class="tip-k">jobs</span> {len(jobs)} ({parts})</div>')
    failed = [j for j in jobs if j["status"] in NOT_SUCCESSFUL_JOB]
    if failed:
        rows.append('<div class="tip-failed-h">failed jobs</div>')
        for j in failed:
            rows.append(f'<a class="tip-job" href="{html.escape(j["url"] or r["url"], quote=True)}" target="_blank" '
                        f'rel="noopener">{html.escape(j["name"] or "?")} '
                        f'<span class="tip-job-status">[{html.escape(j["status"])}]</span></a>')
            if j.get("issue_url"):
                rows.append(f'<a class="tip-job tip-issue" href="{html.escape(j["issue_url"], quote=True)}" '
                            f'target="_blank" rel="noopener">↳ {html.escape(j["issue_url"].rsplit("/", 2)[-2] + " #" + j["issue_url"].rsplit("/", 1)[-1])}</a>')
    return f'<div class="tooltip"><div class="tooltip-inner">{"".join(rows)}</div></div>'


def render_html(runs: list[dict[str, Any]], window_start: datetime.datetime, window_end: datetime.datetime,
                now: datetime.datetime, days: float, workflow_re: str) -> str:
    track_width = px(window_end - window_start)
    ticks = []
    t = window_start.astimezone().replace(minute=0, second=0, microsecond=0) + datetime.timedelta(hours=1)
    while t <= window_end:
        day = t.hour == 0
        label = t.strftime("%b %d") if day else f"{t.hour}:00"
        ticks.append(f'<div class="tick{" day" if day else ""}" style="left:{px(t - window_start):.1f}px">'
                     f'{html.escape(label)}</div>')
        t += datetime.timedelta(hours=1)

    lanes: dict[str, list[dict[str, Any]]] = {}
    for r in runs:
        lanes.setdefault(r["workflow_file"], []).append(r)
    labels, tracks = [], []
    for file in sorted(lanes):
        boxes = []
        for r in lanes[file]:
            start = parse_time(r["started_at"]) or parse_time(r["created_at"])
            if start is None:
                continue
            end = parse_time(r["stopped_at"]) or now
            left = px(max(start, window_start) - window_start)
            width = max(2.0, px(min(end, window_end) - max(start, window_start)))
            color = STATUS_COLORS.get(r["status"], STATUS_COLORS["unknown"])
            boxes.append(
                f'<span class="run-wrap" style="left:{left:.1f}px;width:{width:.1f}px">'
                f'<a class="run" style="background:{color}" href="{html.escape(r["url"] or "", quote=True)}" '
                f'target="_blank" rel="noopener">{html.escape(r["status"])}</a>{tooltip(r, start, end)}</span>'
            )
        name = lanes[file][-1]["workflow"] or file
        labels.append(f'<div class="lane-label" title="{html.escape(file, quote=True)}.yml">{html.escape(name)}</div>')
        tracks.append(f'<div class="lane"><div class="lane-track" style="width:{track_width:.1f}px">'
                      f'{"".join(boxes)}</div></div>')

    legend = "".join(f'<div class="item"><span class="swatch" style="background:{STATUS_COLORS[k]}"></span>'
                     f'{html.escape(label)}</div>' for k, label in LEGEND)
    failed = sum(1 for r in runs if r["status"] in FAILED)
    meta = (f"{html.escape(REPO)} · workflows {html.escape(workflow_re)} · last {days:g} days · {len(runs)} runs, "
            f"{failed} failed · {PX_PER_HOUR}px/hour · generated {now.astimezone():%Y-%m-%d %H:%M}")
    return f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>Deployment runs</title>
<style>
  :root {{ --lane-height: 40px; --lane-gap: 8px; --label-width: 240px; }}
  * {{ box-sizing: border-box; }}
  body {{ font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
         margin: 0; background: #f5f6f8; color: #222; }}
  header {{ padding: 16px 24px; background: #fff; border-bottom: 1px solid #e2e4e8; }}
  header h1 {{ margin: 0 0 4px; font-size: 18px; }}
  header .meta {{ font-size: 13px; color: #666; }}
  .legend {{ display: flex; flex-wrap: wrap; gap: 12px; padding: 8px 24px 0; font-size: 12px; }}
  .legend .item {{ display: flex; align-items: center; gap: 4px; }}
  .legend .swatch {{ width: 14px; height: 14px; border-radius: 3px; display: inline-block; }}
  .diagram-row {{ display: flex; align-items: flex-start; }}
  .label-col {{ flex: 0 0 var(--label-width); padding: 16px 0 200px 24px; background: #f5f6f8; z-index: 3; }}
  .label-col .axis-spacer {{ height: 24px; }}
  .label-col .lane-label {{ height: var(--lane-height); margin-bottom: var(--lane-gap); display: flex;
    align-items: center; font-size: 13px; font-weight: 600; padding-right: 12px; }}
  .diagram-wrapper {{ overflow-x: auto; padding: 16px 24px 200px; flex: 1 1 auto; min-width: 0; }}
  .diagram {{ position: relative; min-width: 100%; }}
  .axis {{ position: relative; height: 24px; border-bottom: 1px solid #ccc; }}
  .tick {{ position: absolute; top: 0; height: 100%; border-left: 1px solid #ddd; font-size: 11px; color: #888;
    padding-left: 4px; white-space: nowrap; }}
  .tick.day {{ border-left: 2px solid #999; font-weight: 600; color: #444; }}
  .lane {{ position: relative; height: var(--lane-height); margin-bottom: var(--lane-gap); }}
  .lane-track {{ position: relative; height: 100%; border-radius: 4px; background: repeating-linear-gradient(
    to right, rgba(0,0,0,0.02) 0, rgba(0,0,0,0.02) 99px, rgba(0,0,0,0.06) 99px, rgba(0,0,0,0.06) 100px); }}
  .run-wrap {{ position: absolute; top: 4px; height: calc(var(--lane-height) - 8px); }}
  .run {{ display: block; width: 100%; height: 100%; border-radius: 8px; color: #fff; font-size: 11px;
    line-height: calc(var(--lane-height) - 8px); padding: 0 6px; overflow: hidden; white-space: nowrap;
    text-overflow: ellipsis; box-shadow: 0 1px 2px rgba(0,0,0,0.2); text-decoration: none;
    transition: transform 0.08s ease, box-shadow 0.08s ease; }}
  .run-wrap:hover {{ z-index: 50; }}
  .run-wrap:hover .run {{ transform: translateY(-1px); box-shadow: 0 3px 6px rgba(0,0,0,0.3); }}
  .tooltip {{ display: none; position: absolute; top: 100%; left: 0; padding-top: 16px; min-width: 260px;
    max-width: 420px; z-index: 100; white-space: normal; color: #e6e6e6; }}
  .tooltip-inner {{ background: #1f2430; border-radius: 6px; padding: 10px 12px; font-size: 12px; line-height: 1.5;
    box-shadow: 0 6px 20px rgba(0,0,0,0.35); }}
  .run-wrap:hover .tooltip, .tooltip:hover {{ display: block; }}
  .tip-title {{ font-weight: 700; margin-bottom: 4px; font-size: 13px; }}
  .tip-k {{ display: inline-block; min-width: 64px; color: #9aa4b2; font-weight: 600; }}
  .tip-failed-h {{ margin-top: 6px; font-weight: 700; color: #ff8a80; border-top: 1px solid #3a4152; padding-top: 6px; }}
  a.tip-job {{ display: block; color: #80c8ff; text-decoration: none; padding: 1px 0; }}
  a.tip-job:hover {{ text-decoration: underline; }}
  a.tip-issue {{ padding-left: 12px; color: #b0d8ff; }}
  .tip-job-status {{ color: #ff8a80; }}
  .now-line {{ position: absolute; top: 0; bottom: 0; width: 0; border-left: 2px solid #e74c3c; z-index: 40;
    pointer-events: none; }}
  .now-label {{ position: absolute; top: 0; left: 2px; transform: translateY(-100%); font-size: 10px;
    font-weight: 700; color: #e74c3c; background: rgba(255,255,255,0.85); padding: 0 3px; border-radius: 3px; }}
</style>
</head>
<body>
<header>
  <h1>Deployment runs</h1>
  <div class="meta">{meta}</div>
</header>
<div class="legend">{legend}</div>
<div class="diagram-row">
  <div class="label-col"><div class="axis-spacer"></div>{"".join(labels)}</div>
  <div class="diagram-wrapper">
    <div class="diagram">
      <div class="axis" style="width:{track_width:.1f}px">{"".join(ticks)}</div>
      <div class="now-line" style="left:{px(now - window_start):.1f}px"><span class="now-label">now</span></div>
      {"".join(tracks)}
    </div>
  </div>
</div>
</body>
</html>
"""


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--days", type=float, default=7.0)
    ap.add_argument("--workflow", default=DEFAULT_WORKFLOWS,
                    help="regex the whole workflow file name without .yml must match (default: %(default)s)")
    ap.add_argument("--excerpts", action="store_true",
                    help="add failed steps, log excerpt, issue URL and splice commit per failed job")
    ap.add_argument("--lines", type=int, default=40, help="excerpt length in lines")
    ap.add_argument("--open", action="store_true", help="open the page in the default browser")
    args = ap.parse_args()

    now = datetime.datetime.now(datetime.timezone.utc)
    root = export_root()
    since = now - datetime.timedelta(days=args.days)
    runs = collect_runs(re.compile(args.workflow), since, args.excerpts, args.lines)

    root.mkdir(parents=True, exist_ok=True)
    jsonl = root / f"deployment-runs-{now:%Y-%m-%d}.jsonl"
    with open(jsonl, "w", encoding="utf-8") as f:
        for r in runs:
            f.write(json.dumps(r, ensure_ascii=True) + "\n")
    page = root / f"deployment-runs-{now:%Y-%m-%d}.html"
    page.write_text(render_html(runs, since, now + datetime.timedelta(hours=4), now, args.days, args.workflow),
                    encoding="utf-8")

    failed = sum(1 for r in runs if r["status"] != "success")
    print(f"{len(runs)} workflow runs ({failed} not successful) -> {jsonl}", file=sys.stderr)
    opener = "open" if sys.platform == "darwin" else "xdg-open"
    print(f"{opener} {shlex.quote(str(page))}")
    if args.open:
        webbrowser.open(page.resolve().as_uri())


if __name__ == "__main__":
    main()
