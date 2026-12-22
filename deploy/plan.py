#!/usr/bin/env python3
"""무엇을 배포하고 누가 승인해야 하는지를 정한다.

비교 기준은 직전 커밋이 아니라 "마지막으로 배포에 성공한 커밋"이다. 승인이 거절된
고위험 변경 위에 저위험 변경이 머지되면 둘이 함께 나가므로, 이번 PR 만 보고 저위험이라
판단하면 승인이 우회된다.

분류하지 못한 경로는 고위험으로 본다. 규칙을 빠뜨렸을 때 조용히 자동 배포되는 것보다
승인 한 번을 더 받는 편이 낫다.
"""
import json
import os
import re
import subprocess
import sys

SERVICES = (
    "user-service", "matching-service", "chat-service",
    "item-service", "notification", "gateway-service",
)
MAX_AUTO_LINES = 500
SQL = re.compile(r"^(db/migrations|database/init)/.*\.sql$")

# 모든 서비스의 jar 또는 이미지에 들어가는 경로
SHARED_BUILD = re.compile(
    r"^(common-module/(src/main/|build\.gradle$)|build\.gradle$|settings\.gradle$"
    r"|gradle\.properties$|gradlew$|gradle/|Dockerfile\.ci$)"
)

# 승인 화면에 이유를 알려 주기 위한 목록이다. 여기 없다고 자동 배포되지는 않는다.
HIGH_RISK = [(reason, re.compile(pattern)) for reason, pattern in (
    ("공유 모듈", r"^common-module/src/main/"),
    ("DB 스키마", r"^(db|database)/|/src/main/.*/entity/"),
    ("운영 설정", r"^docker-compose\.prod\.yml$|^\.env\.prod|^Dockerfile|^\.dockerignore$"
                  r"|/src/main/resources/.*\.ya?ml$|^monitoring/"),
    ("빌드 설정", r"(^|/)build\.gradle$|^settings\.gradle$|^gradle\.properties$|^gradlew|^gradle/"),
    ("배포 파이프라인", r"^\.github/|^deploy/"),
    ("회원·인증·게이트웨이", r"^(gateway|user)-service/src/main/"),
    ("결제·이용권", r"^(item|matching)-service/src/main/"),
    ("서비스 간 계약", r"/src/main/.*/(infra/client|infra/kafka|outbox|event)/|/Internal\w*\.java$"),
)]

# 경로 이름만으로는 드러나지 않는 계약, 스키마, 권한 검사
RISKY_CONTENT = re.compile(
    r"/internal/|@FeignClient|@KafkaListener|KafkaTemplate|@Entity\b|@Embeddable|@MappedSuperclass"
    r"|@Document\b|@RequireRole|FORBIDDEN|validateRoomMember|UserBlock")

# 승인 없이 배포해도 되는 경로. 새 패키지나 서비스가 생기면 기본은 승인이다.
# enums 는 MongoDB 에 저장되는 값이라 지우거나 이름을 바꾸면 기존 문서를 읽지 못한다.
# 컨트롤러, 채팅 서비스와 저장소, 푸시(FCM) 서비스는 접근 권한이나 세션 검사를 담고 있어 넣지 않는다.
LOW_RISK = re.compile(
    r"^(chat-service|notification)/src/main/java/.*/(domain/dto|global/exception)/"
    r"|^notification/src/main/java/.*/domain/service/email/"
    r"|^(" + "|".join(SERVICES) + r"|common-module)/src/test/"
    r"|^(docs|tools|architecture)/|\.md$|^\.gitignore$|^[\w.-]*local[\w.-]*$|^docker-compose\.monitoring\.yml$"
)


def classify(changes, read=lambda path: "", exists=lambda path: True):
    """changes: [(경로, 변경 줄 수)] -> 배포 계획"""
    services, reasons, migrations, main_lines = set(), {}, [], 0
    for path, lines in changes:
        if SHARED_BUILD.match(path):
            services.update(SERVICES)
        for service in SERVICES:
            if path.startswith((f"{service}/src/main/", f"{service}/build.gradle")):
                services.add(service)
        if SQL.match(path) and exists(path):  # 삭제하거나 이름을 바꾼 옛 경로는 적용 대상이 아니다
            migrations.append(path)
        if "/src/main/" in path:
            main_lines += lines

        matched = [reason for reason, pattern in HIGH_RISK if pattern.search(path)]
        if not matched and "/src/main/" in path and RISKY_CONTENT.search(read(path)):
            matched = ["계약·스키마·권한 코드"]
        if not matched and not LOW_RISK.search(path):
            matched = ["분류되지 않은 경로"]
        for reason in matched:
            reasons.setdefault(reason, []).append(path)
    if main_lines > MAX_AUTO_LINES:
        reasons["큰 변경"] = [f"운영 코드 {main_lines}줄 (기준 {MAX_AUTO_LINES}줄)"]
    return {
        "services": [s for s in SERVICES if s in services],
        "risk": "high" if reasons else "low",
        "reasons": reasons,
        "migrations": sorted(migrations),
    }


