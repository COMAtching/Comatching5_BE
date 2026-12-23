"""검증 결과를 책임자가 읽고 바로 결정할 수 있는 댓글로 만든다.

지적을 묶고 쉬운 말로 옮기는 일은 모델이 하지만, 머지를 막을지, 무엇을 펼쳐 보여 줄지, 책임자가
할 일은 이 스크립트가 정한다. 모델이 지적을 빠뜨리거나 감추면 정리한 결과를 버리고 원문을 보여 준다.
"""
import json
import re
from dataclasses import dataclass, field
from urllib.parse import quote

MARKER = "<!-- comatching-ai-review -->"
MAX_COMMENT = 60_000          # GitHub 한도는 65,536자
MAX_CODE_CHECKS = 3
REPEATED_BLOCKS = 3           # 고쳐도 이만큼 다시 막히면 사람이 본다
ORDER = {"blocker": 0, "major": 1, "minor": 2}
ADVICE = {"fix_now": "지금 고치기", "later": "머지하고 다음 PR에서 고치기", "accept": "그대로 두기"}
ICON = {"success": "✅", "failure": "❌", "error": "⚠️"}

SECRET = re.compile(
    r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(-----END [A-Z ]*PRIVATE KEY-----|\Z)"
    r"|\b(gh[pousr]_|github_pat_|sk-|xox[abprs]-|AKIA|ASIA)[A-Za-z0-9_-]{12,}"
    r"|\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_.-]+|discord(app)?\.com/api/webhooks/\S+", re.S)
REINSTALL = re.compile(r"^tools/ai-review/|^deploy/plan\.py$|^docs/code-review-guidelines\.md$")
# 이미 있는 데이터를 지우거나 바꾸는 SQL. 외래 키 옵션과 잠금 조회는 해당하지 않는다.
DESTRUCTIVE = re.compile(
    r"(?<!\bON )(?<!\bFOR )\b(DROP|DELETE|TRUNCATE|UPDATE|MODIFY|CHANGE|RENAME|REPLACE)\b", re.I)


@dataclass
class Digest:
    items: list = field(default_factory=list)
    code_checks: list = field(default_factory=list)


def clean(text):
    """공개 PR 에 올라가는 글이다. 비밀값과 멘션(@claude 는 워크플로를 실행한다)을 지운다."""
    text = SECRET.sub("[삭제됨]", text)
    return text.replace("@", "@\u200b").replace("<", "&lt;")


def line_of(text):
    return clean(text).replace("\n", " ")


def code(text):
    return "`" + line_of(text).replace("`", "'") + "`"


def serious(results):
    """정리할 지적. 이 순서가 모델에 주는 번호(1부터)다."""
    found = [(f, r.role["name"]) for r in results for f in r.findings if f["severity"] != "minor"]
    return sorted(found, key=lambda pair: ORDER[pair[0]["severity"]])


# ---------- 모델이 정리한 결과 ----------

def parse(text, findings, files):
    """형식이 틀리거나 지적이 하나라도 빠지면 ValueError. 심각한 지적은 접히지 않게 올린다."""
    data = json.loads(text)
    items, checks = data["items"], data["code_checks"]
    if not isinstance(items, list) or not isinstance(checks, list):
        raise ValueError("목록이 아님")
    for entry, keys in [(i, ("title", "impact", "when", "reason")) for i in items] + [(c, ("file", "question", "why")) for c in checks]:
        if not all(isinstance(entry[key], str) and entry[key].strip() for key in keys):
            raise ValueError("빈 항목")
    used = [number for item in items for number in item["ids"]]
    if any(type(number) is not int for number in used) or sorted(used) != list(range(1, len(findings) + 1)):
        raise ValueError("빠지거나 겹친 지적이 있음")
    for item in items:
        if not item["ids"] or item["kind"] not in ("decide", "know", "test") or item["advice"] not in ADVICE:
            raise ValueError("모르는 분류")
        sources = [findings[number - 1] for number in item["ids"]]
        item["roles"] = sorted({role for _, role in sources})
        if any(finding["severity"] == "blocker" for finding, _ in sources):
            item["kind"] = "fix"
        elif len(item["roles"]) > 1 or item["advice"] == "fix_now":
            item["kind"] = "decide"      # 여러 검증자가 따로 찾았거나 지금 고치라는 것을 접어 두지 않는다
    if len(checks) > MAX_CODE_CHECKS:
        raise ValueError("코드에서 볼 곳이 너무 많음")
    for check in checks:
        if check["file"] not in files or type(check["line"]) is not int or check["line"] < 1:
            raise ValueError("이 PR 에 없는 코드 위치")
    return Digest(items, checks)


