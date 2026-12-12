#!/bin/bash
# ============================================================
# security/create_key.sh — 시크릿 암호화 키 생성·교체 (보안 조치 H6, v2.7.13)
# ============================================================
#
# 사용방법 (앱을 실행하는 계정으로, 또는 root 로 실행):
#   bash security/create_key.sh                 # 처음 만들기 — security/encryption.key
#   bash security/create_key.sh --rotate        # 키 교체 — 지금 키를 encryption.key.old 로 옮기고 새 키 생성
#   bash security/create_key.sh --owner appuser # root 로 실행할 때 파일 소유자 지정(기본: 앱 디렉토리 소유자)
#
# 동작:
#   - 64자 랜덤 키를 encryption.key 한 줄로 쓴다(디렉토리 700, 파일 600). 키 값은 화면에 찍지 않는다.
#   - env.sh 가 이 파일을 읽어 HEAP_ANALYZER_ENCRYPTION_KEY 로 넘기고, encryption.key.old 는 _OLD 로 넘긴다.
#   - 기존 키가 있으면 덮어쓰지 않는다 — 키를 잃으면 DB 비밀번호·API 키·OTP seed 를 되살릴 수 없다.
#
# 만든 뒤:
#   1. bash restart.sh — 앱이 기존 시크릿(이전 키 값)을 새 키로 다시 봉인한다. 재빌드는 필요 없다.
#   2. 기동 로그의 [Secret] action=rekey-check 줄 확인 — dbPasswordSource=FILE(...) 이면 끝, 경고가 있으면 그 문구대로.
#   3. encryption.key 를 저장소 밖 안전한 곳에 따로 보관한다. (security/ 는 .gitignore 대상 — 이 스크립트만 커밋된다)
#   교체(--rotate)였다면: 한 번 더 재기동해 previousKeyHits=0 을 확인한 뒤 encryption.key.old 를 지운다.
#
# ============================================================

set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$(dirname "$SCRIPT_DIR")"
KEY_FILE="${ENCRYPTION_KEY_FILE:-$SCRIPT_DIR/encryption.key}"
OLD_FILE="${ENCRYPTION_KEY_OLD_FILE:-$SCRIPT_DIR/encryption.key.old}"
KEY_DIR="$(dirname "$KEY_FILE")"

MODE=create
OWNER=""
while [ $# -gt 0 ]; do
    case "$1" in
        --rotate) MODE=rotate ;;
        --owner)
            shift
            [ $# -gt 0 ] || { echo "[create_key] --owner 다음에 계정 이름이 필요합니다" >&2; exit 2; }
            OWNER="$1" ;;
        -h|--help) sed -n '2,24p' "$0"; exit 0 ;;
        *) echo "[create_key] 알 수 없는 옵션: $1 (--rotate / --owner <계정> / --help)" >&2; exit 2 ;;
    esac
    shift
done

die() { echo "[create_key] 중단: $*" >&2; exit 1; }

# 키 값은 찍지 않고, 어떤 키인지 구분할 지문(sha256 앞 12자리)만 보인다 — 백업본과 대조용
fingerprint() { head -n 1 "$1" | tr -d '\r\n' | sha256sum | cut -c1-12; }

gen_key() {
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -base64 48 | tr -d '\n'
    else
        head -c 48 /dev/urandom | base64 | tr -d '\n'
    fi
}

# root 로 만들면 앱을 실행하는 계정이 읽을 수 있게 소유자를 넘긴다(기본: 앱 디렉토리 소유자). 키를 만들기 전에 확인한다
if [ "$(id -u)" -eq 0 ]; then
    [ -n "$OWNER" ] || OWNER="$(stat -c '%U' "$APP_DIR")"
    id "$OWNER" >/dev/null 2>&1 || die "계정이 없습니다: $OWNER — --owner 로 앱을 실행하는 계정을 지정하세요"
elif [ -n "$OWNER" ]; then
    echo "[create_key] 참고: root 가 아니라 --owner 는 무시했습니다(소유자 = $(id -un))" >&2
    OWNER=""
fi

