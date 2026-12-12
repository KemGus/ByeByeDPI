#!/usr/bin/env python3
"""Small adb harness for repeatable ByeByeDPI device benchmarks."""
import argparse, json, os, subprocess, sys, time
from pathlib import Path

PKG = "io.github.romanvht.byedpi.dev"
ADB = os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe")

def adb(*args, check=True, capture=True):
    cmd = [ADB, *args]
    r = subprocess.run(cmd, text=True, capture_output=capture)
    if check and r.returncode:
        raise RuntimeError(f"{' '.join(cmd)}\n{r.stdout}\n{r.stderr}")
    return r.stdout

def run_as(path):
    return adb("shell", f"run-as {PKG} cat files/{path} 2>/dev/null", check=False)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", help="install this APK before benchmarking")
    ap.add_argument("--start", action="store_true", help="start proxy test service")
    ap.add_argument("--stop", action="store_true", help="stop proxy test service")
    ap.add_argument("--start-service", action="store_true", help="start the real VPN service first")
    ap.add_argument("--stop-service", action="store_true", help="stop the real proxy/VPN service")
    ap.add_argument("--wait", type=int, default=0, help="seconds to wait before extraction")
    ap.add_argument("--out", default="bench", help="output directory")
    args = ap.parse_args()

    out = Path(args.out); out.mkdir(parents=True, exist_ok=True)
    state = adb("shell", "getprop ro.product.model").strip()
    print(f"device: {state}")
    if args.apk:
        print(adb("install", "-r", args.apk).strip())
    run_after_ms = 0
    if args.start_service or args.stop_service or args.start or args.stop:
        adb("shell", "wm dismiss-keyguard", check=False)
    if args.start_service or args.stop_service:
        extra = " --ez start_service true" if args.start_service else " --ez stop_service true"
        adb("shell", f"am start -n {PKG}/io.github.romanvht.byedpi.activities.BenchmarkActivity{extra}", check=False)
        print("service start requested" if args.start_service else "service stop requested")
        if args.start_service:
            time.sleep(4)
    if args.start or args.stop:
        if args.start:
            try:
                prior = json.loads(run_as("decision_log.json") or "[]")
                run_after_ms = max((int(item.get("time", 0)) for item in prior), default=0)
            except Exception:
                run_after_ms = 0
        extra = " --ez stop true" if args.stop else ""
        adb("shell", f"am start -n {PKG}/io.github.romanvht.byedpi.activities.BenchmarkActivity{extra}", check=False)
        print("stop requested" if args.stop else "start requested")
    started = time.time()
    if args.wait:
        time.sleep(args.wait)

    previous_meta = out / "device_meta.json"
    if run_after_ms == 0 and previous_meta.exists():
        try:
            run_after_ms = int(json.loads(previous_meta.read_text(encoding="utf-8")).get("run_after_ms", 0))
        except Exception:
            pass
    meta = {
        "started_epoch": started,
        "elapsed_seconds": round(time.time() - started, 3),
        "device": state,
        "run_after_ms": run_after_ms,
        "network": adb("shell", "dumpsys connectivity | sed -n '1,35p'", check=False),
    }
    (out / "device_meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    for name in ["decision_log.json", "network_profiles.json", "proxy_test_results.json", "domain_lists.json"]:
        text = run_as(name)
        if text.strip():
            (out / name).write_text(text, encoding="utf-8")
            print(f"extracted {name}: {len(text)} bytes")
        else:
            print(f"missing {name}")
    results_file = out / "proxy_test_results.json"
    decisions_file = out / "decision_log.json"
    if results_file.exists():
        try:
            results = json.loads(results_file.read_text(encoding="utf-8"))
            completed = [item for item in results if item.get("isCompleted")]
            stages = {}
            for item in completed:
                stages[item.get("stage", "?")] = stages.get(item.get("stage", "?"), 0) + 1
            scored = [(item.get("successCount", 0) * 100 // max(item.get("totalRequests", 1), 1), item.get("command", "")) for item in completed]
            best = max(scored, key=lambda item: item[0]) if scored else (0, "")
            summary = {"strategies": len(results), "completed": len(completed), "stages": stages, "best_percent": best[0], "best_command": best[1]}
            if decisions_file.exists():
                decisions = json.loads(decisions_file.read_text(encoding="utf-8"))
                starts = [item.get("time", 0) for item in decisions if str(item.get("title", "")).startswith("Test started")]
                cutoff = max([run_after_ms, *starts])
                current = [item for item in decisions if item.get("time", 0) >= cutoff]
                times = [item.get("time", 0) for item in current if item.get("time")]
                if len(times) >= 2:
                    summary["decision_span_seconds"] = round((max(times) - min(times)) / 1000, 3)
                result_times = [item.get("time", 0) for item in current if item.get("kind") == "Result"]
                if len(result_times) >= 2:
                    intervals = [b - a for a, b in zip(result_times, result_times[1:])]
                    intervals.sort()
                    summary["median_result_interval_seconds"] = round(intervals[len(intervals) // 2] / 1000, 3)
                summary["decision_entries"] = len(current)
                summary["results_in_run"] = len(result_times)
            (out / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
            print("summary:", json.dumps(summary))
        except Exception as exc:
            print(f"could not summarize results: {exc}")
    print(f"output: {out.resolve()}")

if __name__ == "__main__":
    sys.exit(main())
