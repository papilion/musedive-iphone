#!/usr/bin/env python3
"""MuseDive pilot-line ledger v2 (파피10 채점 반영).

명령:
  status                     발주별 현재 단계·진입시각·제한·깨움 대상
  check                      단계별 제한 초과 시 WAKE/ESCALATE 판정 출력 (exit 1)
  event ORDER STAGE ACTOR "evidence" ["next"] [--base-commit SHA]
  wake ORDER ACTOR           재깨움 1회 기록 (상한 초과 시 ESCALATE 기록 후 exit 2)
  approve ORDER ACTOR --commit SHA --apk-sha256 SHA   승인 대상 결합 기록
  verify-approval ORDER --commit SHA --apk-sha256 SHA 대상 바뀌면 EXPIRED (exit 3)
  badge ORDER STAGE RESULT BASE_COMMIT "evidence"    상태 배지(검증일·근거 커밋)
  override ORDER ACTOR "reason"                       검수 반려 뒤집기 (사유 필수)
  manual ORDER TYPE MINUTES "note"                    수동 개입 계수
  evidence ORDER LABEL LINK                           증거 해시체인 묶음에 추가
  evidence-verify ORDER                               증거 해시체인 검증
  score ORDER                                         시범 성공 기준 숫자 판정

이벤트는 append-only JSONL. 새 이벤트는 prev_hash/hash 해시체인으로 묶여
사후 변조를 evidence-verify/chain 검증에서 드러낸다. LEDGER_NOW(ISO) 환경변수로
점검 시각을 고정할 수 있다(테스트용).
"""
import hashlib
import json
import os
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
LEDGER = HERE / "orders.jsonl"
EVIDENCE_DIR = HERE / "evidence"
MEASURE_DIR = HERE.parent / "measurements"

STAGES = ["ORDERED", "BUILDING", "REVIEW", "CI_BUILD", "RELEASE_GATE",
          "RELEASED", "INSTALLING", "MEASURING", "REPORTED", "DONE", "BLOCKED"]

# 단계별 제한 시간(h), 깨움 대상(누가 누구를), 재깨움 상한, 상한 후 에스컬레이션
STAGE_POLICY = {
    "ORDERED":      dict(limit_h=24, wake="파피5",        wake_cap=3, escalate="메인 파피"),
    "BUILDING":     dict(limit_h=72, wake="파피5",        wake_cap=3, escalate="메인 파피"),
    "REVIEW":       dict(limit_h=48, wake="파피8/파피10(메인 경유)", wake_cap=3, escalate="메인 파피"),
    "CI_BUILD":     dict(limit_h=24, wake="파피5",        wake_cap=3, escalate="메인 파피"),
    # 승인 게이트는 재촉 금지: 깨움 2회까지만, 이후 사용자 결정 대기로 고정
    "RELEASE_GATE": dict(limit_h=72, wake="사용자(메인 경유)", wake_cap=2, escalate="대기 고정(재촉 중단)"),
    "RELEASED":     dict(limit_h=24, wake="파피5",        wake_cap=3, escalate="메인 파피"),
    "INSTALLING":   dict(limit_h=24, wake="집PC 실행자(메인 경유)", wake_cap=3, escalate="수동 개입으로 계수 후 메인 파피"),
    "MEASURING":    dict(limit_h=72, wake="실측자(메인 경유)", wake_cap=3, escalate="메인 파피"),
    "REPORTED":     dict(limit_h=48, wake="파피",         wake_cap=3, escalate="사용자"),
    "BLOCKED":      dict(limit_h=24, wake="next 담당자",  wake_cap=3, escalate="메인 파피→사용자"),
    "DONE":         dict(limit_h=None, wake="-",          wake_cap=0, escalate="-"),
}

# 시범 성공 기준 (숫자). 데이터 없으면 UNKNOWN — 통과로 치지 않는다.
SUCCESS = dict(max_total_days=7, max_manual_count=3, max_manual_minutes=30,
               max_wakes=6, min_measure_pass_rate=1.0)
MANUAL_TYPES = ["adb-failure", "pc-sleep", "network", "pairing",
                "biometric-handoff", "file-transfer", "other"]


