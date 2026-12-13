#!/usr/bin/env bash
# 쿠팡 모바일 브리지 — N100(Ubuntu) 릴레이 설치 스크립트
#
#   bash install.sh              # .env 확인 → systemd --user 서비스 등록·시작
#   bash install.sh --dry-run    # 무엇을 할지 보기만
#   bash install.sh --no-start   # 등록만 하고 시작은 나중에
#
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UNIT_NAME="coupang-relay.service"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT_PATH="$UNIT_DIR/$UNIT_NAME"
DRY_RUN=0
START=1

for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    --no-start) START=0 ;;
    -h|--help) sed -n '2,7p' "$0"; exit 0 ;;
    *) echo "알 수 없는 옵션: $arg" >&2; exit 2 ;;
  esac
done

say() { printf '\033[1;36m[relay]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[주의]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[중단]\033[0m %s\n' "$*" >&2; exit 1; }
run() {
  if [ "$DRY_RUN" -eq 1 ]; then echo "  (dry-run) $*"; else eval "$@"; fi
}

# 1) python3
command -v python3 >/dev/null 2>&1 || die "python3 가 없습니다: sudo apt install -y python3"
PY_VER="$(python3 -c 'import sys; print("%d.%d" % sys.version_info[:2])')"
say "python3 $PY_VER 확인"

# 2) 파일 점검
[ -f "$DIR/relay_poller.py" ] || die "relay_poller.py 가 $DIR 에 없습니다."
python3 -m py_compile "$DIR/relay_poller.py" || die "relay_poller.py 문법 오류"
mkdir -p "$DIR/state"

if [ ! -f "$DIR/.env" ]; then
  cp "$DIR/.env.example" "$DIR/.env"
  chmod 600 "$DIR/.env"
  warn ".env 를 새로 만들었습니다. 값을 채운 뒤 이 스크립트를 다시 실행하세요:"
  echo "        nano $DIR/.env"
  exit 1
fi
chmod 600 "$DIR/.env"

# 3) 설정 점검 (양쪽 연결까지 실제로 확인)
say "설정·연결 점검..."
if ! python3 "$DIR/relay_poller.py" --env "$DIR/.env" --check; then
  die "점검에 실패했습니다. 위 오류를 해결한 뒤 다시 실행하세요."
fi

# 4) systemd --user 유닛 등록
if ! systemctl --user show-environment >/dev/null 2>&1; then
  warn "systemd --user 를 쓸 수 없습니다 (WSL/컨테이너?)."
  warn "이 경우 직접 실행하세요:  cd $DIR && python3 relay_poller.py"
  exit 1
fi

mkdir -p "$UNIT_DIR"
say "유닛 설치: $UNIT_PATH"
run "install -m 644 '$DIR/coupang-relay.service' '$UNIT_PATH'"

# 사용자 서비스는 로그아웃 후에도 돌아야 하므로 linger 활성화
if command -v loginctl >/dev/null 2>&1; then
  if ! loginctl show-user "$USER" 2>/dev/null | grep -q 'Linger=yes'; then
    say "loginctl enable-linger $USER  (부팅 후에도 자동 시작)"
    run "sudo loginctl enable-linger '$USER'" || warn "linger 설정 실패 — 재부팅 후 수동 시작이 필요할 수 있습니다."
  fi
fi

run "systemctl --user daemon-reload"
run "systemctl --user enable '$UNIT_NAME'"

if [ "$START" -eq 1 ]; then
  run "systemctl --user restart '$UNIT_NAME'"
  sleep 2
  if [ "$DRY_RUN" -eq 0 ]; then
    systemctl --user --no-pager status "$UNIT_NAME" || true
  fi
fi

cat <<EOF

완료. 자주 쓰는 명령:
  systemctl --user status  $UNIT_NAME
  systemctl --user restart $UNIT_NAME
  journalctl --user -u $UNIT_NAME -f      # 실시간 로그
  systemctl --user stop    $UNIT_NAME
EOF
