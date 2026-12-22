import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

DEPLOY = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEPLOY))
import plan  # noqa: E402

JAVA = "src/main/java/com/comatching"


def classify(*paths, lines=10, content=""):
    return plan.classify([(p, lines) for p in paths], lambda _: content)


class ServiceSelection(unittest.TestCase):
    def test_only_changed_service_is_deployed(self):
        result = classify(f"chat-service/{JAVA}/chat/domain/service/chat/ChatService.java")
        self.assertEqual(result["services"], ["chat-service"])
        self.assertEqual(result["risk"], "low")

    def test_shared_build_inputs_deploy_everything(self):
        for path in (f"common-module/{JAVA}/common/util/A.java", "build.gradle", "Dockerfile.ci", "gradle.properties"):
            with self.subTest(path):
                self.assertEqual(classify(path)["services"], list(plan.SERVICES))

    def test_tests_and_docs_deploy_nothing(self):
        result = classify("chat-service/src/test/java/A.java", "docs/a.md",
                          "common-module/src/test/java/B.java", "run-local.sh")
        self.assertEqual((result["services"], result["risk"]), ([], "low"))

    def test_manual_run_deploys_everything_with_approval(self):
        result = plan.make_plan("", "HEAD", True)
        self.assertEqual((result["services"], result["risk"]), (list(plan.SERVICES), "high"))


class Risk(unittest.TestCase):
    def test_high_risk_paths(self):
        for path in (
            f"common-module/{JAVA}/common/dto/member/A.java",
            "db/migrations/20270101_01_a.sql",
            f"user-service/{JAVA}/user/domain/member/entity/Member.java",
            "docker-compose.prod.yml",
            "chat-service/src/main/resources/application-aws.yml",
            ".github/workflows/deploy.yml",
            "deploy/remote-deploy.sh",
            f"gateway-service/{JAVA}/gateway/filter/A.java",
            f"user-service/{JAVA}/user/domain/auth/service/AuthService.java",
            f"user-service/{JAVA}/user/global/security/filter/A.java",
            f"item-service/{JAVA}/item/domain/order/service/OrderService.java",
            f"matching-service/{JAVA}/matching/infra/kafka/A.java",
            f"chat-service/{JAVA}/chat/infra/controller/InternalChatPushController.java",
            "chat-service/build.gradle",
            "some-new-dir/file.txt",
        ):
            with self.subTest(path):
                self.assertEqual(classify(path)["risk"], "high")

    def test_internal_api_is_found_by_content(self):
        path = f"chat-service/{JAVA}/chat/infra/controller/ReportChatEvidenceController.java"
        self.assertEqual(classify(path)["risk"], "low")
        self.assertEqual(classify(path, content='@GetMapping("/api/internal/x")')["risk"], "high")

    def test_large_change_needs_approval(self):
        path = f"chat-service/{JAVA}/chat/domain/service/chat/ChatService.java"
        self.assertEqual(classify(path, lines=500)["risk"], "low")
        self.assertEqual(classify(path, lines=501)["risk"], "high")

    def test_one_high_risk_file_decides(self):
        self.assertEqual(classify("docs/a.md", "db/migrations/a.sql")["risk"], "high")

    def test_migrations_are_listed_for_the_approver(self):
        result = classify("db/migrations/b.sql", "db/migrations/a.sql")
        self.assertIn("db/migrations/a.sql", plan.summary(result, "a" * 40, "b" * 40))


class GitDiff(unittest.TestCase):
    def test_unapproved_change_below_a_safe_one_still_needs_approval(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)

            def commit(path, text):
                (root / path).parent.mkdir(parents=True, exist_ok=True)
                (root / path).write_text(text)
                run("add", "-A")
                run("commit", "-qm", "x")
                return run("rev-parse", "HEAD").strip()

            def run(*args):
                return subprocess.run(
                    ("git", "-C", directory, "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false")
                    + args, check=True, capture_output=True, text=True).stdout

            run("init", "-q")
            deployed = commit("docs/a.md", "a")
            rejected = commit("db/migrations/한글.sql", "select 1;\n")
            head = commit("docs/b.md", "b")
            original, plan.git = plan.git, run
            self.addCleanup(setattr, plan, "git", original)
            self.assertEqual(plan.classify(plan.read_changes(deployed, head))["risk"], "high")
            self.assertEqual(plan.classify(plan.read_changes(deployed, head))["migrations"], ["db/migrations/한글.sql"])
            self.assertEqual(plan.classify(plan.read_changes(rejected, head))["risk"], "low")

    def test_unknown_base_falls_back_to_full_deploy(self):
        self.assertEqual(plan.make_plan("0" * 40, "HEAD", False)["risk"], "high")
        self.assertEqual(plan.make_plan("", "HEAD", False)["services"], list(plan.SERVICES))


if __name__ == "__main__":
    unittest.main()
