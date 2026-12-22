#!/usr/bin/env python3
"""버그를 심은 변경과 정상 변경을 검증기에 넣어 검출률과 오탐을 잰다. Codex 구독 한도를 쓴다.

  eval/run.py                 전체
  eval/run.py item-overdraw   골라서 실행
"""
import concurrent.futures
import difflib
import json
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
import review  # noqa: E402


def prepare(commit, case, directory):
    archive = subprocess.run(("git", "archive", commit), cwd=review.ROOT, check=True, capture_output=True).stdout
    subprocess.run(("tar", "-xf", "-", "-C", str(directory)), input=archive, check=True)
    before = {}
    for edit in case["edits"]:
        file = directory / edit["file"]
        text = file.read_text(encoding="utf-8")
        before.setdefault(edit["file"], text)
        if text.count(edit["old"]) != 1:
            raise SystemExit(f"{case['id']}: 바꿀 위치가 정확히 하나여야 한다 ({text.count(edit['old'])}개)")
        file.write_text(text.replace(edit["old"], edit["new"]), encoding="utf-8")
    diffs = {}
    for path, text in before.items():
        after = (directory / path).read_text(encoding="utf-8")
        diffs[path] = "".join(difflib.unified_diff(
            text.splitlines(True), after.splitlines(True), f"a/{path}", f"b/{path}", n=10))
    return review.Change(case["title"], "", directory, diffs)


def evaluate(commit, case, settings):
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="ai-review-eval-") as directory:
        change = prepare(commit, case, Path(directory).resolve())
        results = review.review(change, settings, workers=1)
    serious = [(r.role["id"], f) for r in results for f in r.findings if f["severity"] != "minor"]
    errors = [f"{r.role['id']}: {r.error}" for r in results if r.error]
    if case["expect"]:
        # 같은 파일의 다른 지적을 검출로 세지 않도록 내용까지 본다
        hits = [f for role, f in serious if case["expect"] in f["file"] and re.search(case["about"], f["title"])
                and role == case.get("role", role) and f["severity"] == case.get("severity", f["severity"])]
        passed = bool(hits)
    else:
        hits, passed = [], not serious
    return {"id": case["id"], "planted": bool(case["expect"]), "passed": passed and not errors,
            "stopped": any(f["severity"] == "blocker" for f in hits), "serious": serious, "errors": errors,
            "seconds": round(time.monotonic() - started)}


def main():
    data = json.loads((HERE / "cases.json").read_text(encoding="utf-8"))
    chosen = [c for c in data["cases"] if not sys.argv[1:] or c["id"] in sys.argv[1:]]
    settings = review.load_settings()
    with concurrent.futures.ThreadPoolExecutor(review.worker_count()) as pool:
        futures = [pool.submit(evaluate, data["commit"], case, settings) for case in chosen]
        outcomes = []
        for future in concurrent.futures.as_completed(futures):
            outcome = future.result()
            outcomes.append(outcome)
            print(f"{'통과' if outcome['passed'] else '실패'} {outcome['id']} "
                  f"({outcome['seconds']}초{', 게이트가 막음' if outcome['stopped'] else ''})", flush=True)
            for role, finding in outcome["serious"]:
                print(f"    [{role}/{finding['severity']}] {finding['file']}:{finding['line']} {finding['title']}")
            for error in outcome["errors"]:
                print(f"    오류 {error}")
    for label, planted in (("버그 검출", True), ("정상 변경 통과", False)):
        group = [o for o in outcomes if o["planted"] == planted]
        print(f"{label}: {sum(o['passed'] for o in group)}/{len(group)}")
    print(f"게이트가 막은 버그: {sum(o['stopped'] for o in outcomes)}/{sum(o['planted'] for o in outcomes)}")
    return 0 if all(o["passed"] for o in outcomes) else 1


if __name__ == "__main__":
    sys.exit(main())