# ---------- 스크립트가 정하는 것 ----------

def added_lines(diff):
    number = 0
    for line in diff.splitlines():
        if hunk := re.match(r"@@ -\S+ \+(\d+)", line):
            number = int(hunk[1])
        elif number and not line.startswith(("-", "\\")):
            if line.startswith("+"):
                yield number, line[1:]
            number += 1


def forced_code_checks(change, results, blocks):
    """모델의 판단과 관계없이 사람이 봐야 하는 곳"""
    checks = []
    for path, diff in change.diffs.items():
        if path.endswith(".sql"):
            for number, line in added_lines(diff):
                if DESTRUCTIVE.search(line.split("--")[0]):
                    checks.append({"file": path, "line": number, "question": "지우거나 바꾸는 데이터의 범위가 의도한 것과 같은가?",
                                   "why": "이미 있는 데이터나 테이블을 바꿔, 배포를 되돌려도 복구되지 않을 수 있습니다."})
                    break
    if blocks >= REPEATED_BLOCKS:
        checks += [{"file": f["file"], "line": f["line"], "question": "지금 방식을 계속 고칠지, 설계를 바꿀지 정해야 하나?",
                    "why": f"이 PR은 {blocks}번째 막혔습니다. AI끼리 고쳐서 끝나지 않는 문제일 수 있습니다."}
                   for r in results for f in r.blocking][:MAX_CODE_CHECKS]
    return checks


def todos(change):
    """머지한 뒤 책임자가 직접 해야 하는 일"""
    steps, plan = [], change.plan
    if plan is None:
        return ["배포 계획을 계산하지 못했습니다. 배포를 승인할 때 GitHub Actions 화면의 배포 계획을 확인하세요."]
    if plan["migrations"]:
        steps.append(f"**배포 승인 전:** 운영 DB에 SQL {len(plan['migrations'])}개를 적용합니다. 빠뜨리면 새 버전이 켜지지 않습니다. "
                     + ", ".join(code(path) for path in plan["migrations"]))
    if plan["risk"] == "high":
        services = f"교체되는 서비스: {', '.join(plan['services'])}" if plan["services"] else "교체되는 서비스는 없습니다"
        steps.append(f"**머지 후:** GitHub Actions에서 배포를 승인합니다. {services}. 승인이 필요한 이유: {', '.join(plan['reasons'])}")
    if any(REINSTALL.search(path) for path in [*change.diffs, *change.skipped]):
        steps.append("**머지 후:** 검증기 기준이 바뀌었으므로 관리자 Mac에서 `./tools/ai-review/install.sh` 를 다시 실행합니다.")
    return steps


def headline(state, results, digest, checks):
    """(아이콘, 한 줄 결론). digest 가 None 이면 정리하지 못했거나 정리할 것이 없었다."""
    blockers = sum(len(r.blocking) for r in results)
    majors = sum(len(r.of("major")) for r in results)
    if state == "failure":
        count = len([i for i in digest.items if i["kind"] == "fix"]) if digest else blockers
        return "🔴", f"머지하지 마세요. 고칠 것 {count}개"
    if state == "error":
        return "⚠️", "검증이 끝나지 않았습니다. 아직 머지하지 마세요"
    if digest is None and majors:
        return "🟡", f"확인할 지적 {majors}건"
    decisions = len([i for i in digest.items if i["kind"] == "decide"]) if digest else 0
    parts = [f"결정할 것 {decisions}개"] if decisions else []
    if checks:
        parts.append(f"코드에서 확인할 곳 {len(checks)}곳")
    return ("🟡", "머지 전에 " + ", ".join(parts)) if parts else ("🟢", "머지해도 됩니다")


# ---------- 댓글 ----------

def details(title, lines):
    return ["", f"<details><summary>{title}</summary>", "", *lines, "", "</details>"]


def raw_findings(results):
    lines = ["| 검증자 | 결과 | 요약 |", "|---|---|---|"]
    for result in results:
        counts = {s: len(result.of(s)) for s in ORDER}
        found = ", ".join(f"{name} {n}" for name, n in counts.items() if n) or "문제 없음"
        summary = line_of(result.error or " ".join(result.summaries)).replace("|", "\\|")
        lines.append(f"| {result.role['name']} | {ICON[result.state]} {'오류' if result.error else found} | {summary} |")
    findings = sorted(((f, r) for r in results for f in r.findings), key=lambda pair: ORDER[pair[0]["severity"]])
    for finding, result in findings:
        lines += ["", f"#### {finding['severity']} · {line_of(finding['title'])}", "",
                  f"{code(finding['file'] + ':' + str(finding['line']))} · {result.role['name']}", "",
                  f"**왜 문제인지:** {clean(finding['why'])}", "", f"**개선 방법:** {clean(finding['fix'])}"]
    return lines