def now():
    env = os.environ.get("LEDGER_NOW")
    if env:
        return parse_ts(env)
    return datetime.now(timezone.utc)


def parse_ts(s):
    return datetime.fromisoformat(s.replace("Z", "+00:00"))


def fmt(dt):
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load(path=LEDGER):
    if not path.exists():
        return []
    return [json.loads(l) for l in path.read_text(encoding="utf-8").splitlines() if l.strip()]


def chain_hash(prev, rec):
    body = json.dumps({k: v for k, v in rec.items() if k != "hash"},
                      ensure_ascii=False, sort_keys=True)
    return hashlib.sha256((prev + body).encode()).hexdigest()


def append(rec, path=LEDGER):
    rows = load(path)
    prev = rows[-1].get("hash", "") if rows else ""
    rec.setdefault("ts", fmt(now()))
    rec["prev_hash"] = prev
    rec["hash"] = chain_hash(prev, rec)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    print(json.dumps(rec, ensure_ascii=False))
    return rec


def stage_events(events, order):
    return [e for e in events if e.get("order") == order and e.get("stage") in STAGES
            and e.get("kind", "stage") == "stage"]


def current(events, order):
    """현재 단계, 진입 시각(같은 단계 연속 이벤트의 첫 ts), 그 구간 재깨움 수."""
    evs = stage_events(events, order)
    if not evs:
        return None
    last = evs[-1]
    entered = last["ts"]
    for e in reversed(evs):
        if e["stage"] == last["stage"]:
            entered = e["ts"]
        else:
            break
    # 재깨움 수는 시각이 아니라 파일 순서 기준: 마지막 단계 진입 이벤트 뒤의 wake만 센다
    idx = max(i for i, e in enumerate(events) if e in evs and e["ts"] == entered
              and e["stage"] == last["stage"])
    wakes = [e for e in events[idx + 1:] if e.get("order") == order and e.get("kind") == "wake"]
    return last, parse_ts(entered), len(wakes)


def orders(events):
    return sorted({e["order"] for e in events if e.get("order")})


def cmd_status():
    events = load()
    for order in orders(events):
        cur = current(events, order)
        if not cur:
            continue
        e, entered, wakes = cur
        pol = STAGE_POLICY[e["stage"]]
        print(f"{order}  {e['stage']:<12} entered={fmt(entered)} limit_h={pol['limit_h']} "
              f"wake={pol['wake']} wakes={wakes}/{pol['wake_cap']} next: {e.get('next', '-')}")


def cmd_check():
    events, problems, t = load(), 0, now()
    for order in orders(events):
        cur = current(events, order)
        if not cur:
            continue
        e, entered, wakes = cur
        stage, pol = e["stage"], STAGE_POLICY[e["stage"]]
        if stage == "DONE":
            continue
        if stage == "BLOCKED" and not e.get("next"):
            print(f"BLOCKED_NO_NEXT {order}: next 조치 없음 → wake={pol['wake']}")
            problems += 1
            continue
        age_h = (t - entered).total_seconds() / 3600
        if pol["limit_h"] is not None and age_h > pol["limit_h"]:
            problems += 1
            if wakes >= pol["wake_cap"]:
                print(f"ESCALATE {order}: {stage} {age_h:.0f}h>{pol['limit_h']}h, "
                      f"재깨움 {wakes}/{pol['wake_cap']} 소진 → {pol['escalate']}")
            else:
                print(f"WAKE {order}: {stage} {age_h:.0f}h>{pol['limit_h']}h → "
                      f"{pol['wake']} 깨움 ({wakes + 1}/{pol['wake_cap']}회차, "
                      f"ledger.py wake {order} <actor> 로 기록)")
    if not problems:
        print("OK: 제한 초과 없음")
    return problems


