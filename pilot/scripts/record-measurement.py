#!/usr/bin/env python3
"""Append one measurement result to measurements/<order>.jsonl and print success rate.

Usage: record-measurement.py MD-2026-001 ancestor-tap pass "label+coord, depth=3"
"""
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

def main():
    if len(sys.argv) < 5 or sys.argv[3] not in ("pass", "fail"):
        sys.exit(__doc__)
    order, item, result, note = sys.argv[1], sys.argv[2], sys.argv[3], " ".join(sys.argv[4:])
    path = Path(__file__).resolve().parent.parent / "measurements" / f"{order}.jsonl"
    path.parent.mkdir(parents=True, exist_ok=True)
    rec = {"order": order, "kind": "measure", "item": item, "result": result,
           "note": note, "ts": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}
    with path.open("a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    rows = [json.loads(l) for l in path.read_text(encoding="utf-8").splitlines() if l.strip()]
    measures = [r for r in rows if r.get("kind") == "measure"]
    passed = sum(1 for r in measures if r["result"] == "pass")
    print(f"recorded {item}={result}; overall {passed}/{len(measures)} pass -> {path}")

if __name__ == "__main__":
    main()
