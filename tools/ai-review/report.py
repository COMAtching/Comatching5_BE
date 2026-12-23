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
    r"|(?<![A-Za-z0-9])(gh[pousr]_|github_pat_|sk-|xox[abprs]-|AKIA|ASIA)[A-Za-z0-9_-]{12,}"
    r"|(?<![A-Za-z0-9])eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_.-]+|discord(app)?\.com/api/webhooks/\S+", re.S)
MAX_DIGEST = 30_000           # 이보다 긴 정리는 정리가 아니다. 댓글 한도도 넘길 수 있다
MAX_SQL_CHECKS = 10
NEARBY_LINES = 3
# 이 경로가 바뀌면 관리자 Mac 에 다시 설치해야 한다.
REVIEWER_PATHS = ("tools/ai-review", "deploy/plan.py", "docs/code-review-guidelines.md")
# deploy.yml 의 paths-ignore 와 같다. 이것만 바뀐 머지는 배포하지 않는다.
NOT_DEPLOYED = re.compile(r"^(docs|tools)/|\.md$|^\.gitignore$")
# 이미 있는 데이터나 열을 지우거나 바꾸는 SQL. 열·인덱스 추가는 흔하고 되돌릴 수 있어 넣지 않는다. 잠금 같은
# 운영 영향은 DB·운영 검증자가 본다. 외래 키 옵션과 잠금 조회도 해당하지 않는다.
DESTRUCTIVE = re.compile(
    r"(?<!\bON )(?<!\bFOR )\b(DROP|DELETE|TRUNCATE|UPDATE|MODIFY|CHANGE|RENAME|REPLACE|CONVERT\s+TO|ALTER\s+(?!TABLE\b)\w+)\b", re.I)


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

def found_by_others(source, results):
    """다른 검증자도 같은 곳을 지적했는가. 모델이 묶지 않고 따로 적어도 알아챈다."""
    finding, role = source
    return any(r.role["name"] != role and other["file"] == finding["file"] and abs(other["line"] - finding["line"]) <= NEARBY_LINES
               for r in results for other in r.findings)


def parse(text, results, snapshot, files):
    """형식이 틀리거나 지적이 하나라도 빠지면 예외를 낸다. 심각한 지적은 접히지 않게 올린다."""
    if len(text) > MAX_DIGEST:
        raise ValueError("정리한 글이 너무 김")
    findings, data = serious(results), json.loads(text)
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
        elif any(found_by_others(source, results) for source in sources) or len(item["roles"]) > 1 or item["advice"] == "fix_now":
            item["kind"] = "decide"      # 여러 검증자가 따로 찾았거나 지금 고치라는 것을 접어 두지 않는다
    if len(checks) > MAX_CODE_CHECKS:
        raise ValueError("코드에서 볼 곳이 너무 많음")
    for check in checks:
        file = (snapshot / check["file"]).resolve()   # PR 이 넣은 바로가기로 작업 폴더 밖을 읽지 않는다
        if check["file"] not in files or not file.is_relative_to(snapshot.resolve()) or not file.is_file():
            raise ValueError("이 PR 에 없는 파일")
        if type(check["line"]) is not int or not 1 <= check["line"] <= len(file.read_text(encoding="utf-8", errors="replace").splitlines()):
            raise ValueError("파일에 없는 줄")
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
        if not path.endswith(".sql") or "\ndeleted file mode" in diff:
            continue
        added = list(added_lines(diff))
        if "\nnew file mode" not in diff:
            checks.append({"file": path, "line": added[0][0] if added else 1, "question": "이미 운영에 적용한 SQL을 고친 것인가?",
                           "why": "적용한 뒤에 고친 내용은 운영 DB에 저절로 반영되지 않습니다. 다시 실행하면 오류가 나거나 데이터가 바뀔 수 있습니다."})
        elif match := DESTRUCTIVE.search(sql := "\n".join(text.split("--")[0] for _, text in added)):  # 여러 줄로 나눠 써도 찾는다
            checks.append({"file": path, "line": added[sql.count("\n", 0, match.start())][0], "question": "지우거나 바꾸는 데이터의 범위가 의도한 것과 같은가?",
                           "why": "이미 있는 데이터나 테이블을 바꿔, 배포를 되돌려도 복구되지 않을 수 있습니다."})
    if len(checks) > MAX_SQL_CHECKS:
        checks = checks[:MAX_SQL_CHECKS - 1] + [{**checks[MAX_SQL_CHECKS - 1], "question": f"이 파일부터 SQL {len(checks) - MAX_SQL_CHECKS + 1}개도 범위가 의도한 것과 같은가?"}]
    if blocks >= REPEATED_BLOCKS:
        checks += [{"file": f["file"], "line": f["line"], "question": "지금 방식을 계속 고칠지, 설계를 바꿀지 정해야 하나?",
                    "why": f"이 PR은 {blocks}번째 막혔습니다. AI끼리 고쳐서 끝나지 않는 문제일 수 있습니다."}
                   for r in results for f in r.blocking][:MAX_CODE_CHECKS]
    return checks


def deployed(change):
    return not all(NOT_DEPLOYED.search(path) for path in [*change.diffs, *change.skipped])


