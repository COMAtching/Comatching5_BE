"""검증 결과를 책임자가 읽을 댓글로 만든다.

사실만 적는다. 머지할지, 코드를 볼지, 언제 고칠지는 책임자가 판단하므로 결론이나 추천을 쓰지 않는다.
지적을 묶고 쉬운 말로 옮기는 일은 모델이 하지만, 무엇을 펼쳐 보여 줄지는 이 스크립트가 정한다.
모델이 지적을 빠뜨리거나 감추면 정리한 결과를 버리고 원문을 보여 준다.
"""
import json
import re
from dataclasses import dataclass, field
from urllib.parse import quote

MARKER = "<!-- comatching-ai-review -->"
MAX_COMMENT = 60_000          # GitHub 한도는 65,536자
MAX_CHANGES = 3
MAX_PLACES = 5
ORDER = {"blocker": 0, "major": 1, "minor": 2}
ICON = {"success": "✅", "failure": "❌", "error": "⚠️"}

SECRET = re.compile(
    r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(-----END [A-Z ]*PRIVATE KEY-----|\Z)"
    r"|(?<![A-Za-z0-9])(gh[pousr]_|github_pat_|sk-|xox[abprs]-|AKIA|ASIA)[A-Za-z0-9_-]{12,}"
    r"|(?<![A-Za-z0-9])eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_.-]+|discord(app)?\.com/api/webhooks/\S+", re.S)
MAX_DIGEST = 30_000           # 이보다 긴 정리는 정리가 아니다. 댓글 한도도 넘길 수 있다
MAX_SQL_SHOWN = 10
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
    changes: list = field(default_factory=list)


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
    items, changes = data["items"], data["changes"]
    if not isinstance(items, list) or not isinstance(changes, list):
        raise ValueError("목록이 아님")
    for entry, keys in [(i, ("title", "impact", "when", "fix")) for i in items] + [(c, ("file", "what", "why")) for c in changes]:
        if not all(isinstance(entry[key], str) and entry[key].strip() for key in keys):
            raise ValueError("빈 항목")
    used = [number for item in items for number in item["ids"]]
    if any(type(number) is not int for number in used) or sorted(used) != list(range(1, len(findings) + 1)):
        raise ValueError("빠지거나 겹친 지적이 있음")
    for item in items:
        if not item["ids"] or item["kind"] not in ("main", "other", "test"):
            raise ValueError("모르는 분류")
        sources = [findings[number - 1] for number in item["ids"]]
        item["roles"] = sorted({role for _, role in sources})
        item["severity"] = min((finding["severity"] for finding, _ in sources), key=ORDER.get)
        item["places"] = list(dict.fromkeys((finding["file"], finding["line"]) for finding, _ in sources))
        if item["severity"] == "blocker":
            item["kind"] = "blocker"
        elif any(found_by_others(source, results) for source in sources) or len(item["roles"]) > 1:
            item["kind"] = "main"        # 여러 검증자가 따로 찾은 것을 접어 두지 않는다
    if len(changes) > MAX_CHANGES:
        raise ValueError("눈에 띄는 변경이 너무 많음")
    for check in changes:
        file = (snapshot / check["file"]).resolve()   # PR 이 넣은 바로가기로 작업 폴더 밖을 읽지 않는다
        if check["file"] not in files or not file.is_relative_to(snapshot.resolve()) or not file.is_file():
            raise ValueError("이 PR 에 없는 파일")
        if type(check["line"]) is not int or not 1 <= check["line"] <= len(file.read_text(encoding="utf-8", errors="replace").splitlines()):
            raise ValueError("파일에 없는 줄")
    return Digest(items, changes)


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


def is_deleted(diff):
    return "\ndeleted file mode" in diff


def sql_changes(change):
    """모델의 판단과 관계없이 알려 주는 SQL 변경"""
    changes = []
    for path, diff in change.diffs.items():
        if not path.endswith(".sql") or is_deleted(diff):
            continue
        added = list(added_lines(diff))
        if "\nnew file mode" not in diff:
            changes.append({"file": path, "line": added[0][0] if added else 1, "what": "이미 있던 SQL 파일을 고쳤습니다.",
                            "why": "운영 DB에 이미 적용한 SQL이라면 고친 내용은 저절로 반영되지 않습니다."})
        elif match := DESTRUCTIVE.search(sql := "\n".join(text.split("--")[0] for _, text in added)):  # 여러 줄로 나눠 써도 찾는다
            changes.append({"file": path, "line": added[sql.count("\n", 0, match.start())][0], "what": f"이미 있는 테이블이나 데이터를 바꾸는 SQL 명령({' '.join(match[0].upper().split())})이 있습니다.",
                            "why": "배포를 되돌려도 DB 변경은 되돌아가지 않습니다."})
    if len(changes) > MAX_SQL_SHOWN:
        last = changes[MAX_SQL_SHOWN - 1]
        changes = changes[:MAX_SQL_SHOWN - 1] + [{**last, "what": f"{last['what']} 이런 SQL이 {len(changes) - MAX_SQL_SHOWN}개 더 있습니다."}]
    return changes


def deployed(change):
    return not all(NOT_DEPLOYED.search(path) for path in [*change.diffs, *change.skipped])


