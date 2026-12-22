"""진짜 git 저장소와 가짜 docker·curl 로 remote-deploy.sh 의 성공·롤백 경로를 실행한다."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "remote-deploy.sh"
APPS = ["user-service", "matching-service", "chat-service", "item-service", "notification", "gateway-service"]

# 태그에 $BAD_TAG 가 있으면 $FAIL_AT 단계에서 실패한다. FAIL_ALWAYS 는 롤백도 실패시킨다.
DOCKER = r"""#!/usr/bin/env bash
echo "$*" >> "$LOG"
bad() { [ "$FAIL_AT" = "$1" ] && { [ -n "${FAIL_ALWAYS:-}" ] || grep -q "$BAD_TAG" .env.images; }; }
case " $* " in
  *" pull "*) bad pull && exit 1 ;;
  *" up "*) bad up && exit 1 ;;
  *" ps "*) echo "id-${!#}" ;;
  " inspect "*) if bad health && [ "${!#}" = id-user-service ]; then echo unhealthy; else echo healthy; fi ;;
esac
exit 0
"""
CURL = r"""#!/usr/bin/env bash
[ "$FAIL_AT" = smoke ] && grep -q "$BAD_TAG" .env.images && exit 22
exit 0
"""


class RemoteDeploy(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name) / "repo"
        self.bin = Path(directory.name) / "bin"
        self.log = Path(directory.name) / "log"
        self.root.mkdir()
        self.bin.mkdir()
        for name, body in (("docker", DOCKER), ("curl", CURL)):
            (self.bin / name).write_text(body)
            (self.bin / name).chmod(0o755)
        self.git("init", "-q")
        (self.root / ".gitignore").write_text(".env.prod\n.env.images\n.deploy-state/\n")
        self.old = self.commit("1")
        (self.root / ".env.prod").write_text(f"SECRET=x\nIMAGE_TAG={self.old}\n")
        self.new = self.commit("2")
        self.git("reset", "-q", "--hard", self.old)

    def git(self, *args):
        return subprocess.run(
            ("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + args,
            cwd=self.root, check=True, capture_output=True, text=True).stdout.strip()

    def commit(self, text):
        (self.root / "docker-compose.prod.yml").write_text(text)
        self.git("add", "-A")
        self.git("commit", "-qm", text)
        return self.git("rev-parse", "HEAD")

    def deploy(self, sha, services, fail_at="", **extra):
        env = {**os.environ, "PATH": f"{self.bin}:{os.environ['PATH']}", "LOG": str(self.log),
               "FAIL_AT": fail_at, "BAD_TAG": sha, "HEALTH_TIMEOUT": "0", "POLL_INTERVAL": "0", **extra}
        return subprocess.run(["bash", str(SCRIPT), sha, services], cwd=self.root, env=env,
                              capture_output=True, text=True)

    def tags(self):
        lines = (self.root / ".env.images").read_text().split()
        return dict(line.split("=") for line in lines)

    def test_success_changes_only_target_service(self):
        result = self.deploy(self.new, "user-service")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        tags = self.tags()
        self.assertEqual(len(tags), len(APPS))
        self.assertEqual(tags.pop("TAG_USER_SERVICE"), self.new)
        self.assertEqual(set(tags.values()), {self.old})
        self.assertEqual(self.git("rev-parse", "HEAD"), self.new)
        self.assertIn("image prune -af", self.log.read_text())

    def test_env_prod_is_never_modified(self):
        """모든 앱의 env_file 이라 바뀌면 6개가 전부 재생성된다."""
        before = (self.root / ".env.prod").read_text()
        self.deploy(self.new, " ".join(APPS))
        self.assertEqual((self.root / ".env.prod").read_text(), before)

    def test_config_only_deploy_keeps_all_tags(self):
        self.assertEqual(self.deploy(self.new, "").returncode, 0)
        self.assertEqual(set(self.tags().values()), {self.old})

    def test_every_failure_rolls_back(self):
        for stage in ("pull", "up", "health", "smoke"):
            with self.subTest(stage):
                result = self.deploy(self.new, "user-service gateway-service", stage)
                self.assertEqual(result.returncode, 1)
                self.assertIn("롤백 완료", result.stdout)
                self.assertEqual(self.git("rev-parse", "HEAD"), self.old)
                self.assertEqual(set(self.tags().values()), {self.old})

    def test_failed_rollback_is_reported(self):
        result = self.deploy(self.new, "user-service", "health", FAIL_ALWAYS="1")
        self.assertEqual(result.returncode, 1)
        self.assertIn("롤백도 실패", result.stdout)

    def test_interrupted_deploy_does_not_become_the_rollback_target(self):
        self.assertEqual(self.deploy(self.old, "").returncode, 0)
        self.git("reset", "-q", "--hard", self.new)
        images = self.root / ".env.images"
        images.write_text(images.read_text().replace(self.old, self.new))
        self.deploy(self.new, "chat-service", "health")
        self.assertEqual(self.git("rev-parse", "HEAD"), self.old)
        self.assertEqual(set(self.tags().values()), {self.old})

    def test_unknown_service_is_rejected_before_touching_containers(self):
        self.assertEqual(self.deploy(self.new, "nope").returncode, 1)
        self.assertFalse(self.log.exists())
        self.assertEqual(self.git("rev-parse", "HEAD"), self.old)


if __name__ == "__main__":
    unittest.main()
