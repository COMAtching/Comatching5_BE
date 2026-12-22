"""진짜 git 저장소와 가짜 docker·curl 로 remote-deploy.sh 의 성공·롤백 경로를 실행한다."""
import fcntl
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "remote-deploy.sh"
APPS = ["user-service", "matching-service", "chat-service", "item-service", "notification", "gateway-service"]

# 태그에 $BAD_TAG 가 있으면 $FAIL_AT 단계에서 실패한다. FAIL_ALWAYS 는 롤백도 실패시킨다.
DOCKER = r"""#!/usr/bin/env bash
echo "$*" >> "$LOG"
hash_of() { grep -h -e "^TAG_$(echo "$1" | tr 'a-z-' 'A-Z_')=" -e "^$1:" .env.images docker-compose.prod.yml | cksum | cut -d' ' -f1; }
bad() { [ "$FAIL_AT" = "$1" ] && { [ -n "${FAIL_ALWAYS:-}" ] || grep -q "$BAD_TAG" .env.images; }; }
[ -n "${HANG:-}" ] && [[ " $* " = *" up "* ]] && grep -q "$BAD_TAG" .env.images && exec sleep 30
case " $* " in
  *" pull "*)
    bad pull && exit 1
    [ -n "${REGISTRY_DOWN_AFTER:-}" ] && [ -f "$LOG.pulled" ] && exit 1
    touch "$LOG.pulled" ;;
  *" up "*)
    bad up && exit 1
    apps=${*##*--no-build}
    for app in ${apps:-user-service chat-service}; do hash_of "$app" > "$LOG.running.$app"; done
    [ -n "${DIE_ON_UP:-}" ] && ! grep -q "$BAD_TAG" .env.images && kill -9 "$(cat "$LOG.pid")" ;;
  *" config "*) echo "${!#} $(hash_of "${!#}")" ;;
  *" ps "*) echo "id-${!#}" ;;
  " inspect "*config-hash*) app=${!#}; echo "healthy $(cat "$LOG.running.${app#id-}" 2>/dev/null)" ;;
  " inspect "*) if bad health && [ "${!#}" = id-user-service ]; then echo unhealthy; else echo healthy; fi ;;
esac
exit 0
"""
CURL = r"""#!/usr/bin/env bash
if grep -q "$BAD_TAG" .env.images; then
  [ "$FAIL_AT" = smoke ] && exit 22
  [ "$FAIL_AT" = redirect ] && exit 0   # 3xx: curl 은 성공하고 본문은 비어 있다
fi
echo '[{"feature":"LOGIN"},{"feature":"SHOP_PAYMENT"}]'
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
        (self.root / ".gitignore").write_text(".env.prod\n.env.images\n.env.images.*\n")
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

    def deploy(self, sha, services, fail_at="", base="", **extra):
        env = {**os.environ, "PATH": f"{self.bin}:{os.environ['PATH']}", "LOG": str(self.log),
               "FAIL_AT": fail_at, "BAD_TAG": sha, "HEALTH_TIMEOUT": "0", "POLL_INTERVAL": "0", **extra}
        remember_pid = 'echo $$ > "$LOG.pid"; exec bash "$@"'
        return subprocess.run(["bash", "-c", remember_pid, "-", str(SCRIPT), sha, services, sha + "-1-1", base], cwd=self.root, env=env,
                              capture_output=True, text=True)

    def tags(self):
        lines = (self.root / ".env.images").read_text().split()
        tags = dict(line.split("=") for line in lines)
        self.deployed = tags.pop("DEPLOYED_SHA")
        return tags

    def test_success_changes_only_target_service(self):
        result = self.deploy(self.new, "user-service")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        tags = self.tags()
        self.assertEqual(len(tags), len(APPS))
        self.assertEqual(tags.pop("TAG_USER_SERVICE"), self.new + "-1-1")
        self.assertEqual(self.deployed, self.new)
        self.assertEqual(set(tags.values()), {self.old})
        self.assertEqual(self.git("rev-parse", "HEAD"), self.new)
        self.assertIn("image prune -af", self.log.read_text())
        self.assertFalse((self.root / ".env.images.pending").exists())

    def test_env_prod_is_never_modified(self):
        """모든 앱의 env_file 이라 바뀌면 6개가 전부 재생성된다."""
        before = (self.root / ".env.prod").read_text()
        self.deploy(self.new, " ".join(APPS))
        self.assertEqual((self.root / ".env.prod").read_text(), before)

    def test_config_only_deploy_keeps_all_tags(self):
        self.assertEqual(self.deploy(self.new, "").returncode, 0)
        self.assertEqual(set(self.tags().values()), {self.old})

    def test_every_failure_rolls_back(self):
        for stage in ("up", "health", "smoke", "redirect"):
            with self.subTest(stage):
                result = self.deploy(self.new, "user-service gateway-service", stage)
                self.assertEqual(result.returncode, 1)
                self.assertIn("롤백 완료", result.stdout)
                self.assertFalse((self.root / ".env.images.pending").exists())
                self.assertEqual(self.git("rev-parse", "HEAD"), self.old)
                self.assertEqual(set(self.tags().values()), {self.old})
                self.assertEqual(self.deployed, self.old)

    def steps(self):
        """컨테이너를 바꾸는 명령과, 전체를 띄우기 전에 정상을 확인한 서비스"""
        lines = [line.split(".env.images ")[-1] for line in self.log.read_text().splitlines()]
        self.log.unlink()
        last = max((i for i, line in enumerate(lines) if line == "up -d --no-build"), default=len(lines))
        return [line for i, line in enumerate(lines) if line.startswith(("stop", "up"))
                or (i < last and line.startswith("inspect") and "config-hash" not in line)]

    def paused(self, *apps):
        checks = ["inspect -f {{.State.Health.Status}} id-" + app for app in apps]
        return ["stop notification", "up -d --no-build " + " ".join(apps), *checks, "up -d --no-build"]

    def test_notifications_wait_while_a_service_they_call_is_replaced(self):
        self.assertEqual(self.deploy(self.old, "").returncode, 0)
        self.log.unlink()
        for app in ("user-service", "chat-service"):
            with self.subTest(app):
                self.deploy(self.new, app, "redirect")
                rollback = self.steps()
                rollback = rollback[-len(self.paused(app)):]
                self.assertEqual(rollback, self.paused(app))
        self.assertEqual(self.deploy(self.new, "user-service chat-service").returncode, 0)
        self.assertEqual(self.steps(), self.paused("user-service", "chat-service"))

    def test_notifications_keep_running_when_nothing_they_call_changes(self):
        self.assertEqual(self.deploy(self.old, "").returncode, 0)
        self.log.unlink()
        self.assertEqual(self.deploy(self.new, "item-service gateway-service").returncode, 0)
        self.assertEqual(self.steps(), ["up -d --no-build"])

    def test_notifications_wait_when_only_compose_settings_change(self):
        self.assertEqual(self.deploy(self.old, "").returncode, 0)
        self.log.unlink()
        changed = self.commit("user-service: mem_limit 896m")
        self.git("reset", "-q", "--hard", self.old)
        self.assertEqual(self.deploy(changed, "").returncode, 0)
        self.assertEqual(self.steps(), self.paused("user-service"))

    @unittest.skipUnless(shutil.which("flock"), "flock 명령이 없는 환경")
    def test_overlapping_deploy_is_refused(self):
        with open(self.root / ".git/deploy.lock", "w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            result = self.deploy(self.new, "user-service")
        self.assertEqual(result.returncode, 1)
        self.assertFalse(self.log.exists())
        self.assertEqual(self.git("rev-parse", "HEAD"), self.old)
        self.assertEqual(self.deploy(self.new, "user-service").returncode, 0)

    def test_rollback_cut_off_midway_is_finished_by_the_next_run(self):
        """롤백 도중 스크립트가 죽고 다음 배포의 이미지 받기까지 실패해도 컨테이너를 정상 버전으로 되돌린다."""
        self.assertEqual(self.deploy(self.old, "").returncode, 0)
        killed = self.deploy(self.new, "user-service", "smoke", DIE_ON_UP="1")
        self.assertEqual(killed.returncode, -9)
        self.assertEqual(set(self.tags().values()), {self.old})  # 태그만 보면 정상으로 보인다
        self.log.unlink()
        self.assertEqual(self.deploy(self.new, "chat-service", "pull").returncode, 1)
        self.assertIn("up -d --no-build", self.steps())
        # 되돌린 뒤에는 다시 정상 상태로 본다
        self.deploy(self.new, "chat-service", "pull")
        self.assertNotIn("up -d --no-build", self.steps())

    def test_failed_pull_leaves_containers_alone(self):
        result = self.deploy(self.new, "user-service", "pull")
        self.assertEqual(result.returncode, 1)
        self.assertNotIn(" up ", self.log.read_text())
        self.assertEqual(self.git("rev-parse", "HEAD"), self.old)
        self.assertEqual(set(self.tags().values()), {self.old})

    def test_tags_copied_from_another_server_are_kept(self):
        tags = "".join(f"TAG_{app.upper().replace('-', '_')}=tag-{app}\n" for app in APPS)
        (self.root / ".env.images").write_text(f"DEPLOYED_SHA={self.old}\n{tags}")
        self.assertEqual(self.deploy(self.new, "chat-service", base=self.old).returncode, 0)
        result = self.tags()
        self.assertEqual(result["TAG_CHAT_SERVICE"], self.new + "-1-1")
        self.assertEqual(result["TAG_ITEM_SERVICE"], "tag-item-service")

    def test_only_targets_are_pulled(self):
        self.deploy(self.new, "chat-service")
        pulls = [line for line in self.log.read_text().splitlines() if " pull " in line]
        self.assertEqual(len(pulls), 1)
        self.assertTrue(pulls[0].endswith("pull -q chat-service"))

    def test_rollback_does_not_need_the_registry(self):
        result = self.deploy(self.new, "user-service", "health", REGISTRY_DOWN_AFTER="1")
        self.assertIn("롤백 완료", result.stdout)

    @unittest.skipUnless(shutil.which("timeout"), "timeout 명령이 없는 환경")
    def test_hanging_start_is_rolled_back(self):
        result = self.deploy(self.new, "user-service", HANG="1", UP_TIMEOUT="1")
        self.assertIn("롤백 완료", result.stdout)

    def test_stale_run_cannot_overwrite_a_newer_deploy(self):
        self.assertEqual(self.deploy(self.new, " ".join(APPS), base=self.old).returncode, 0)
        self.log.unlink()
        result = self.deploy(self.old, "chat-service", base=self.old)
        self.assertEqual(result.returncode, 1)
        self.assertFalse(self.log.exists())
        self.assertEqual(self.git("rev-parse", "HEAD"), self.new)

    def test_first_deploy_refuses_an_unknown_running_version(self):
        (self.root / ".env.prod").write_text("IMAGE_TAG=latest\n")
        self.assertEqual(self.deploy(self.new, "user-service").returncode, 1)
        self.assertFalse(self.log.exists())
        self.assertEqual(self.git("rev-parse", "HEAD"), self.old)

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
