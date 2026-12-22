import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import review  # noqa: E402

CHAT = "chat-service/src/main/java/com/comatching/chat/domain/service/chat/ChatService.java"
CONTROLLER = "chat-service/src/main/java/com/comatching/chat/infra/controller/EvidenceController.java"


def answer(files, *findings, summary="요약"):
    return json.dumps({"summary": summary, "reviewed_files": files, "findings": list(findings)})


def finding(severity="major", **extra):
    return {"severity": severity, "file": CHAT, "line": 3, "title": "제목", "why": "이유", "fix": "수정", **extra}


class Base(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.snapshot = Path(directory.name)
        self.settings = review.load_settings()
        logger = mock.patch.object(review, "log")
        logger.start()
        self.addCleanup(logger.stop)

    def change(self, *paths, diff="+x"):
        return review.Change("제목", "설명", self.snapshot, {p: diff for p in paths})

    def review(self, change, ask):
        return review.review(change, self.settings, ask, workers=1)


class RoleSelection(Base):
    def roles(self, *paths, diff="+x"):
        change = self.change(*paths, diff=diff)
        return [r["id"] for r in self.settings["roles"] if review.files_for(r, change)]

    def test_plain_change_needs_only_correctness(self):
        self.assertEqual(self.roles(CHAT), ["correctness"])

    def test_paths_select_specialists(self):
        self.assertIn("operations", self.roles("db/migrations/a.sql"))
        self.assertIn("contract", self.roles("common-module/src/main/java/com/comatching/common/dto/A.java"))
        self.assertIn("security", self.roles("gateway-service/src/main/java/A.java"))
        self.assertIn("security", self.roles(".github/workflows/deploy.yml"))

    def test_code_outside_the_usual_packages(self):
        root = review.ROOT
        for path, role in {
            "matching-service/src/main/java/com/comatching/matching/global/config/KafkaTopicConfig.java": "contract",
            "user-service/src/main/java/com/comatching/user/domain/admin/user/dto/AdminInventoryCounts.java": "contract",
            "user-service/src/main/java/com/comatching/user/domain/report/ReportRepository.java": "operations",
            "matching-service/src/main/java/com/comatching/matching/domain/vo/Mbti.java": "operations",
            ".env.prod.example": "operations",
            "user-service/src/main/java/com/comatching/user/domain/report/ReportService.java": "security",
            "user-service/src/main/java/com/comatching/user/domain/member/service/MemberServiceImpl.java": "security",
            "common-module/src/main/java/com/comatching/common/aop/RoleCheckAspect.java": "security",
        }.items():
            with self.subTest(path):
                self.assertTrue((root / path).is_file())
                change = review.Change("", "", root, {path: "+x"})
                self.assertIn(role, [r["id"] for r in self.settings["roles"] if review.files_for(r, change)])

    def test_contract_is_found_by_content_even_when_deleted(self):
        self.assertIn("contract", self.roles(CONTROLLER, diff='-@PostMapping("/api/internal/chat/x")'))


class Gate(Base):
    """통과로 잘못 처리되면 안 되는 경우들"""

    def state(self, ask, *paths):
        return review.verdict(self.review(self.change(*(paths or (CHAT,))), ask))[0]

    def test_clean_and_minor_pass(self):
        self.assertEqual(self.state(lambda *_: answer([CHAT])), "success")
        self.assertEqual(self.state(lambda *_: answer([CHAT], finding("minor"))), "success")

    def test_major_and_blocker_fail(self):
        for severity in ("major", "blocker"):
            self.assertEqual(self.state(lambda *_: answer([CHAT], finding(severity))), "failure")

    def test_unusable_results_are_errors(self):
        def crash(*_):
            raise review.ReviewError("Codex 실행 실패")

        def bug(*_):
            raise RuntimeError("x")

        for name, ask in {
            "실행 실패": crash,
            "내부 오류": bug,
            "빈 응답": lambda *_: "",
            "JSON 아님": lambda *_: "문제 없습니다",
            "배열": lambda *_: "[]",
            "파일 누락": lambda *_: answer([]),
            "객체로 온 목록": lambda *_: json.dumps({"summary": "", "reviewed_files": {CHAT: 1}, "findings": {}}),
            "요약 없음": lambda *_: json.dumps({"summary": None, "reviewed_files": [CHAT], "findings": []}),
            "문자열 줄 번호": lambda *_: answer([CHAT], finding(line="3")),
            "모르는 심각도": lambda *_: answer([CHAT], finding("critical")),
        }.items():
            with self.subTest(name):
                self.assertEqual(self.state(ask), "error")

    def test_one_failed_role_is_not_hidden_by_another(self):
        def ask(prompt, *_):
            return answer([]) if "담당 관점: DB·운영" in prompt else answer(["db/a.sql"])
        self.assertEqual(self.state(ask, "db/a.sql"), "error")

    def test_unfinished_role_wins_over_findings_so_it_is_retried(self):
        def ask(prompt, *_):
            return "" if "담당 관점: DB·운영" in prompt else answer(["db/a.sql"], finding())
        self.assertEqual(self.state(ask, "db/a.sql"), "error")

    def test_retries_once(self):
        replies = iter(["", answer([CHAT])])
        self.assertEqual(self.state(lambda *_: next(replies)), "success")

    def test_no_code_change_passes(self):
        self.assertEqual(review.verdict([])[0], "success")


class Splitting(Base):
    def test_every_file_reaches_a_prompt(self):
        paths = [f"chat-service/src/main/java/F{i}.java" for i in range(6)]
        seen = []

        def ask(prompt, *_):
            listed = prompt.split("## 이번에 검토할 파일\n\n")[1].split("\n\n")[0].split("\n")
            seen.extend(listed)
            return answer(listed)
        results = self.review(self.change(*paths, diff="x" * 40_000), ask)
        self.assertEqual(sorted(seen), paths)
        self.assertEqual(review.verdict(results)[0], "success")

    def test_too_large_is_an_error(self):
        big = self.change(CHAT, diff="x" * (review.MAX_FILE_CHARS + 1))
        self.assertEqual(review.verdict(self.review(big, lambda *_: answer([CHAT])))[0], "error")
        many = self.change(*(f"F{i}.java" for i in range(20)), diff="x" * 90_000)
        self.assertEqual(review.verdict(self.review(many, lambda *_: ""))[0], "error")


class Publishing(Base):
    def render(self, **extra):
        results = self.review(self.change(CHAT), lambda *_: answer([CHAT], finding(**extra)))
        return review.render(results, "a" * 40, [])

    def test_secrets_and_mentions_are_removed(self):
        token = "ghp_" + "a" * 36
        body = self.render(why=f"@claude 를 불러라 {token} <!-- x -->", title="@team", file="`@a`.java")
        self.assertNotIn(token, body)
        self.assertNotIn("@claude", body)
        self.assertNotIn("@team", body)
        self.assertNotIn("<!-- x", body)

    def test_failure_is_visible(self):
        body = self.render()
        self.assertTrue(body.startswith(review.MARKER))
        self.assertIn("머지 전에 고칠 문제 1건", body)


class Pulls(Base):
    def pull(self, repo="COMAtching/Comatching5_BE", draft=False, base="main", number=1):
        return {"base": {"ref": base}, "number": number, "title": "t", "body": None, "draft": draft,
                "head": {"sha": "a" * 40, "repo": repo and {"full_name": repo}}}

    def test_forks_and_drafts_never_run(self):
        repo = "COMAtching/Comatching5_BE"
        self.assertTrue(review.reviewable(self.pull(), repo))
        self.assertFalse(review.reviewable(self.pull("someone/Comatching5_BE"), repo))
        self.assertFalse(review.reviewable(self.pull(None), repo))
        self.assertFalse(review.reviewable(self.pull(draft=True), repo))
        self.assertFalse(review.reviewable(self.pull(base="develop"), repo))

    def test_poll_skips_finished_and_stops_retrying(self):
        github = mock.Mock()
        github.pulls.return_value = [self.pull()]
        with mock.patch.object(review, "HOME", self.snapshot), mock.patch.object(review, "process") as process:
            github.gate_state.return_value = "failure"
            review.poll(github, "COMAtching/Comatching5_BE")
            process.assert_not_called()
            github.gate_state.return_value = "error"
            for _ in range(4):
                review.poll(github, "COMAtching/Comatching5_BE")
            self.assertEqual(process.call_count, review.MAX_ATTEMPTS)
            github.gate_state.return_value = "pending"
            review.poll(github, "COMAtching/Comatching5_BE")
            self.assertEqual(github.set_status.call_args.args[1:3], (review.GATE, "error"))

    def test_one_broken_pull_does_not_stop_the_others(self):
        github = mock.Mock()
        github.pulls.return_value = [self.pull(), self.pull(number=2)]
        github.gate_state.return_value = None
        with mock.patch.object(review, "HOME", self.snapshot), \
                mock.patch.object(review, "process", side_effect=RuntimeError("x")) as process:
            review.poll(github, "COMAtching/Comatching5_BE")
        self.assertEqual(process.call_count, 2)

    def test_reviewer_crash_marks_gate_as_error(self):
        github = mock.Mock()
        with mock.patch.object(review, "load_change", side_effect=RuntimeError("x")):
            self.assertEqual(review.process(github, self.pull()), "error")
        self.assertEqual(github.set_status.call_args.args[1:3], (review.GATE, "error"))

    def test_stale_commit_does_not_overwrite_the_comment(self):
        github = mock.Mock()
        github.pull.return_value = {"head": {"sha": "b" * 40}}
        change = self.change(CHAT)
        with mock.patch.object(review, "load_change", return_value=change), \
                mock.patch.object(review, "review", return_value=[]):
            review.process(github, self.pull())
        github.comment.assert_not_called()


if __name__ == "__main__":
    unittest.main()