def item_lines(number, item):
    return ["", f"**{number}. {line_of(item['title'])}**",
            f"- **누가 겪나:** {line_of(item['impact'])}",
            f"- **언제:** {line_of(item['when'])}",
            f"- **추천:** {'머지 전에 고치기' if item['kind'] == 'fix' else ADVICE[item['advice']]}. {line_of(item['reason'])}",
            f"- **찾은 검증자:** {', '.join(item['roles'])}"]


def render(change, results, state, digest, digest_failed, blocks, sha, repo, number, auto_merge=False):
    """(상태 체크에 쓸 한 줄 결론, 댓글)"""
    checks = forced_code_checks(change, results, blocks) + (digest.code_checks if digest else [])
    icon, conclusion = headline(state, results, digest, checks)
    if digest_failed and icon == "🟢":
        icon, conclusion = "🟡", "코드를 볼 필요가 있는지 판단하지 못했습니다"
    risk = change.plan and change.plan["risk"]
    look = f"있음 ({len(checks)}곳)" if checks else "판단하지 못함" if digest_failed or state == "error" else "없음"
    deploy = {"high": "승인해야 배포됨", "low": "머지하면 자동 배포"}.get(risk, "계산하지 못함")
    lines = [MARKER, f"## {icon} {conclusion}", "",
             f"**코드 볼 필요:** {look} · **배포:** {deploy} · **검증한 커밋:** `{sha[:10]}`"]

    if state == "failure":
        lines += ["", f"Claude Code에 `#{number} AI 지적 고쳐 줘` 라고 하면 됩니다. 고친 커밋은 처음부터 다시 검증합니다."]
    elif state == "error":
        failed = ", ".join(r.role["name"] for r in results if r.error)
        lines += ["", f"끝내지 못한 검증자: {failed}. 자동으로 한 번 더 시도합니다. 그 뒤에도 이 표시가 남아 있으면 "
                      f"Claude Code에 `#{number} 검증 다시 돌려 줘` 라고 하세요."]
    elif auto_merge:
        lines += ["", "필수 테스트가 통과하면 자동으로 머지합니다. 원하지 않으면 PR을 초안으로 바꾸세요."]
    if digest_failed:
        lines += ["", "> 지적을 쉬운 말로 정리하지 못해 원문을 그대로 보여 줍니다. 판정에는 영향이 없습니다."]

    def of(kind):
        return [i for i in digest.items if i["kind"] == kind] if digest else []
    for kind, title in (("fix", "고칠 것"), ("decide", "결정할 것")):
        if of(kind):
            lines += ["", f"### {title}"]
            for index, item in enumerate(of(kind), 1):
                lines += item_lines(index, item)
    if checks:
        lines += ["", "### 코드에서 확인할 곳"]
        for check in checks:
            url = f"https://github.com/{repo}/blob/{sha}/{quote(check['file'])}#L{check['line']}"
            lines += [f"- [{code(check['file'].rsplit('/', 1)[-1] + ':' + str(check['line']))}]({url}) {line_of(check['question'])}",
                      f"  - 이유: {line_of(check['why'])}"]
    if steps := todos(change):
        lines += ["", "### 하실 일", *(f"{index}. {step}" for index, step in enumerate(steps, 1))]

    for kind, title in (("know", "알아둘 것"), ("test", "테스트 제안")):
        if of(kind):
            lines += details(f"{title} {len(of(kind))}개", [
                f"- **{line_of(i['title'])}** {line_of(i['impact'])} {line_of(i['when'])} → {ADVICE[i['advice']]}. {line_of(i['reason'])}"
                for i in of(kind)])

    body = "\n".join(lines)
    if results:
        raw, room = "\n".join(raw_findings(results)), MAX_COMMENT - len(body)
        if len(raw) > room:
            raw = raw[:max(room, 0)] + "\n\n(길어서 잘렸습니다.)"
        # 정리하지 못했으면 접어 두지 않는다. 책임자가 볼 수 있는 것이 원문뿐이다.
        body += "\n\n### 지적 원문\n\n" + raw if digest_failed else "\n".join(details("검증자별 결과와 지적 원문", [raw]))
    if change.skipped:
        body += f"\n\n문서·이미지·바이너리 {len(change.skipped)}개는 검증하지 않았습니다."
    return conclusion, body