def cmd_wake(order, actor):
    events = load()
    cur = current(events, order)
    if not cur:
        sys.exit(f"unknown order {order}")
    e, entered, wakes = cur
    pol = STAGE_POLICY[e["stage"]]
    if wakes >= pol["wake_cap"]:
        append({"order": order, "kind": "escalate", "stage": e["stage"], "actor": actor,
                "evidence": f"재깨움 상한 {pol['wake_cap']} 소진 → {pol['escalate']}"})
        sys.exit(2)
    append({"order": order, "kind": "wake", "stage": e["stage"], "actor": actor,
            "evidence": f"{pol['wake']} 깨움 {wakes + 1}/{pol['wake_cap']}",
            "entered_at": fmt(entered)})


def opt(args, name):
    return args[args.index(name) + 1] if name in args else ""


def cmd_approve(order, actor, args):
    commit, apk = opt(args, "--commit"), opt(args, "--apk-sha256")
    if not commit or not apk:
        sys.exit("approve는 --commit 과 --apk-sha256 둘 다 필수 (대상 결합)")
    append({"order": order, "kind": "approval", "actor": actor,
            "subject": {"order": order, "commit": commit, "apk_sha256": apk.lower()},
            "evidence": "승인 대상 결합: 발주ID+커밋+APK SHA256. 대상이 바뀌면 만료"})


def cmd_verify_approval(order, args):
    commit, apk = opt(args, "--commit"), opt(args, "--apk-sha256").lower()
    approvals = [e for e in load() if e.get("order") == order and e.get("kind") == "approval"]
    if not approvals:
        print(f"NO_APPROVAL {order}: 결합된 승인 기록 없음")
        sys.exit(3)
    subj = approvals[-1]["subject"]
    if subj["commit"] == commit and subj["apk_sha256"] == apk:
        print(f"APPROVAL_VALID {order}: commit={commit} apk={apk[:12]}…")
        return
    append({"order": order, "kind": "approval_expired", "actor": "ledger",
            "evidence": f"승인 만료: 승인 대상 commit={subj['commit']} apk={subj['apk_sha256'][:12]}… "
                        f"≠ 현재 commit={commit} apk={apk[:12]}… 재승인 필요"})
    print(f"APPROVAL_EXPIRED {order}: 대상 변경으로 만료 기록됨, 재승인 필요")
    sys.exit(3)


def cmd_badge(order, stage, result, base_commit, evidence):
    append({"order": order, "kind": "badge", "stage": stage, "result": result,
            "verified_at": fmt(now()), "base_commit": base_commit, "evidence": evidence})


def cmd_override(order, actor, reason):
    if not reason.strip():
        sys.exit("override는 사유 필수")
    append({"order": order, "kind": "override", "actor": actor,
            "evidence": f"검수 반려 뒤집기 사유: {reason}"})


def cmd_manual(order, mtype, minutes, note):
    if mtype not in MANUAL_TYPES:
        sys.exit(f"manual type은 {', '.join(MANUAL_TYPES)} 중 하나")
    append({"order": order, "kind": "manual", "manual_type": mtype,
            "minutes": float(minutes), "evidence": note})


def cmd_evidence(order, label, link):
    append({"order": order, "kind": "evidence", "label": label, "link": link},
           path=EVIDENCE_DIR / f"{order}.jsonl")


def cmd_evidence_verify(order):
    rows = load(EVIDENCE_DIR / f"{order}.jsonl")
    if not rows:
        print(f"EVIDENCE_MISSING {order}")
        sys.exit(4)
    prev = ""
    for i, r in enumerate(rows):
        if r.get("prev_hash") != prev or r.get("hash") != chain_hash(prev, r):
            print(f"EVIDENCE_CHAIN_BROKEN {order} line {i + 1}")
            sys.exit(4)
        prev = r["hash"]
    print(f"EVIDENCE_OK {order}: {len(rows)}건 해시체인 무결, bundle_hash={prev[:16]}…")