def todos(change):
    """머지한 뒤 책임자가 직접 해야 하는 일"""
    steps, plan = [], change.plan
    if not deployed(change):
        pass
    elif plan is None:
        steps.append("**배포 승인 전:** 배포 계획을 계산하지 못했습니다. GitHub Actions의 배포 계획을 확인하세요.")
    elif plan["migrations"]:
        shown = ", ".join(code(path) for path in plan["migrations"][:MAX_SQL_CHECKS])
        more = f" 외 {len(plan['migrations']) - MAX_SQL_CHECKS}개" if len(plan["migrations"]) > MAX_SQL_CHECKS else ""
        steps.append(f"**배포 승인 전:** 아래 SQL 중 운영 DB에 아직 적용하지 않은 것을 적용합니다. 빠뜨리면 새 버전이 켜지지 않습니다. {shown}{more}")
    if deployed(change) and plan and plan["risk"] == "high":
        services = f"교체되는 서비스: {', '.join(plan['services'])}" if plan["services"] else "교체되는 서비스는 없습니다"
        steps.append(f"**머지 후:** GitHub Actions에서 배포를 승인합니다. {services}. 승인이 필요한 이유: {', '.join(plan['reasons'])}")
    if "docker-compose.prod.yml" in [*change.diffs, *change.skipped]:
        steps.append("**배포할 때:** 운영 설정(`docker-compose.prod.yml`)이 바뀌어, 위 목록에 없는 서비스도 다시 시작될 수 있습니다.")
    if any(path == own or path.startswith(own + "/") for path in [*change.diffs, *change.skipped] for own in REVIEWER_PATHS):
        steps.append("**머지 후:** 검증기 기준이 바뀌었으므로 관리자 Mac에서 `./tools/ai-review/install.sh` 를 다시 실행합니다.")
    return steps


def headline(state, results, digest, digest_failed, checks, unreviewed=False):
    """(아이콘, 한 줄 결론). digest 가 None 이면 정리하지 못했거나 정리할 것이 없었다."""
    blockers = sum(len(r.blocking) for r in results)
    majors = sum(len(r.of("major")) for r in results)
    if state == "failure":
        count = len([i for i in digest.items if i["kind"] == "fix"]) if digest else blockers
        return "🔴", f"머지하지 마세요. 고칠 것 {count}개"
    if state == "error":
        return "⚠️", "검증이 끝나지 않았습니다. 아직 머지하지 마세요"
    if unreviewed:
        return "🟡", "AI가 검증하지 않는 파일만 바뀌었습니다. 직접 확인하세요"
    if digest_failed:
        return "🟡", f"확인할 지적 {majors}건" if majors else "코드를 볼 필요가 있는지 판단하지 못했습니다"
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
    risk = change.plan["risk"] if change.plan else None
    unreviewed = not results and deployed(change) and risk != "low"
    icon, conclusion = headline(state, results, digest, digest_failed, checks, unreviewed)
    look = f"있음 ({len(checks)}곳)" if checks else "판단하지 못함" if digest_failed or unreviewed or state == "error" else "없음"
    deploy = {"high": "승인해야 배포됨", "low": "자동 배포 예상"}.get(risk, "계산하지 못함") if deployed(change) else "없음"
    lines = [MARKER, f"## {icon} {conclusion}", "",
             f"**코드 볼 필요:** {look} · **배포:** {deploy} · **검증한 커밋:** `{sha[:10]}`"]

    if state == "failure":
        lines += ["", f"Claude Code에 `#{number} AI 지적 고쳐 줘` 라고 하면 됩니다. 고친 커밋은 처음부터 다시 검증합니다."]
    elif state == "error":
        failed = ", ".join(r.role["name"] for r in results if r.error)
        lines += ["", f"끝내지 못한 검증자: {failed}. 같은 커밋은 자동으로 두 번까지만 시도합니다. 30분이 지나도 이 표시가 남아 있으면 "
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
            place = "(파일 이름에 비밀값이 있어 표시하지 않음)"
            if not SECRET.search(check["file"]):  # 이름을 자르기 전에 전체 경로로 검사한다
                name = code(check["file"].rsplit("/", 1)[-1] + ":" + str(check["line"]))
                place = f"[{name}](https://github.com/{repo}/blob/{sha}/{quote(check['file'])}#L{check['line']})"
            lines += [f"- {place} {line_of(check['question'])}",
                      f"  - 이유: {line_of(check['why'])}"]
    if steps := todos(change):
        lines += ["", "### 하실 일", *(f"{index}. {step}" for index, step in enumerate(steps, 1))]
    if deployed(change):
        lines += ["", "배포 안내는 이 PR만 놓고 계산한 예상입니다. 앞선 배포가 거절되거나 실패했다면 그 변경도 함께 배포되므로, 승인할 때 GitHub Actions의 배포 계획을 따르세요."]

    for kind, title in (("know", "알아둘 것"), ("test", "테스트 제안")):
        if of(kind):
            lines += details(f"{title} {len(of(kind))}개", [
                f"- **{line_of(i['title'])}** {line_of(i['impact'])} {line_of(i['when'])} → {ADVICE[i['advice']]}. {line_of(i['reason'])}"
                for i in of(kind)])

    body = "\n".join(lines)
    if len(body) > MAX_COMMENT:
        body = body[:MAX_COMMENT] + "\n\n(길어서 잘렸습니다.)"
    if results:
        raw, room = "\n".join(raw_findings(results)), MAX_COMMENT - len(body)
        if len(raw) > room:
            raw = raw[:max(room, 0)] + "\n\n(길어서 잘렸습니다.)"
        # 정리하지 못했으면 접어 두지 않는다. 책임자가 볼 수 있는 것이 원문뿐이다.
        body += "\n\n### 지적 원문\n\n" + raw if digest_failed else "\n".join(details("검증자별 결과와 지적 원문", [raw]))
    if change.skipped:
        body += f"\n\n문서·이미지·바이너리 {len(change.skipped)}개는 검증하지 않았습니다."
    return conclusion, body
