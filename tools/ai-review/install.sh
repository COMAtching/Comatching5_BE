#!/usr/bin/env bash
# 이 Mac 에서 2분마다 새 PR 을 확인하도록 등록한다. 제거: ./install.sh --uninstall
#
# 작업 중인 저장소와 섞이지 않게 전용 클론을 쓴다. 검증기와 기준은 항상 origin/main 의
# 것을 쓰므로, PR 이 자기 자신을 검사하는 규칙을 바꿀 수 없다.
set -euo pipefail

LABEL=com.comatching.ai-review
BASE="$HOME/.comatching-ai-review"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
REPO=https://github.com/COMAtching/Comatching5_BE.git

launchctl bootout "gui/$(id -u)/$LABEL" 2>/dev/null || true
if [ "${1:-}" = --uninstall ]; then
  rm -f "$PLIST"
  echo "등록을 해제했다. 클론과 로그는 $BASE 에 남아 있다."
  exit 0
fi

CODEX=$(command -v codex) || { echo "codex 를 찾을 수 없다"; exit 1; }
PYTHON=$(command -v python3)
GH=$(command -v gh) || { echo "gh 를 찾을 수 없다"; exit 1; }
codex login status || { echo "먼저 codex login 을 실행한다"; exit 1; }
gh auth status > /dev/null || { echo "먼저 gh auth login 을 실행한다"; exit 1; }

mkdir -p "$BASE" "$(dirname "$PLIST")"
[ -d "$BASE/repo/.git" ] || git clone -q "$REPO" "$BASE/repo"

"$PYTHON" - "$PLIST" "$LABEL" "$BASE" "$PYTHON" \
  "$(dirname "$CODEX"):$(dirname "$GH"):$(dirname "$PYTHON"):/usr/bin:/bin:/usr/sbin:/sbin" <<'PY'
import plistlib
import sys
plist, label, base, python, path = sys.argv[1:]
command = ('cd "$1/repo" && git fetch -q origin main && git reset -q --hard origin/main '
           '&& exec "$2" tools/ai-review/review.py')
with open(plist, "wb") as output:
    plistlib.dump({
        "Label": label,
        "ProgramArguments": ["/bin/bash", "-c", command, "ai-review", base, python],
        "EnvironmentVariables": {"PATH": path, "LANG": "ko_KR.UTF-8"},
        "StartInterval": 120,
        "RunAtLoad": True,
        "ProcessType": "Background",
        "StandardOutPath": f"{base}/review.log",
        "StandardErrorPath": f"{base}/review.log",
    }, output)
PY
launchctl bootstrap "gui/$(id -u)" "$PLIST"
echo "등록했다. 로그: $BASE/review.log"
