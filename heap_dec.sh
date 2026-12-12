#!/bin/bash
# ============================================================
# heap_dec.sh — AES 복호화 스크립트
# ============================================================
#
# 사용방법:
#   bash heap_dec.sh "암호화된 문자열"
#   bash heap_dec.sh "ENC(암호화된 문자열)"
#
# 예시:
#   bash heap_dec.sh "<암호문>"
#   bash heap_dec.sh "ENC(<암호문>)"
#
# 출력:
#   Decrypted: <평문 비밀번호>
#
# ============================================================

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# 운영 암호화 키는 security/encryption.key 에 있고 env.sh 가 그것을 HEAP_ANALYZER_ENCRYPTION_KEY 로 읽는다.
# 앱과 같은 키로 암복호화해야 하므로 env.sh 를 거친다 — 거치지 않으면 내장 기본 키로 만들어져
# 앱이 이전 키로만 풀어 쓰는 값이 된다(보안 조치 H6, 2026-12-12). 환경변수로 직접 준 키가 있으면 그것이 우선이다.
if [ -z "${HEAP_ANALYZER_ENCRYPTION_KEY:-}" ] && [ -f "$SCRIPT_DIR/env.sh" ]; then
    . "$SCRIPT_DIR/env.sh"
fi

if [ -z "$1" ]; then
    echo "사용법: bash heap_dec.sh \"암호화된 문자열\""
    echo "예시:   bash heap_dec.sh \"hex문자열\""
    echo "        bash heap_dec.sh \"ENC(hex문자열)\""
    echo ""
    echo "환경변수 HEAP_ANALYZER_ENCRYPTION_KEY로 암호화 키를 설정할 수 있습니다."
    echo "암호화 시 사용한 키와 동일해야 복호화됩니다."
    echo "환경변수 HEAP_ANALYZER_JAR 로 사용할 JAR 경로를 직접 지정할 수 있습니다."
    exit 1
fi

# JAR 자동 탐색 — pom.xml <version> 변경에 자동 추종 (버전 하드코딩 시 버전업마다 스크립트가 깨짐).
# target/ 의 heap-analyzer-*.jar 중 가장 최근 빌드본 사용. -sources 는 제외.
JAR_PATH="${HEAP_ANALYZER_JAR:-}"
if [ -z "$JAR_PATH" ]; then
    JAR_PATH=$(ls -t "$SCRIPT_DIR"/target/heap-analyzer-*.jar 2>/dev/null \
               | grep -v -- '-sources\.jar$' | head -1)
fi

if [ -z "$JAR_PATH" ] || [ ! -f "$JAR_PATH" ]; then
    echo "[ERROR] JAR 파일을 찾을 수 없습니다: $SCRIPT_DIR/target/heap-analyzer-*.jar"
    echo "먼저 빌드를 실행하세요: mvn clean package -DskipTests"
    exit 1
fi

INPUT="$1"
# ENC()로 감싸여 있지 않으면 자동으로 감싸기
if [[ "$INPUT" != ENC\(*\) ]]; then
    INPUT="ENC($INPUT)"
fi

# Boot 3.2+ 는 PropertiesLauncher 가 org.springframework.boot.loader.launch 로 이동.
# 신규 위치 우선 시도 → 미존재(구 Boot 2 JAR) 시 구 위치로 폴백.
run_aes() {
    java -cp "$JAR_PATH" \
        -Dloader.main=com.heapdump.analyzer.util.AesEncryptor \
        "$1" decrypt "$2"
}

OUT=$(run_aes org.springframework.boot.loader.launch.PropertiesLauncher "$INPUT" 2>&1); RC=$?
if [ $RC -ne 0 ] && echo "$OUT" | grep -q "Could not find or load main class"; then
    OUT=$(run_aes org.springframework.boot.loader.PropertiesLauncher "$INPUT" 2>&1); RC=$?
fi

printf '%s\n' "$OUT"
exit $RC