def git(*args):
    return subprocess.run(("git",) + args, check=True, capture_output=True, text=True).stdout


def read_changes(base, head):
    """이름이 바뀐 파일은 옛 경로와 새 경로를 모두 본다(--no-renames)."""
    fields = git("diff", "--numstat", "-z", "--no-renames", base, head).split("\0")
    changes = []
    for field in filter(None, fields):
        added, deleted, path = field.split("\t", 2)
        changes.append((path, sum(int(n) for n in (added, deleted) if n != "-")))
    return changes


def read_both(base, head):
    """삭제된 계약도 위험하므로 변경 전후 내용을 모두 읽는다."""
    def read(path):
        text = ""
        for revision in (base, head):
            result = subprocess.run(("git", "show", f"{revision}:{path}"), capture_output=True)
            text += result.stdout.decode("utf-8", "replace")
        return text
    return read


def succeeds(*command):
    return subprocess.run(command, capture_output=True).returncode == 0


def full_deploy(reason, migrations):
    """migrations 가 None 이면 비교 기준이 없어 알 수 없다는 뜻이다."""
    return {"services": list(SERVICES), "risk": "high", "reasons": {reason: []}, "migrations": migrations}


def make_plan(base, head, force_all):
    if not base or not succeeds("git", "cat-file", "-e", f"{base}^{{commit}}"):
        return full_deploy("마지막 배포 커밋을 찾을 수 없음", None)
    plan = classify(read_changes(base, head), read_both(base, head),
                    lambda path: succeeds("git", "cat-file", "-e", f"{head}:{path}"))
    # 오래된 실행을 처음부터 다시 돌리면 최신 배포를 되돌리는 계획이 나온다.
    if not succeeds("git", "merge-base", "--is-ancestor", base, head):
        plan["risk"] = "high"
        plan["reasons"]["지금 배포된 버전보다 오래된 커밋"] = []
    return full_deploy("수동 실행 - 전체 재배포", plan["migrations"]) if force_all else plan


def summary(plan, base, head):
    lines = [
        "## 배포 계획", "",
        f"- 비교: `{(base or '없음')[:10]}` → `{head[:10]}`",
        f"- 교체할 서비스: {', '.join(plan['services']) or '없음 (설정만 반영)'}",
        f"- 위험도: **{'고위험 - 승인 필요' if plan['risk'] == 'high' else '저위험 - 자동 배포'}**",
    ]
    for reason, paths in plan["reasons"].items():
        shown = ", ".join(f"`{p}`" for p in paths[:5])
        more = f" 외 {len(paths) - 5}개" if len(paths) > 5 else ""
        lines.append(f"  - {reason}{': ' if shown else ''}{shown}{more}")
    if plan["migrations"] is None:
        lines += ["", "> [!WARNING]", "> 비교 기준이 없어 적용할 SQL 을 알 수 없다. 승인 전에 `db/migrations` 와 `database/init` 을 직접 확인한다."]
    elif plan["migrations"]:
        lines += ["", "> [!WARNING]",
                  "> 마지막 성공 배포 이후 추가되거나 바뀐 SQL 이다. 운영 DB 에 아직 적용하지 않은 것을 승인 전에 적용한다.",
                  "> 빠뜨리면 스키마 검증에서 기동이 실패한다. 배포가 실패해 다시 시도하는 경우에는 이미 적용했을 수 있다."]
        lines += [f"> - `{path}`" for path in plan["migrations"]]
    return "\n".join(lines) + "\n"


def main():
    base, head = os.environ.get("BASE_SHA", ""), os.environ["HEAD_SHA"]
    plan = make_plan(base, head, os.environ.get("FORCE_ALL") == "true")
    text = summary(plan, base, head)
    print(text)
    for variable, content in (
        ("GITHUB_STEP_SUMMARY", text),
        ("GITHUB_OUTPUT", f"services={json.dumps(plan['services'])}\n"
                          f"service_list={' '.join(plan['services'])}\nrisk={plan['risk']}\n"),
    ):
        if os.environ.get(variable):
            with open(os.environ[variable], "a", encoding="utf-8") as output:
                output.write(content)


if __name__ == "__main__":
    sys.exit(main())