def deploy_info(change):
    lines, plan, paths = [], change.plan, [*change.diffs, *change.skipped]
    if not deployed(change):
        lines.append("- **배포:** 없음")
    elif plan is None:
        lines.append("- **배포 계획:** 계산하지 못했습니다.")
    else:
        lines += [f"- **교체되는 서비스:** {', '.join(plan['services']) or '없음'}",
                  f"- **배포 승인:** {'필요 (' + ', '.join(plan['reasons']) + ')' if plan['risk'] == 'high' else '필요 없음'}"]
        if plan["migrations"]:
            shown = ", ".join(code(path) for path in plan["migrations"][:MAX_SQL_SHOWN])
            more = f" 외 {len(plan['migrations']) - MAX_SQL_SHOWN}개" if len(plan["migrations"]) > MAX_SQL_SHOWN else ""
            lines.append(f"- **SQL:** {shown}{more}. 배포 전에 운영 DB에 적용하지 않으면 새 버전이 켜지지 않을 수 있습니다. 적용했는지는 확인하지 않았습니다.")
    if "docker-compose.prod.yml" in paths:
        lines.append("- **운영 설정:** `docker-compose.prod.yml` 이 바뀌어, 위 목록에 없는 서비스도 다시 시작될 수 있습니다.")
    if any(path == own or path.startswith(own + "/") for path in paths for own in REVIEWER_PATHS):
        lines.append("- **검증기:** 관리자 Mac에서 `./tools/ai-review/install.sh` 를 다시 실행해야 이 변경이 적용됩니다.")
    if deployed(change):
        lines += ["", "이 PR만 놓고 계산한 예상입니다. 앞선 배포가 거절되거나 실패했다면 그 변경도 함께 배포됩니다."]
    return lines


def headline(results):
    if not results:
        return "검증한 파일 없음"
    parts = [f"{severity} {count}" for severity in ORDER if (count := sum(len(r.of(severity)) for r in results))]
    failed = sum(1 for r in results if r.error)
    return " · ".join(([f"검증자 {failed}명 미완료"] if failed else []) + parts) or "지적 없음"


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


def render(change, results, state, digest, digest_failed, blocks, sha, repo, auto_merge=False):
    """(상태 체크에 쓸 한 줄 결과, 댓글)"""
    def link(file, line):
        if SECRET.search(file):  # 이름을 자르기 전에 전체 경로로 검사한다
            return "(파일 이름에 비밀값이 있어 표시하지 않음)"
        name = code(file.rsplit("/", 1)[-1] + ":" + str(line))
        exists = file in change.diffs and not is_deleted(change.diffs[file])
        return f"[{name}](https://github.com/{repo}/blob/{sha}/{quote(file)}#L{line})" if exists else name

    def links(item):
        more = f" 외 {len(item['places']) - MAX_PLACES}곳" if len(item["places"]) > MAX_PLACES else ""
        return ", ".join(link(*place) for place in item["places"][:MAX_PLACES]) + more

    def of(kind):
        return [i for i in digest.items if i["kind"] == kind] if digest else []

    result = headline(results)
    gate = {"success": "통과", "failure": "실패 (blocker가 있으면 실패)", "error": "미완료"}[state]
    lines = [MARKER, f"## AI 검증 결과: {result}", "", f"**AI 게이트:** {gate} · **검증한 커밋:** `{sha[:10]}`"]
    if blocks > 1:
        lines += ["", f"마지막 통과 이후 커밋 {blocks}개가 게이트에서 막혔습니다."]
    if failed := ", ".join(r.role["name"] for r in results if r.error):
        lines += ["", f"끝내지 못한 검증자: {failed}." + (" 같은 커밋은 자동으로 두 번까지 시도합니다." if state == "error" else "")]
    if auto_merge:
        lines += ["", "필수 테스트가 통과하면 자동으로 머지됩니다. PR을 초안으로 바꾸면 머지되지 않습니다."]
    if digest_failed:
        lines += ["", "> 지적을 쉬운 말로 정리하지 못해 원문을 그대로 보여 줍니다. PR 설명에 없는 규칙 변경이 있는지도 확인하지 못했습니다."]

    for kind, title in (("blocker", "blocker"), ("main", "주요 지적")):
        if of(kind):
            lines += ["", f"### {title}"]
        for index, item in enumerate(of(kind), 1):
            lines += ["", f"**{index}. {line_of(item['title'])}**",
                      f"- **누가 겪나:** {line_of(item['impact'])}",
                      f"- **언제:** {line_of(item['when'])}",
                      f"- **해결 방법:** {line_of(item['fix'])}",
                      f"- **위치:** {links(item)}",
                      f"- **등급과 검증자:** {item['severity']} · {', '.join(item['roles'])}"]
    if changes := sql_changes(change) + (digest.changes if digest else []):
        lines += ["", "### 규칙과 데이터 변경"]
        lines += [f"- {link(c['file'], c['line'])} {line_of(c['what'])} {line_of(c['why'])}" for c in changes]
    lines += ["", "### 배포 정보", *deploy_info(change)]

    for kind, title in (("other", "그 밖의 지적"), ("test", "테스트 지적")):
        if of(kind):
            lines += details(f"{title} {len(of(kind))}개", [
                f"- **{line_of(i['title'])}** {line_of(i['impact'])} {line_of(i['when'])} 해결 방법: {line_of(i['fix'])} 위치: {links(i)}" for i in of(kind)])

    body = "\n".join(lines)
    if len(body) > MAX_COMMENT:
        body = body[:MAX_COMMENT] + "\n\n(길어서 잘렸습니다.)"
    if results:
        raw, room = "\n".join(raw_findings(results)), MAX_COMMENT - len(body)
        if len(raw) > room:
            raw = raw[:max(room, 0)] + "\n\n(길어서 잘렸습니다.)"
        # 정리하지 못했으면 접어 두지 않는다. 볼 수 있는 것이 원문뿐이다.
        body += "\n\n### 지적 원문\n\n" + raw if digest_failed else "\n".join(details("검증자별 결과와 지적 원문", [raw]))
    if change.skipped:
        body += f"\n\n문서·이미지·바이너리 {len(change.skipped)}개는 검증하지 않았습니다."
    return result, body
