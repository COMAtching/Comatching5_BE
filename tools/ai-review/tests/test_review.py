import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import review  # noqa: E402

CHAT = "chat-service/src/main/java/com/comatching/chat/domain/service/chat/ChatService.java"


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
        home = mock.patch.object(review, "HOME", self.snapshot)
        home.start()
        self.addCleanup(home.stop)

    def change(self, *paths, diff="+x"):
        return review.Change("제목", "설명", self.snapshot, {p: diff for p in paths})

    def review(self, change, ask):
        return review.review(change, self.settings, ask, workers=1)


class Roles(Base):
    def test_every_role_sees_every_file_with_its_own_prompt(self):
        prompts = []

        def ask(prompt, *_):
            prompts.append(prompt)
            return answer([CHAT, "db/a.sql"])
        results = self.review(self.change(CHAT, "db/a.sql"), ask)
        self.assertEqual(len(results), len(self.settings["roles"]))
        self.assertEqual(len(prompts), len(self.settings["roles"]))
        for prompt in prompts:
            self.assertEqual(prompt.count("## 담당 관점:"), 1)


class Gate(Base):
    """통과로 잘못 처리되면 안 되는 경우들"""

    def state(self, ask, *paths):
        return review.verdict(self.review(self.change(*(paths or (CHAT,))), ask))[0]

    def test_only_blocker_fails_but_major_is_shown(self):
        results = self.review(self.change(CHAT), lambda *_: answer([CHAT], finding("major")))
        self.assertEqual(review.verdict(results), ("success", "통과. 머지 전에 확인할 major %d건" % len(self.settings["roles"])))
        self.assertEqual(self.state(lambda *_: answer([CHAT], finding("blocker"))), "failure")

    def test_clean_and_minor_pass(self):
        self.assertEqual(self.state(lambda *_: answer([CHAT])), "success")
        self.assertEqual(self.state(lambda *_: answer([CHAT], finding("minor"))), "success")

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
            return "" if "담당 관점: DB·운영" in prompt else answer(["db/a.sql"], finding("blocker"))
        self.assertEqual(self.state(ask, "db/a.sql"), "error")

    def test_retries_once(self):
        replies = iter([""] + [answer([CHAT])] * len(self.settings["roles"]))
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
        self.assertEqual(sorted(seen), sorted(paths * len(self.settings["roles"])))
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
        body = self.render(severity="blocker")
        self.assertTrue(body.startswith(review.MARKER))
        self.assertIn(f"머지 전에 고칠 blocker {len(self.settings['roles'])}건", body)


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


class AutoMerge(Base):
    def setUp(self):
        super().setUp()
        self.github = mock.Mock()
        self.github.tests.return_value = "passed"
        self.github.changes_requested.return_value = False

    def eligible(self, low_risk=True, **extra):
        change = self.change(CHAT)
        change.low_risk = low_risk
        found = [finding(**extra)] if extra else []
        results = self.review(change, lambda *_: answer([CHAT], *found))
        return review.can_auto_merge(change, results, self.settings)

    def test_only_low_risk_without_serious_findings(self):
        self.assertTrue(self.eligible())
        self.assertTrue(self.eligible(severity="minor"))
        self.assertFalse(self.eligible(severity="major"))
        self.assertFalse(self.eligible(severity="blocker"))
        self.assertFalse(self.eligible(low_risk=False))

    def test_reviewer_and_tools_never_merge_themselves(self):
        for path in ("tools/ai-review/review.py", "tools/bank-transaction-probe/x.mjs", "CLAUDE.md",
                     "AGENTS.md", "docs/code-review-guidelines.md"):
            with self.subTest(path):
                self.assertFalse(review.low_risk("a", "b", ["docs/a.md", path]))

    def test_missing_classifier_means_no_auto_merge(self):
        with mock.patch.object(review, "ROOT", self.snapshot):
            self.assertFalse(review.low_risk("a", "b", ["docs/a.md"]))

    def test_waits_for_tests_then_merges_the_reviewed_commit(self):
        review.update_ready(1, "a" * 40)
        self.github.tests.return_value = "waiting"
        review.merge_when_ready(self.github, 1, "a" * 40)
        self.github.merge.assert_not_called()
        self.github.tests.return_value = "passed"
        review.merge_when_ready(self.github, 1, "a" * 40)
        review.merge_when_ready(self.github, 1, "a" * 40)
        self.github.merge.assert_called_once_with(1, "a" * 40)

    def test_never_merges_when_something_is_wrong(self):
        review.merge_when_ready(self.github, 1, "a" * 40)      # 대상으로 정해지지 않음
        review.update_ready(1, "a" * 40)
        review.merge_when_ready(self.github, 1, "b" * 40)      # 새 커밋
        self.github.changes_requested.return_value = True
        review.merge_when_ready(self.github, 1, "a" * 40)      # 사람이 수정을 요청함
        self.github.changes_requested.return_value = False
        self.github.tests.return_value = "failed"
        review.merge_when_ready(self.github, 1, "a" * 40)      # 테스트 실패
        self.github.merge.assert_not_called()

    def test_failed_merge_is_reported_once(self):
        review.update_ready(1, "a" * 40)
        self.github.merge.side_effect = review.ReviewError("409")
        for _ in range(3):
            review.merge_when_ready(self.github, 1, "a" * 40)
        self.assertEqual(self.github.merge.call_count, 1)
        self.assertEqual(self.github.set_status.call_args.args[2], "error")

    def test_required_checks(self):
        def state(*runs):
            data = {"check_runs": [{"id": i, "name": n, "conclusion": c, "app": {"slug": app}}
                                   for i, (n, c, app) in enumerate(runs)]}
            with mock.patch.object(review, "gh_api", return_value=data):
                return review.GitHub("o/r").tests("a")
        unit, integration, actions = "단위 테스트", "통합 테스트", "github-actions"
        self.assertEqual(state((unit, "success", actions), (integration, "success", actions)), "passed")
        self.assertEqual(state((unit, "success", actions)), "waiting")
        self.assertEqual(state((unit, "success", actions), (integration, None, actions)), "waiting")
        self.assertEqual(state((unit, "success", actions), (integration, "cancelled", actions)), "failed")
        self.assertEqual(state((unit, "success", actions), (integration, "success", "someone")), "waiting")


if __name__ == "__main__":
    unittest.main()
