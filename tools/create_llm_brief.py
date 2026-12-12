#!/usr/bin/env python3
"""Build a self-contained review brief for external LLM consultation."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "bench" / "llm-consultation-brief.md"

FILES = [
    ("app/src/main/java/io/github/romanvht/byedpi/services/TestService.kt", "Main orchestrator / measurement loop"),
    ("app/src/main/java/io/github/romanvht/byedpi/utility/SiteCheckUtils.kt", "HTTP probe correctness"),
    ("app/src/main/java/io/github/romanvht/byedpi/strategy/StrategyPlanner.kt", "Search ordering, sampling, dead-site logic"),
    ("app/src/main/java/io/github/romanvht/byedpi/strategy/StrategyMutator.kt", "Adaptive strategy mutation"),
    ("app/src/main/java/io/github/romanvht/byedpi/strategy/ProfileBook.kt", "Per-network measurement history"),
    ("app/src/main/java/io/github/romanvht/byedpi/utility/NetworkProfileUtils.kt", "Network identity, corpus hash, auto-apply"),
    ("app/src/main/java/io/github/romanvht/byedpi/utility/GoogleVideoUtils.kt", "Dynamic GoogleVideo node discovery"),
    ("app/src/main/java/io/github/romanvht/byedpi/utility/ControlledProbeUtils.kt", "Controlled sustained-download probes"),
    ("app/src/main/java/io/github/romanvht/byedpi/utility/YouTubeMediaProbeUtils.kt", "Attempted real streaming-probe discovery"),
]

HEADER = (ROOT / "tools" / "llm_brief_header.md").read_text(encoding="utf-8")


def main():
    OUT.parent.mkdir(parents=True, exist_ok=True)
    parts = [HEADER]
    for relative, description in FILES:
        text = (ROOT / relative).read_text(encoding="utf-8")
        parts.append(f"\n---\n\n## `{relative}` — {description}\n\n```kotlin\n{text}\n```\n")
    OUT.write_text("".join(parts), encoding="utf-8")
    print(f"{OUT} ({OUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