umask 077
mkdir -p "$KEY_DIR" || die "디렉토리를 만들 수 없습니다: $KEY_DIR"
chmod 700 "$KEY_DIR"

if [ "$MODE" = create ]; then
    if [ -e "$KEY_FILE" ]; then
        die "이미 키가 있습니다: $KEY_FILE (지문 $(fingerprint "$KEY_FILE")) — 덮어쓰지 않습니다. 교체하려면 --rotate"
    fi
else
    [ -s "$KEY_FILE" ] || die "교체할 현재 키가 없습니다: $KEY_FILE — 처음이면 옵션 없이 실행하세요"
    if [ -e "$OLD_FILE" ]; then
        die "이전 교체가 아직 끝나지 않았습니다: $OLD_FILE 가 남아 있습니다. 재기동해 [Secret] action=rekey-check 의"\
" previousKeyHits=0 을 확인한 뒤 그 파일을 지우고 다시 실행하세요"
    fi
fi

# 새 키를 임시 파일에 다 쓴 뒤 옮긴다 — 도중에 끊겨도 반쪽짜리 키 파일이 남지 않는다
TMP="$(mktemp "$KEY_DIR/.encryption.key.XXXXXX")" || die "임시 파일을 만들 수 없습니다: $KEY_DIR"
trap 'command rm -f -- "$TMP"' EXIT
KEY="$(gen_key)"
[ "${#KEY}" -ge 32 ] || die "키 생성 실패(길이 ${#KEY})"
printf '%s\n' "$KEY" > "$TMP" || die "키를 쓸 수 없습니다: $TMP"
unset KEY
chmod 600 "$TMP"

if [ "$MODE" = rotate ]; then
    mv -- "$KEY_FILE" "$OLD_FILE" || die "현재 키를 $OLD_FILE 로 옮기지 못했습니다"
    chmod 600 "$OLD_FILE"
fi
mv -- "$TMP" "$KEY_FILE" || die "키 파일을 만들지 못했습니다: $KEY_FILE"
trap - EXIT

if [ -n "$OWNER" ] && [ "$OWNER" != root ]; then
    chown "$OWNER" "$KEY_DIR" "$KEY_FILE" || die "소유자를 $OWNER 로 바꾸지 못했습니다(키 파일은 만들어졌습니다: $KEY_FILE)"
    if [ "$MODE" = rotate ]; then chown "$OWNER" "$OLD_FILE"; fi
fi

echo "[create_key] 키를 만들었습니다: $KEY_FILE (지문 $(fingerprint "$KEY_FILE"), 소유자 $(stat -c '%U' "$KEY_FILE"), 권한 600)"
[ "$MODE" = rotate ] && echo "[create_key] 이전 키: $OLD_FILE (지문 $(fingerprint "$OLD_FILE")) — 재봉인이 끝날 때까지 지우지 마세요"

# 환경변수로 키를 주는 설정이 있으면 env.sh 는 그것을 먼저 쓴다 — 이 파일이 무시되는 경우를 미리 알린다
if [ -f "$APP_DIR/env.local.sh" ] && grep -q 'HEAP_ANALYZER_ENCRYPTION_KEY' "$APP_DIR/env.local.sh"; then
    echo "[create_key] 경고: $APP_DIR/env.local.sh 에 HEAP_ANALYZER_ENCRYPTION_KEY 가 있습니다 — env.sh 는 그 값을 먼저 쓰므로 이 키 파일이 무시됩니다." >&2
fi

cat <<EOF
다음 할 일:
  1. bash $APP_DIR/restart.sh  — 기존 시크릿을 새 키로 다시 봉인한다(재빌드 불필요)
  2. 기동 로그에서 [Secret] action=rekey-check 확인 — dbPasswordSource=FILE(...) 이면 끝, WARN 이 있으면 그 문구대로
  3. $KEY_FILE 을 저장소 밖 안전한 곳에 따로 보관(잃으면 시크릿을 되살릴 수 없다)
EOF
[ "$MODE" = rotate ] && echo "  4. 한 번 더 재기동해 previousKeyHits=0 을 확인한 뒤 $OLD_FILE 삭제"
exit 0