def cmd_score(order):
    events = [e for e in load() if e.get("order") == order]
    if not events:
        sys.exit(f"unknown order {order}")
    manual = [e for e in events if e.get("kind") == "manual"]
    wakes = [e for e in events if e.get("kind") == "wake"]
    mrows = load(MEASURE_DIR / f"{order}.jsonl")
    measures = [r for r in mrows if r.get("kind") == "measure"]
    installs = [r for r in mrows if r.get("kind") == "install"]
    first = min(parse_ts(e["ts"]) for e in events)
    cur = current(load(), order)
    total_d = ((now() if not cur or cur[0]["stage"] != "DONE"
                else parse_ts(cur[0]["ts"])) - first).total_seconds() / 86400
    checks = []
    def judge(name, value, ok):
        checks.append((name, value, "UNKNOWN" if ok is None else "PASS" if ok else "FAIL"))
    judge("총 소요(일)", f"{total_d:.2f} ≤ {SUCCESS['max_total_days']}",
          total_d <= SUCCESS["max_total_days"])
    judge("수동 개입 횟수", f"{len(manual)} ≤ {SUCCESS['max_manual_count']}",
          len(manual) <= SUCCESS["max_manual_count"])
    mins = sum(e["minutes"] for e in manual)
    judge("수동 개입 시간(분)", f"{mins:g} ≤ {SUCCESS['max_manual_minutes']}",
          mins <= SUCCESS["max_manual_minutes"])
    judge("재깨움 횟수", f"{len(wakes)} ≤ {SUCCESS['max_wakes']}",
          len(wakes) <= SUCCESS["max_wakes"])
    if measures:
        rate = sum(r["result"] == "pass" for r in measures) / len(measures)
        judge("실측 통과율", f"{rate:.0%} ({len(measures)}건) = 100%",
              rate >= SUCCESS["min_measure_pass_rate"])
    else:
        judge("실측 통과율", "기록 없음", None)
    judge("설치 전 SHA256·서명 대조 기록", f"install 기록 {len(installs)}건",
          bool(installs and all(r.get("sha256") and r.get("signer") for r in installs)) or None)
    judge("롤백 APK 보관 기록",
          "있음" if any(e.get("kind") == "rollback" for e in events) else "없음",
          True if any(e.get("kind") == "rollback" for e in events) else None)
    for name, value, verdict in checks:
        print(f"{verdict:<7} {name}: {value}")
    if any(v == "FAIL" for _, _, v in checks):
        sys.exit(1)


if __name__ == "__main__":
    a = sys.argv[1:]
    if not a or a[0] == "status":
        cmd_status()
    elif a[0] == "check":
        sys.exit(1 if cmd_check() else 0)
    elif a[0] == "event" and len(a) >= 5:
        rec = {"order": a[1], "kind": "stage", "stage": a[2], "actor": a[3],
               "evidence": a[4], "next": a[5] if len(a) > 5 and not a[5].startswith("--") else ""}
        if rec["stage"] not in STAGES:
            sys.exit(f"unknown stage {rec['stage']}")
        if opt(a, "--base-commit"):
            rec["base_commit"] = opt(a, "--base-commit")
            rec["verified_at"] = fmt(now())
        append(rec)
    elif a[0] == "wake" and len(a) >= 3:
        cmd_wake(a[1], a[2])
    elif a[0] == "approve" and len(a) >= 3:
        cmd_approve(a[1], a[2], a)
    elif a[0] == "verify-approval" and len(a) >= 2:
        cmd_verify_approval(a[1], a)
    elif a[0] == "badge" and len(a) >= 6:
        cmd_badge(a[1], a[2], a[3], a[4], a[5])
    elif a[0] == "override" and len(a) >= 4:
        cmd_override(a[1], a[2], a[3])
    elif a[0] == "manual" and len(a) >= 5:
        cmd_manual(a[1], a[2], a[3], a[4])
    elif a[0] == "rollback" and len(a) >= 4:
        append({"order": a[1], "kind": "rollback", "apk": a[2], "apk_sha256": a[3].lower(),
                "evidence": "롤백 APK 보관 (설치 전 버전)"})
    elif a[0] == "evidence" and len(a) >= 4:
        cmd_evidence(a[1], a[2], a[3])
    elif a[0] == "evidence-verify" and len(a) >= 2:
        cmd_evidence_verify(a[1])
    elif a[0] == "score" and len(a) >= 2:
        cmd_score(a[1])
    else:
        sys.exit(__doc__)
