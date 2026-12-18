# S4. 외부 프로세스·원격 서버 연동 — 조사 결과

> 기간: 2026-12-14 · 대상 커밋: `7fed428` (v2.7.14) + 미커밋분(S2-006 동시 로그인 제한 — 이 영역과 무관). 운영 18080 배포본과 같다 · 기준: 행안부 1-5 · 2-11(SSH) · 2-3, 금융위 대응요령 '침해확산 방지'
> 상태: **완료** — 조사 단계에서는 코드를 고치지 않았다. **12-14 사용자 결정:** S4-002 조치(v2.7.15 운영 반영) · S4-001 수용(제작자 의도) · S4-003 수용(사용자 의도) · S4-004 해당 없음(개발 환경 한정 — 사내망은 `/opt` 755)

## 1. 수행한 범위와 방법

| 계획 항목 | 한 것 | 하지 못한 것과 이유 |
|---|---|---|
| 1 프로세스 실행 추적표 | `ProcessBuilder`·`Runtime.exec` 를 전수 검색해 7곳(S1 표의 8행 중 `RemoteDumpService` 두 행은 같은 실행기)을 표로 만들었다(2절 끝) | — |
| 2 원격 셸 재해석 | ssh 원격 명령 7종·scp 원격 경로·로컬 셸 층의 인용을 다시 추적했다. S1-001 조치 뒤 회귀는 없다. **원격 셸이 아니라 원격 프로그램(tar)의 인자 해석**에서 새 결함을 찾았다(S4-002) | 원격 계정의 로그인 셸이 sh 계열이라고 가정했다(csh 계열이면 인용 규칙이 다르다) |
| 3 gdb (H8) | 스크래치에서 앱과 같은 인자로 gdb 를 띄워 자동 로드 5가지 경로를 재현했다. `-ex` 문자열 안 줄바꿈도 시험했다 | — |
| 4 MAT·파서 | MAT 실행 인자, 단독 쿼리 인자 출처, `MemoryAnalyzer.ini` 쓰기 검사를 추적했다 | MAT 1.16.1 의 알려진 취약점 대조는 S9 로 넘긴다 |
| 5 SSH 신뢰 (H4) | 공통 옵션, 로컬 실행 계정·키 파일 권한, known_hosts, 시스템 ssh_config 를 실측했다. **운영 DB 를 읽기 전용으로 조회해 등록 서버 3대의 원격 계정을 확인했다** | 원격 계정의 sudo 권한은 원격에 접속하지 않아 모른다(S0 결정 6) |
| 6 권한 모델 | 원격 기능별 호출 가능 역할을 `SecurityConfig` 로 판정했다(3.2) | 서버 관리 권한 자체는 S1-006 정책 답을 기다린다 |
| 7 셸 경유 (H7) | 셸 문자열 실행 3곳과 대체 API 를 정리했다(S4-010) | — |
| 8 프로세스 자원 | 시간 제한·출력 읽기·취소·종료 정리를 추적하고, 고아 프로세스가 남는지 로컬에서 재현했다(S4-006) | 출력 무제한 버퍼링은 S7 로 넘긴다 |
| 9 침해 확산 (H18) | 앱이 장악됐을 때 닿는 곳을 표로 만들었다(5절). `SHOW GRANTS` 를 읽었다 | — |

**운영에 보낸 것:** 앱 요청은 보내지 않았다. 운영 MariaDB 에 **읽기 전용 조회**만 했다 — 2026-12-14 13:47~13:52 KST, 출발지 이 서버(192.168.56.4), 계정 `heap_user`. `SHOW GRANTS`·`SHOW DATABASES`·`target_servers`(호스트명 제외)·`dump_transfer_log` 집계. 비밀번호는 출력하지 않았다.

**원격 서버에는 접속하지 않았다(S0 결정 6).** S4-001·S4-002 는 실제 원격 대상 대신 다음으로 증명했다.
- 원격 명령 문자열은 **실제 앱 클래스**(`target/classes`)로 만들었다.
- 그 문자열을 원격 셸 대신 로컬 스크래치 디렉터리에서 실행했다.
- 전송 경로 검사는 닫힌 로컬 포트(`127.0.0.1:1`)를 대상으로 시험했다.

스크래치 프로그램은 저장소에 넣지 않았다(이 세션 scratchpad `s4/`).

## 2. 요약

| 등급 | 건수 | 발견 |
|---|---:|---|
| **상** | **2** | **S4-001** `fileType=coreexec` 로 원격 경로 검사를 건너뛰어 USER 가 원격 서버의 아무 파일이나 가져온다 → **수용(제작자 의도)** · **S4-002** 원격 라이브러리 수집(tar)에 인자를 끼워 넣어 원격 파일을 지운다 — 조작한 코어 덤프 하나로 → **조치(v2.7.15)** |
| 중 | 2 | S4-003 원격 계정 root + 탐지 경로 `/tmp`(운영 등록값) → **수용(사용자 의도)** · S4-004 `/opt` 가 누구나 쓰기 가능(777) — 앱이 root 로 실행하는 MAT·RAG 스크립트·JAR 를 로컬 계정이 바꿔칠 수 있다 → **해당 없음(개발 환경, 사내망 755)** |
| 하 | 5 | S4-005 SSH 호스트 키 검증 끔(H4) · S4-006 시간 초과가 자식까지 닿지 않는다 — **힙 분석 30분 제한은 아예 동작하지 않는다** · S4-007 gdb 자동 로드를 명시적으로 끄지 않는다(H8) · S4-008 SSH 로컬 실행 계정 값 검사 없음 · S4-009 자식 프로세스가 앱의 비밀 환경변수를 물려받는다 |
| 정보 | 1 | S4-010 셸 문자열 실행(H7) — 입력은 모두 검증·인용됨, 점검 도구 지적 대비 |
| 양호 | 4절 | MAT·gdb 인자 배열, gdb `-ex` 줄바꿈, 자동 로드 기본 차단(실측), 원격 명령 인용(S1-001 회귀 없음), RAG 색인, 전송 SSE CSRF 등 |

**가설 판정:** H3 확인(이 호스트 — 영향은 S4-002·004·007·009, 사용자 결정으로 등급 산정에서 root 실행 자체는 제외) · **H4 확인 — 하(S4-005)** · **H7 확인 — 정보(S4-010)**, 셸 주입은 S1-001 조치 뒤 남은 것이 없다. 인자 주입은 S4-002 · **H8 반증(현재 설정)** — 기본 safe-path 가 막는 것을 실측, 심층 방어 부재는 하(S4-007) · **H18 확인** — 원격 서버 1대는 root 로 들어간다(5절, S4-003).

**두 '상'이 겹치는 곳:** 등록 서버 id 4 는 원격 계정이 `root` 이고 12-11 연결 시험이 성공했다. 그래서 S4-001 은 그 서버의 `/etc/shadow` 를 읽고, S4-002 는 그 서버의 아무 파일이나 지운다. S4-001 은 로그인한 USER 면 바로 된다. S4-002 는 USER 가 '출처 서버' 조건을 만들어야 한다(세 가지 길이 있다).

### 프로세스 실행 추적표 (계획 항목 1)

| # | 지점 | 실행 | 셸 경유 | 공격자가 닿는 인자 | 검증 | 실행 계정 | 시간 제한 · 정리 |
|---|---|---|---|---|---|---|---|
| 1 | `HeapDumpAnalyzerService.java:3245` `runMatCliWithProgress` | `sh /opt/mat/ParseHeapDump.sh <덤프> …` | 스크립트 해석기(인자는 `"$@"`) | 업로드 덤프 내용·파일명 | 파일명 검증, 경로는 `/` 로 시작하는 절대경로라 옵션으로 읽히지 않는다 | root | 30분 · 시간 초과 때 `sh` 만 종료(S4-006) · 취소는 트리 종료 |
| 2 | 같은 파일 `:3439` `runMatSingleQuery` | 같음 | 같음 | 쿼리 인자(클래스명·객체 주소) | 클래스명 `[\w.$\[\]]+`, 주소 `0x[0-9a-fA-F]+`, 나머지는 상수 | root | 30~120초 · 1번과 같음 |
| 3 | `CoreDumpAnalyzerService.java:660` `runGdb` | `gdb --batch --nx -iex … -ex … <exec> <core>` | 아니오(인자 배열) | 업로드 코어·실행 파일·sysroot 번들 내용, 파일명 | 파일명 `/`·`..`·NUL 금지. `-ex` 안 줄바꿈은 명령으로 실행되지 않는다(실측) | root | 10분(`coredump.timeout.minutes`) · gdb 단독이라 종료됨 |
| 4 | `RemoteDumpService.java:1574` `executeCommand` · `:1311` `executeCommandWithProgress` | `runuser -l sscuser -c "<ssh/scp 문자열>"`, 로컬 계정이 비었거나 같으면 `bash -c` | **예** | 서버 등록값, 원격 경로, 원격이 돌려준 파일명, **코어 gdb 출력에서 온 라이브러리 경로**(S4-002) | host·user·port 허용 문자(S1-001), 원격 명령 작은따옴표, 원격 경로 금지 문자·이스케이프 | 로컬 sscuser → 원격은 등록 계정(jeus·sscuser·**root**) | 30초·90초·600초 · 시간 초과 때 `runuser` 만 종료(S4-006) |
| 5 | `RagIndexRunner.java:191` | `/opt/chroma/app/run-index.sh <대상>` | 스크립트 | 색인 대상(ADMIN) | 허용 목록 | root | 15분 · 트리 종료 |
| 6 | `ServerController.java:846` `getLocalPubkey` | `bash -c "echo ~<user.name>"` | **예** | 없음(JVM 시스템 속성) | `^[a-zA-Z0-9_-]+$` | root | 5초 |
| 7 | `HeapDumpConfig.java:545` `validateGdbCli` | `which <gdb.cli.path>` | 아니오 | 없음(properties, 기동 시) | — | root | 기동 시 1회 |

실행 파일 경로(`mat.cli.path`·`gdb.cli.path`·`rag.index.script`)는 모두 `application.properties` 에서만 온다. 실행 중에 바꾸는 API 는 없다. gdb 는 기동 때 `PATH` 로 `/usr/bin/gdb` 를 찾아 절대경로로 고정한다.

## 3. 발견 사항

### S4-001 [상] `fileType=coreexec` 로 원격 경로 검사를 건너뛰어 USER 가 원격 서버의 아무 파일이나 가져온다
- 기준: 행안부 1-3 경로 조작 · 2-2 부적절한 인가 · OWASP A01 · 금융위 대응요령(침해 확산)
- 위치: `service/RemoteDumpService.java:870~873` `transferFile`
  ```java
  validateRemotePath(remoteFilePath);
  if (!"coreexec".equals(fileType) && !isUnderConfiguredPaths(server, remoteFilePath, fileType)) { throw … }
  ```
  - 입구 1: `controller/ServerController.java:307` `POST /api/servers/{id}/transfer` — 본문의 `fileType` 을 그대로 넘긴다. **짝지을 코어를 확인하지 않는다.**
  - 입구 2: 같은 파일 `:338` `GET /api/servers/{id}/transfer/stream?fileType=coreexec&pairCore=…` — `pairCore` 가 이 서버에서 받은 코어인지만 본다. `remotePath` 가 그 코어의 실행 파일인지는 보지 않는다.
- 내용:
  - 원격 경로 검사는 "서버에 등록된 탐지 경로 아래"인지 본다. 그런데 코어 실행 파일(`coreexec`)은 탐지 경로 밖에 있는 것이 정상이라 검사에서 뺐다.
  - 이 종류는 요청 본문에서 고를 수 있다. 그래서 `fileType` 만 `coreexec` 로 바꾸면 **원격 서버의 아무 절대경로나** 가져온다.
  - 남는 검사는 `validateRemotePath`(셸 메타문자·`..` 금지)뿐이다. `/etc/shadow`·`/home/jeus/.ssh/id_rsa`·WAS 설정 파일 같은 평범한 경로는 통과한다.
  - 받은 파일은 코어 덤프 폴더에 원격 파일 이름 그대로 저장된다. **`GET /api/core-dump/download/{이름}` 으로 USER 가 내려받는다.**
- 근거:
  - **확인(로컬 재현, 원격 미실행).** 실제 `RemoteDumpService` 를 목(mock) 저장소로 만들고, 대상을 닫힌 로컬 포트 `127.0.0.1:1` 로 두었다. 이 상태에서 `transferFile(server, "/etc/shadow", type)` 을 불렀다.
    - `heap`·`core`·`gclog` → `원격 경로가 서버에 설정된 덤프 경로 밖입니다` 로 거부
    - **`coreexec` → scp 실행**(`ssh: connect to host 127.0.0.1 port 1: Connection refused` 로 실패) — 경로 검사를 지나 scp 까지 갔다
  - 운영 DB(읽기 전용): 서버 id 4 는 원격 계정 `root`, 12-11 연결 시험 `OK`, 전송 성공 7건.
- 같은 결과를 내는 두 번째 길(정책): USER 는 서버의 탐지 경로도 바꿀 수 있다(`PUT /api/servers/{id}`). 탐지 경로를 `/` 로 바꾸면 모든 경로가 "아래"가 된다. 이것은 서버 관리 권한 정책(S1-006)에 달렸다. 반면 `coreexec` 우회는 **정책과 무관한 코드 결함**이다.
- 전제 조건·영향:
  - 로그인한 USER 면 된다. 서버 등록이 하나라도 있어야 한다(운영 3건).
  - 원격 계정이 읽을 수 있는 모든 파일이 나간다 — id 4 는 root 라 **그 서버의 모든 파일**이다.
  - 가져온 SSH 개인키·WAS 설정의 DB 비밀번호로 다른 서버까지 번진다(H18, 2절 보정 3 — 한 단계 올려 '상' 유지).
- 점검 도구 지적 가능성: 중간(경로 조작 규칙이 분기 하나를 놓친 형태라 도구는 놓칠 수 있다. 모의해킹에서는 쉽게 나온다)
- 조치 방향(안):
  1. `coreexec` 는 요청이 고르는 종류가 아니라 서버가 정하는 종류로 바꾼다. 짝지을 코어의 스캔 결과(`file` 출력의 `execfn`)와 경로가 **같을 때만** 허용한다.
  2. POST 전송에서는 `coreexec` 를 받지 않는다.
  3. 원격 경로를 실제 경로로 확인한다. 원격에서 `realpath` 로 바꾼 뒤 탐지 경로 아래인지 다시 본다(S4-003 의 링크 바꿔치기도 막힌다).
- 관련 가설: H18 · S1-006
- 상태: **수용 (12-14 사용자 결정 — 제작자 의도).** `coreexec` 는 코어 분석에 맞는 실행 파일을 원격 서버 어디서든 가져오려고 경로 검사를 일부러 건너뛴 기능이다. 코드는 바꾸지 않는다.

### S4-002 [상] 원격 라이브러리 수집(tar)에 인자를 끼워 넣어 원격 파일을 지운다 — 조작한 코어 덤프 하나로
- 기준: 행안부 1-5 운영체제 명령어 삽입(인자 주입, CWE-88) · 1-6 위험한 형식 파일 업로드 · 금융위 대응요령(침해 확산)
- 위치:
  - `service/CoreDumpSysrootService.java:47` `SAFE_REMOTE_PATH = ^/[A-Za-z0-9._+/-]+$`, `:162` `addIfSafe`
  - `service/RemoteDumpService.java:1132~1139` `fetchRemoteLibBundle` — `tar -czhf - --ignore-failed-read -C / '<경로에서 앞 / 뺀 것>' …`
  - 입구: `controller/CoreDumpApiController.java:454` `POST /api/core-dump/{f}/collect-libs`(USER)
- 내용:
  - '라이브러리 수집'은 코어 분석 결과의 공유 라이브러리 경로를 모아 원격 서버에서 `tar` 로 묶어 받는다.
  - 이 경로는 **gdb 가 코어 파일에서 읽은 문자열**이다(코드 주석도 "신뢰 불가 입력"이라고 적었다). 허용 문자 검사는 셸 메타문자만 막는다. **`-` 로 시작하는 경로 조각은 막지 않는다.**
  - 앞의 `/` 를 떼고 넘기므로 `/--remove-files` 는 tar 에게 `--remove-files` **옵션**이 된다. 작은따옴표는 셸 해석만 막고 tar 의 옵션 해석은 막지 못한다. GNU tar 는 파일 이름 뒤에 온 옵션도 받는다.
  - `--remove-files` 는 "묶은 파일을 원본에서 지운다"는 뜻이다. 같은 목록의 다른 경로도 공격자가 정한다. 그래서 **원격 계정이 지울 수 있는 아무 파일이나 지운다.** 비슷하게 `-g<파일>`(증분 기록 파일 쓰기)로 원격 파일을 덮어쓸 수도 있다(시험 안 함).
  - `-h` 가 링크를 따라가므로 목록에 넣은 아무 원격 파일이나 분석 서버로 복사된다. 다만 복사본을 USER 가 다시 읽는 길은 C 계열 확장자만 여는 소스 보기뿐이라 좁다. 파일을 빼내는 데는 S4-001 이 더 쉽다.
- 근거 — **확인(조작 코어 → gdb 출력 → 앱 클래스 → tar 실측, 원격 미실행)**:
  1. 스크래치에서 `/dev/shm/x12.so` 를 dlopen 한 프로세스의 코어를 떴다. 코어 안의 그 문자열 7곳을 같은 길이의 `/--remove-files` 로 바꿨다.
  2. 이 코어로 gdb 를 돌리자 `info sharedlibrary` 가 `No  /--remove-files` 를 냈다. 앱 파서 정규식(`CoreDumpAnalyzerService.java:809` `^\s+(No)\s+(/\S+)\s*$`)에 그대로 맞는다.
  3. 실제 `CoreDumpSysrootService.listRequiredLibraryPaths` 는 이 경로를 수집 목록에 넣었다. 실제 `RemoteDumpService.buildSshCommandString` 이 만든 명령은 아래와 같다.
     `ssh … root@10.0.0.1 'tar -czhf - --ignore-failed-read -C / '\''--remove-files'\'' '\''home/jeus/app/lib/libjvm.so'\'' …'`
  4. 원격 셸이 받을 명령을 `-C <스크래치 루트>` 로만 바꿔 로컬 GNU tar 1.30 으로 실행했다. 번들에 두 파일이 담겼고 **원본 두 파일은 지워졌다**(exit 0).
- 전제 조건 — 로그인한 USER 이고, 분석한 코어에 '출처 서버'가 잡히면 된다. 출처는 `findOriginServer`(`CoreDumpSysrootService.java:121`)가 정한다. 같은 이름의 전송 성공 기록이 있고 크기가 같으면 그 서버다. **파일 종류는 보지 않는다.** USER 가 이 조건을 만드는 길은 셋이다.
  - **업로드 덮어쓰기:** 코어 업로드는 같은 이름 파일을 경고 로그만 남기고 덮어쓴다(`CoreDumpApiController.java:83~87`). 전송 기록의 이름·크기는 `GET /api/servers/transfers` 로 보인다. 조작 코어를 그 크기로 채워(뒤에 0 바이트를 붙여도 gdb 는 읽는다) 같은 이름으로 올리면 된다.
  - **서버 등록값 변경:** USER 는 서버를 등록하고, 자기가 띄운 호스트에서 조작 코어를 받은 뒤, 그 서버의 host 를 실제 대상으로 바꿀 수 있다(S1-006).
  - **원격 쪽:** 원격 서버의 코어 폴더에 쓸 수 있는 원격 사용자가 조작 코어를 두고, 분석 담당자가 받아 '라이브러리 수집'을 누르는 경우도 있다.
- 영향:
  - id 4 처럼 원격 계정이 root 면 **원격 서버의 시스템 파일을 지워 서버를 멈출 수 있다.** WAS 계정이면 WAS 의 애플리케이션 파일을 지울 수 있다.
  - 다른 서버의 가용성·무결성을 해친다(2절 보정 3).
- 점검 도구 지적 가능성: 낮음(인용은 돼 있어 셸 주입 규칙에 걸리지 않는다). 모의해킹·AI 에이전트형 점검에서는 나올 수 있다.
- 조치 방향(안):
  1. tar 파일 목록 앞에 `--` 를 넣는다. 또는 각 경로를 `./` 로 시작하게 넘긴다.
  2. 허용 문자 검사에서 `-` 로 시작하는 경로 조각을 거부한다(`/-`, `/x/-y`).
  3. 수집 대상은 라이브러리 이름 형태(`.so`·`ld-`)로 제한한다. 지금은 메모리 매핑에만 이 조건이 있고 `info sharedlibrary` 경로에는 없다.
  4. 출처 서버 판정에 파일 종류(`core`)를 넣는다. 업로드한 코어는 출처 서버를 갖지 않게 한다. 업로드는 같은 이름을 덮어쓰지 않게 한다. 전송 기록에 받을 때의 host·계정을 남기고, 수집 시점의 서버 값과 다르면 거부한다(교차 검토 — 서버 ID 는 그대로 두고 host 만 바꾸는 길을 막는다).
  5. 회귀 테스트: `CoreDumpSysrootWarningTest#unsafeAndSpecialPathsExcluded` 에 옵션형 경로를 더하고, 생성된 원격 명령에 `--` 가 있는지 고정한다.
- 관련 가설: H7(셸 밖 인자 해석) · H18
- 상태: **조치 (12-14, v2.7.15 운영 반영)** — 조치 방향 1·2·3·5 를 적용했다.
  - `RemoteDumpService.libBundleTarCommand`(새로 분리): 파일 목록 앞에 `--` 를 넣고, `/-`·제어문자·따옴표·상대경로를 거부한다. `fetchRemoteLibBundle` 은 이 함수로 명령을 만든다.
  - `CoreDumpSysrootService.addIfSafe`: `/-` 를 거부하고 라이브러리 이름(파일 이름에 `.so` 가 있거나 `ld-` 로 시작)만 수집한다. 메모리 매핑 쪽 거름도 같은 판정(`isLibraryName`)을 쓴다.
  - 회귀 테스트 4건: 명령 모양, 거부 목록, **실제 GNU tar 로 `--` 뒤 `'--remove-files'` 가 파일 이름으로만 처리돼 원본이 남는 것 + 대조군(종전 모양은 원본을 지움)**, 옵션형·비라이브러리 경로 수집 제외.
  - 조치 방향 4(출처 서버 판정 강화)는 하지 않았다. 남는 영향은 '라이브러리 이름 형태의 원격 파일을 읽어 오는 것'뿐이고, 이는 기능 자체의 동작이다. 누가 어느 서버에 수집을 걸 수 있는지는 S1-006 정책과 같은 문제다.
  - 문서: BACKEND_NOTES.md **함정 109**, CLAUDE.md '어디서든 지킬 규칙'.

### S4-003 [중] 원격 계정 root + 탐지 경로 `/tmp` (운영 등록값)
- 기준: 행안부 2-3 중요한 자원에 대한 잘못된 권한 설정 · 금융위 대응요령(최소 권한·침해 확산 방지)
- 위치: 운영 DB `target_servers` id 4 — `ssh_user=root`, 힙·GC 로그 탐지 경로 `/tmp`, 코어 경로 `/var/crash/corefile`(12-14 읽기 전용 조회)
- 내용:
  - 분석 서버의 `sscuser` 키 하나로 원격 서버에 **root 로** 들어간다. 원격에서 하는 일은 `find`·`file`·`stat`·`tar -c`·`ps`·`/proc` 읽기·scp 송신뿐이다. 모두 읽기 권한이면 되는 일이다.
  - 탐지 경로 `/tmp` 는 그 서버의 모든 사용자가 쓸 수 있다. 원격 서버의 일반 사용자가 할 수 있는 일은 다음과 같다.
    - `/tmp/a.hprof` 를 일반 파일로 두어 스캔 목록에 나오게 한다. 분석 담당자가 '전송'을 누르기 전에 그것을 `/etc/shadow` 로 가는 심볼릭 링크로 바꾼다. 원격 root 의 scp 가 링크를 따라가 **root 만 읽는 파일이 분석 서버로 넘어온다.** 그 파일은 모든 USER 가 내려받는다.
    - 파일 이름에 줄바꿈을 넣으면 `find -printf` 출력에 가짜 줄을 만들 수 있다. 링크 경로를 바로 목록에 올릴 수도 있다(`RemoteDumpService.java:1753` 줄 단위 파싱).
    - 조작한 덤프를 두면 분석 서버의 MAT·gdb 가 root 로 파싱한다.
  - 앱이 장악되면 그대로 원격 서버의 root 가 된다(5절).
- 근거: 운영 DB 읽기 전용 조회. 원격 서버에는 접속하지 않았다. scp(OpenSSH 8.0 의 SCP 프로토콜)는 원격 원본이 링크면 대상 파일을 보낸다 — 프로토콜 동작이다.
- 점검 도구 지적 가능성: 낮음(코드가 아니라 운영 등록값). 진단원이 서버 목록을 보면 지적한다.
- 조치 방향(안):
  1. 원격 계정을 덤프 폴더만 읽는 전용 계정으로 바꾼다(운영 조치 — 원격 서버 관리자와 협의).
  2. 탐지 경로에 모든 사용자가 쓰는 폴더(`/tmp` 등)를 쓰지 않게 안내한다. 등록 화면에서 경고한다.
  3. 코드 쪽: 전송 직전 원격에서 `find <경로> -maxdepth 0 -type f`(링크 아님)와 `realpath` 를 확인한다. S4-001 조치 3과 같다.
  4. 줄바꿈 든 파일 이름은 `find -print0` 로 받거나 버린다.
- 관련 가설: H18 · H3
- 상태: **수용 (12-14 사용자 결정 — 사용자 의도).** 원격 계정과 탐지 경로는 그대로 둔다.

### S4-004 [중] `/opt` 가 누구나 쓰기 가능(777, 스티키 비트 없음) — 로컬 계정이 root 실행 파일을 바꿔칠 수 있다
- 기준: 행안부 2-3 중요한 자원에 대한 잘못된 권한 설정 · 1-5(실행 파일 무결성)
- 위치: 이 호스트 `/opt` — `drwxrwxrwx root:root`(12-14 실측)
- 내용:
  - 스티키 비트가 없는 777 폴더에서는 **누구나 그 안의 항목 이름을 바꾸거나 지울 수 있다.** 항목의 주인이 root 여도 그렇다.
  - 그 아래에 앱이 root 로 실행하는 것이 모여 있다.
    - `/opt/mat/ParseHeapDump.sh` — 힙 분석마다 실행(추적표 1·2)
    - `/opt/chroma/app/run-index.sh` — RAG 색인(추적표 5)
    - `/opt/genspark/webapp_dump/target/heap-analyzer-*.jar` — `restart.sh` 가 root 로 띄운다
    - 그 밖에 `/opt/heapdumps`(분석 데이터)
  - 로컬 계정은 예를 들어 `mv /opt/mat /opt/mat.old` 뒤 자기 `/opt/mat/ParseHeapDump.sh` 를 만들 수 있다. 다음 힙 분석 때 그 스크립트가 **root 로 실행된다.**
- 근거: `stat` 실측. 이 호스트에 로그인할 수 있는 일반 계정(uid ≥ 1000, 로그인 셸)은 5개다. 바꿔치기는 시험하지 않았다(운영 파일).
- 전제 조건·영향: 분석 서버의 로컬 계정이 있어야 한다. 그러면 root 를 얻는다. 사내망 서버의 `/opt` 권한은 확인하지 않았다.
- 점검 도구 지적 가능성: 높음(서버 취약점 점검의 '주요 디렉터리 권한' 항목)
- 조치 방향(안): `/opt` 를 `755`(최소한 `1777`)로 되돌린다. 777 로 둔 이유(설치 파일 반입 등)가 있는지 먼저 확인한다. S6 에서 앱 관련 경로 권한을 전수 점검한다.
- 관련 가설: H3 · H18
- 상태: **해당 없음 (12-14 사용자 결정).** 이 호스트는 개발 환경이고, 사내망 운영은 `/opt` 가 755 다.

### S4-005 [하] SSH 호스트 키 검증 끔 (H4)
- 기준: 행안부 2-11 부적절한 인증서 유효성 검증 · 계획 8절 'AI 작성 코드 약점 패턴'
- 위치: `service/RemoteDumpService.java:1460~1461` `SSH_COMMON_OPTS = " -o StrictHostKeyChecking=no …"` — ssh·scp 모든 호출
- 내용:
  - 처음 보는 호스트 키를 묻지 않고 받는다. 키가 바뀌어도 접속을 이어간다.
  - OpenSSH 는 키가 바뀌면 비밀번호 인증만 끈다. 공개키 인증은 계속한다.
  - 그래서 DNS·ARP 위장으로 대상 자리에 선 호스트가 할 수 있는 일은 다음과 같다.
    - 스캔 결과와 '덤프'를 마음대로 돌려준다 → 조작한 파일이 분석 서버의 gdb·MAT 에 root 로 들어간다(S4-007).
    - 요청 경로를 엿본다.
  - 공개키 서명은 세션에 묶여 실제 서버로 중계할 수 없다. 그래서 위장 호스트가 진짜 서버의 덤프를 읽지는 못한다.
- 근거: 코드 확인. `sscuser` 의 known_hosts 6줄(평문 IP). 시스템 `ssh_config` 에 관련 설정 없음.
- 점검 도구 지적 가능성: 높음
- 조치 방향(안):
  - `StrictHostKeyChecking=yes` + 앱 전용 `UserKnownHostsFile` 로 바꾼다.
  - 서버 등록 때 키를 받아 지문을 화면에 보여 주고 관리자가 확정하게 한다. 최소한 `accept-new`(처음만 받고 바뀌면 거부)로 바꾼다.
- 관련 가설: H4
- 상태: 미조치

### S4-006 [하·**조치됨** 2026-12-18] 시간 초과가 자식까지 닿지 않는다 — 힙 분석 30분 제한은 아예 동작하지 않는다
- 기준: 행안부 5-2 부적절한 자원 해제 · 가용성
- 위치:
  - `RemoteDumpService.java:1604~1607`·`:1354~1358` — 시간 초과 때 `process.destroyForcibly()` 를 부른다. 그런데 이 프로세스는 `runuser` 다.
  - `HeapDumpAnalyzerService.java:3361~3362`(분석) — `waitFor(30분)` 바로 다음에 **시간 제한 없는 `readerThread.join()`** 을 부른다(교차 검토가 찾고 코드로 확인).
  - 같은 파일 `:3363~3366`(분석)·`:3478~3481`(단독 쿼리) — `sh` 만 강제 종료한다. 이어지는 `finally` 의 트리 종료(`:3402`·`:3492`)는 효과가 없다.
- 내용:
  - `runuser -l` 은 자식을 띄우고 기다린다. 부모만 죽이면 ssh·scp·tar 가 init 아래로 옮겨 계속 돈다. 10분 제한을 넘긴 scp 는 앱이 임시 파일을 지운 뒤에도 끝까지 받는다(지운 파일에 계속 써서 디스크가 보이지 않게 찬다).
  - **힙 분석의 30분 제한은 동작하지 않는다.** 출력 리더는 MAT 가 표준 출력을 닫을 때(=끝날 때)까지 읽는다. 그래서 30분이 지나도 `join()` 에서 멈춰 아래의 강제 종료 줄에 가지 못한다. MAT 가 스스로 끝나거나 사용자가 취소해야 풀린다. 그동안 MAT 슬롯을 계속 쥐고 있어 뒤의 분석이 줄을 선다. 취소 경로(`killMatProcessTree`)는 동작한다.
  - 단독 쿼리(`join(1000)`)와 원격 실행은 시간 초과까지는 간다. 그런데 아래처럼 직접 자식만 죽인다.
  - MAT 도 같다. `ParseHeapDump.sh` 는 MAT 를 exec 하지 않고 자식으로 띄운다. `sh` 가 죽는 순간 MAT 본체는 고아가 된다. `finally` 시점에는 `isAlive=true`·`descendants=0` 이라 트리 종료가 아무것도 못 죽인다.
  - 앱 슬롯은 풀리는데 MAT(`-Xmx2048m`)는 계속 돈다. 그래서 큰 덤프나 조작한 덤프로 시간 초과를 반복하면 메모리가 쌓인다.
  - 취소 경로는 `killMatProcessTree` 로 먼저 자식을 죽여 문제가 없다.
  - 앱을 재기동해도 자식은 남는다. `restart.sh` 는 JAR 이름으로만 찾는다.
  - 원격 쪽 고아 ssh 는 `ServerAliveInterval` 이 없어 연결이 멈추면 끝없이 남을 수 있다. `executeCommand` 의 출력 리더는 데몬 스레드가 아니라서 고아가 파이프를 쥐고 있는 동안 스레드도 남는다(교차 검토).
- 근거 — **확인(로컬 재현)**:
  - `runuser -l sscuser -c 'sleep 177'` 의 `runuser` 를 SIGKILL 하자 `sleep` 이 PPID 1 로 남았다.
  - 같은 구조의 Java 프로그램(`sh` 스크립트가 `sleep` 을 자식으로 띄움 → 1초 시간 초과 → `destroyForcibly`)에서 `finally` 시점 `isAlive=true descendants=0` 이었고 `sleep` 이 남았다.
  - 시험 프로세스는 PID 로 정리했다.
- 조치 방향(안):
  - 힙 분석은 `join()` 에 시간 제한을 두거나 순서를 바꾼다(시간 초과면 먼저 트리를 죽이고 그다음 리더를 기다린다).
  - 시간 초과 경로도 `destroyForcibly` 전에 `descendants()` 를 먼저 모아 죽인다. RAG 의 `killTree`·MAT 취소와 같은 방식이다. `ParseHeapDump.sh` 에 `exec` 를 넣는 방법도 있다(MAT 배포물 수정).
  - ssh·scp 에 `-o ServerAliveInterval=15 -o ServerAliveCountMax=4` 를 더한다. 리더 스레드를 데몬으로 둔다.
  - 원격 실행은 `runuser -u <계정> -- ssh …` 로 바꾼다. 그러면 셸·중간 프로세스가 없다(S4-010).
  - `@PreDestroy` 에서 살아 있는 자식 트리를 정리한다.
- 상태: **조치됨(2026-12-18, 사용자 지시)** — 8절. `runuser -u … --` 전환(S4-010)과 MAT 배포물 `exec` 수정은 하지 않았다

### S4-007 [하] gdb 자동 로드를 명시적으로 끄지 않는다 (H8)
- 기준: 행안부 1-6 · 1-5 · 심층 방어
- 위치: `CoreDumpAnalyzerService.java:719` `buildGdbCommand` — `--batch --nx` 만 준다
- 내용:
  - gdb 는 실행 파일·라이브러리 옆의 `*-gdb.py`·`*-gdb.gdb`, ELF 의 `.debug_gdb_scripts` 섹션을 **자동 실행**하는 기능이 있다. 막아 주는 것은 배포판 기본값 `auto-load safe-path = $debugdir:$datadir/auto-load`(`/usr/lib/debug:/usr/share/gdb/auto-load`) 하나다.
  - 업로드 sysroot 번들(USER)과 업로드 실행 파일이 바로 이 스크립트를 담을 수 있다. 그래서 gdb 를 다른 빌드로 바꾸거나 기본값이 바뀌면 **업로드 파일 하나로 root 코드 실행**이 된다.
  - `--nx` 는 `.gdbinit` 3종만 막는다. 자동 로드는 막지 않는다.
- 근거 — **실측(스크래치, 앱과 같은 인자)**:
  - 실행 파일 옆 `-gdb.py`, ELF 내장 인라인 스크립트, sysroot 의 `libc.so.6-gdb.py`·`libpthread.so.0-gdb.gdb`, sysroot 의 가짜 `libthread_db.so.1` 을 넣었다.
  - 기본값에서는 다섯 가지 모두 **거부**(`auto-loading has been declined`)됐다. `libthread_db` 는 호스트 것을 썼다.
  - 대조군(`set auto-load safe-path /`)에서는 스크립트 4종이 **실행**됐다 → 시험 방법이 맞다.
  - 이 호스트의 gdb 는 `8.2-20.1.el8_10`(CVE-2026-13732 수정판, S9-0-003).
- 조치 방향(안):
  - 파일을 읽기 전에 `-iex "set auto-load python-scripts off"`·`gdb-scripts off`·`guile-scripts off`·`local-gdbinit off`·`-iex "set auto-load safe-path /nonexistent"` 를 넣는다.
  - `libthread-db` 는 스레드 표시에 쓰이므로 search-path 를 `$sdir`(시스템)로만 둔다.
  - 근본 대책은 gdb 를 root 가 아닌 전용 계정·격리 환경에서 돌리는 것이다(H3 — 사내망은 별도 계정).
- 관련 가설: H8(현재 설정 반증) · S9-0-003
- 상태: 미조치

### S4-008 [하] SSH 로컬 실행 계정(`sshLocalUser`) 값 검사 없음
- 기준: 행안부 1-5(인자 주입) · ADMIN 전제
- 위치: `RemoteDumpService.java:133` `setSshLocalUser`·`:206` `applyFromSettings`(trim 만), `:1563` `wrapWithLocalUser` → `runuser -l <값> -c …`
- 내용:
  - 값이 `-` 로 시작하면 `runuser` 가 **옵션으로 읽는다.** 그러면 계정 인자가 없어져 root 로 실행된다.
  - 예: `--shell=<경로>` → 그 파일을 셸로 삼아 root 로 실행한다. 실행 권한이 있는 파일이 분석 서버에 있으면 ADMIN 이 앱 화면에서 OS root 명령 실행을 얻는다.
  - 빈 값이나 앱 계정과 같은 값이면 `bash -c` 로 root 가 된다. 이것은 의도된 동작이다.
- 근거: 로컬 실측 — `runuser -l '--shell=/bin/sh' -c 'id -un'` → `root`. 실행 권한 있는 파일을 만드는 경로는 확인하지 않았다(scp 의 권한 보존 여부 미확인).
- 조치 방향(안): 리눅스 계정명 정규식(`[a-z_][a-z0-9_-]{0,31}`)과 `getent passwd` 존재 확인. settings.json 복원도 같은 검사를 거친다. `runuser -u <계정> --` 형태면 옵션 해석 여지가 줄어든다.
- 상태: 미조치

### S4-009 [하] 자식 프로세스가 앱의 비밀 환경변수를 물려받는다
- 기준: 행안부 2-5 · 최소 권한 · 금융위 대응요령(침해 확산)
- 위치: `ProcessBuilder` 7곳 모두 환경을 정리하지 않는다. gdb 는 `LANG`·`LC_ALL` 만 바꾼다.
- 내용:
  - 운영 프로세스 환경에 다음이 있다(**이름만** 확인, 값은 보지 않았다).
    - `HEAP_ANALYZER_ENCRYPTION_KEY`(앱 암호화 키). 키를 바꾼 직후에는 `env.sh` 가 `HEAP_ANALYZER_ENCRYPTION_KEY_OLD` 도 넘긴다(지금은 없음)
    - 앱을 재기동한 운영자 셸에서 넘어온 `OPENAI_API_KEY`·`CLAUDE_CODE_MESSAGING_TOKEN`
  - 이 값들은 **업로드 파일을 파싱하는 gdb·MAT**, `bash -c` 로 도는 ssh 에 그대로 전달된다. `runuser -l` 은 환경을 초기화하므로 sscuser 쪽 ssh 에는 가지 않는다. ssh 는 `SendEnv` 로 로케일만 보낸다.
  - RAG 색인 스크립트는 `heap_dec.sh` 로 DB 비밀번호를 풀려고 이 키가 필요하다. 그래서 일괄 제거는 안 된다.
- 근거: `/proc/<pid>/environ` 의 변수 이름 실측(값 미출력).
- 조치 방향(안):
  - gdb·MAT·ssh 자식은 `pb.environment()` 에서 `HEAP_ANALYZER_ENCRYPTION_KEY` 등을 지운다.
  - `env.sh` 의 `start_app` 은 운영자 셸 환경을 넘기지 말고 필요한 변수만 넘긴다(`env -i` + 허용 목록) → S6.
- 상태: 미조치 → S6

### S4-010 [정보] 셸 문자열 실행 (H7) — 입력은 모두 검증·인용됨
- 기준: 행안부 1-5 — 점검 도구는 `ProcessBuilder("bash","-c", 문자열 연결)` 을 패턴으로 지적한다
- 위치·현황:
  - **원격 실행 전부** — `RemoteDumpService.wrapWithLocalUser`: `runuser -l U -c <문자열>` / `bash -c <문자열>`.
    - S1-001 조치로 host·user·port 허용 문자(저장·조립 두 번), 원격 명령 작은따옴표, 원격 경로 금지 문자 + 역슬래시 이스케이프, 로컬 경로 작은따옴표, scp 임시 폴더 허용 문자를 거친다.
    - 남은 셸 주입 경로는 찾지 못했다. 회귀 테스트는 `RemoteDumpCommandQuotingTest` 9건·`RemoteDumpPathGuardTest` 8건이다. 실제 bash 로 대조한다.
  - `ServerController.getLocalPubkey`: `bash -c "echo ~" + user.name`(정규식 검사).
    - 이 화면은 **앱 실행 계정(root)의 공개키**를 보여 준다. 실제 ssh 는 `sscuser` 의 키를 쓴다. 기능상 어긋나 있다(운영자가 잘못된 키를 원격에 등록할 수 있다).
- 대체 API(조치는 S11):
  - 원격: `runuser -u <계정> -- ssh <인자…>`(util-linux 2.32 지원, 셸 없음). 리다이렉트 `> 파일` 은 `ProcessBuilder.redirectOutput(File)` 로 바꾼다.
  - 공개키: `System.getProperty("user.home")`, 또는 `sshLocalUser` 의 홈은 `getent passwd`.
- 소명 근거(바꾸지 않는다면): 위 검증 목록과 테스트 이름. S4-002 처럼 **셸 밖 인자 해석**은 별도로 봐야 한다.
- 관련 가설: H7

## 4. 양호·해당 없음 (근거 포함)

| 항목 | 근거 |
|---|---|
| MAT 실행 인자 | 인자 배열. 덤프 경로는 `/` 로 시작하는 절대경로라 MAT 옵션으로 읽히지 않는다. 단독 쿼리 인자는 상수 + 검증된 클래스명(`[\w.$\[\]]+`)·주소(`0x[0-9a-fA-F]+`). `-Xmx`/`-Xms` 변경은 ADMIN + `\d+[mMgG]` — `MemoryAnalyzer.ini` 에 다른 JVM 옵션 줄을 넣을 수 없다 |
| 실행 파일 경로 | `mat.cli.path`·`gdb.cli.path`·`rag.index.script` 는 properties 전용이다. 실행 중 변경 API 가 없다. gdb 는 기동 때 `/usr/bin/gdb` 로 고정된다. 앱 `PATH` 의 디렉터리는 모두 root 소유 755(실측) |
| gdb 인자 | 인자 배열. 파일명은 `/`·`..`·NUL 금지. **`-ex` 문자열 안 줄바꿈은 gdb 가 명령으로 나누지 않는다** — `core-file …\nshell touch …`·`set sysroot …\nshell touch …` 로 실측, 표식 파일 생성 안 됨 |
| gdb 자동 로드 | 현재 기본 safe-path 로 5가지 경로 모두 거부(실측) — 심층 방어 부재만 S4-007 |
| 원격 명령 인용 | S1-001 조치 회귀 없음. 탐지 경로는 원격 sh 의 작은따옴표 안(`'` → `'\''`), JVM 설정 수집은 base64 로 실어 로컬 셸이 보지 않는다. 원격에서 상태를 바꾸는 명령(jmap·kill·sudo)은 쓰지 않는다 — 읽기 명령뿐이다(S4-002 제외) |
| 원격 경로 문자 검사 | `validateRemotePath` — 제어문자·셸 메타문자·`..`·1000자 초과 금지. scp 는 역슬래시 이스케이프(OpenSSH 8.0 파일명 대조 함정 대응) |
| 전송 SSE CSRF | `GET /api/servers/*/transfer/stream` 은 `STATE_CHANGING_GET_PATHS` 로 CSRF 보호(S1-003 조치 유지) |
| ssh 옵션 | `BatchMode=yes`(비밀번호 묻지 않음), 에이전트 전달 없음, `SendEnv` 는 로케일만 |
| 로컬 키 파일 | `/home/sscuser/.ssh` 700, `id_rsa` 600 · `/root/.ssh` 700 |
| 로컬 임시 파일 | scp 임시 파일 이름에 UUID, `/tmp` 스티키 비트. 라이브러리 번들 해제는 zip-slip·링크·크기·개수 가드(S3 에서 재확인) |
| RAG 색인 | ADMIN(`/api/settings/**` POST), 대상 허용 목록, 스크립트 경로 properties 전용, 시간 초과·취소 때 트리 종료 |
| `which` 기동 검사 | 인자 배열, properties 값, 기동 1회 |
| JVM 설정 수집 | 원격 `/proc/<pid>/cmdline`·`JAVA_TOOL_OPTIONS` 를 읽는다. 저장은 허용 목록 옵션만 한다(`Candidate.options`) — 명령줄의 다른 값(비밀번호 시스템 속성 등)은 개수만 남는다 |

## 5. 침해 확산 경로 (H18 · 계획 항목 9)

앱 프로세스(이 호스트는 root)가 장악됐다고 가정하고 닿는 곳이다. 금융위 대응요령 '침해확산 방지'의 근거 자료로 쓴다.

| 대상 | 닿는 방법 | 권한 범위 | 막는 것 · 비고 |
|---|---|---|---|
| 원격 서버 id 4 | `sscuser` 키로 ssh(`runuser`) | **원격 root** | 호스트 키 검증 없음(S4-005). 연결 OK(12-11). 탐지 경로 `/tmp`(S4-003) |
| 원격 서버 id 1 | 같음 | 원격 `jeus`(WAS 실행 계정으로 보임) | 연결 FAIL(07-24) |
| 원격 서버 id 2 | 같음 | 원격 `sscuser` | 연결 FAIL(07-01) |
| root 키로 닿는 호스트 | `/root/.ssh/id_rsa`(앱이 root 라 바로 쓴다) | known_hosts 24줄의 호스트 — 계정 미상 | 앱 기능과 무관한 키다. H3 사용자 결정(사내망은 별도 계정)으로 이 호스트 한정 |
| MariaDB `HEAPDB` | `application.properties` 의 `ENC(…)` + `security/encryption.key`(앱이 읽는다) | `heap_user@'%'` — **`ALL PRIVILEGES ON HEAPDB.*`**(DROP·ALTER·TRIGGER·EVENT·ROUTINE 포함). 전역 권한(FILE·SUPER)은 없다 | 어느 호스트에서나 접속된다(`'%'`). `test` DB 가 보인다(MariaDB 기본). DB 를 쓸 수 있으면 세션 테이블 역직렬화로 앱에 코드 실행이 된다는 S1 교차 검토 항목 → S5 |
| LLM·RAG·Chroma | settings.json 의 `ENC(…)` API 키 + 키 파일 | 외부 LLM 과금·전송 데이터 | S5·S8 |
| GitHub 저장소 | `/root/git_token.txt`(root 600, 개인 접근 토큰) | **public 저장소에 푸시** — 소스 변조로 사내망 반입본까지 번지는 공급망 경로 | 교차 검토. 앱 기능과 무관한 파일이지만 앱이 root 라 닿는다(H3 — 이 호스트 한정) |
| 프로세스 환경변수 | `/proc/self/environ` | 앱 암호화 키 + 운영자 셸에서 넘어온 토큰 2종(S4-009) | 이름만 확인 |
| 이 호스트 | 앱이 root | 전체 | 로컬 계정 → root 경로도 있다(S4-004) |

**정리:** 앱 하나가 뚫리면 원격 서버 1대의 root, HEAPDB 전체 권한, root 키로 닿는 호스트, 외부 LLM 키, public 저장소 푸시 권한으로 번진다.

USER 권한만으로도 S4-001(읽기)·S4-002(삭제)로 원격 서버 id 4 에 영향을 준다. 침해 확산을 줄이는 순서(안)는 다음과 같다.
1. S4-001·S4-002 코드 수정
2. 원격 계정을 root 아닌 읽기 전용 계정으로(S4-003)
3. `/opt` 권한(S4-004)
4. 호스트 키 고정(S4-005)
5. DB 계정 권한 축소(S5)
6. 자식 환경 정리(S4-009)

## 6. AI 교차 검토

결론을 알려 주지 않은 독립 에이전트에게 같은 파일 범위와 계획 항목의 질문만 주고 공격자 관점으로 다시 보게 했다. 조건은 저장소 읽기 전용, 앱·원격·DB 접속 금지, 스크래치 실험만 허용이다. 나온 항목은 직접 검증한 것만 반영했다.

| 교차 검토 항목 | 판정 | 반영 |
|---|---|---|
| `coreexec` 로 원격 경로 검사 우회 → 원격 파일 반출 | 같은 결론 | S4-001 |
| 원격 `tar` 인자 주입(무해 옵션 `--totals` 로 확인, `--` 를 넣으면 막힘) | 같은 결론. "서버 ID 는 두고 host 만 바꾸면 출처 판정이 유지된다"는 경로를 덧붙였다 | S4-002 전제·조치 4 |
| 서버 등록·수정이 USER 에게 열려 있고 경로를 검사하지 않음 — 아무 호스트·계정(`root` 포함) 접속, 탐지 경로 `/` + 자동 탐지 + 힙 글롭(`*.dump`·`*.dmp`·`*.gz`·`*.bin`)으로 DB 덤프·백업까지 주기적 자동 수집, ADMIN 이 등록한 서버의 host 바꿔치기, 접속 오류 문구로 내부망 포트 탐색, 큰 파일 반복 전송으로 디스크 채우기 | **맞다(코드)** — S1-006 정책 범위다. 영향이 구체적이라 결정 자료로 남긴다 | S4-001 '두 번째 길' · 7절 사용자 결정 |
| **힙 분석 30분 제한이 동작하지 않음** — `waitFor` 뒤 시간 제한 없는 `join()` | **확인(코드 `HeapDumpAnalyzerService.java:3361~3362`)** — 새로 찾은 것 | S4-006 확대 |
| 원격 출력 무제한 버퍼링 · `ServerAliveInterval` 없음 · 리더 스레드 비데몬 | 맞다(코드). 앱 힙이 `-Xmx512m`(`env.sh:34`, 실측)이라 위험이 크다 | S4-006 조치 · S7 |
| 고아 ssh/scp·MAT | 같은 결론(둘 다 로컬 재현) | S4-006 |
| 호스트 키 검증 끔 | 같은 결론. 에이전트는 '중'으로 봤다. 위장 호스트가 진짜 서버의 데이터를 읽지는 못해 '하' 를 유지한다 | S4-005 |
| 자식 프로세스 환경변수 상속(`_OLD` 키 포함) | 같은 결론. `_OLD` 는 키 교체 직후에만 있다 | S4-009 |
| truststore 비밀번호가 JVM 명령줄에 실린다(`env.sh:143`), `/proc` 에 `hidepid` 없음 → 로컬 사용자가 `ps` 로 본다 | **조건부** — 이 호스트는 truststore 를 설정하지 않아 명령줄에 없다(실측). `hidepid` 없음은 맞다 | S5(설정하는 환경용) |
| 조작한 DWARF 로 프레임 위치를 정해 소스 보기로 거부 목록 밖 소스 확장자 파일(`.inc`·`.go` 등, `/home`·`/opt`·`/tmp`)을 읽음 | 추정(코드상 성립 — S1-007 의 '프레임 위치' 검사는 공격자가 만든 분석 결과와 대조한다) | S3(S1-007 잔여) |
| `sshLocalUser` 검사 없음, `root` 도 받음 | 같은 결론 | S4-008 |
| sscuser 가 `/tmp` 임시 파일을 링크로 바꿔 root 의 `Files.move` 가 링크째 옮김 | **약함** — 전제가 sscuser 장악(그러면 이미 원격 root 다). `fs.protected_symlinks=1`(실측)이라 `/tmp` 안 존재 확인에서 링크를 따라가지 못해 실패로 끝난다. 확인과 이동 사이 짧은 틈만 남는다 | 반영 안 함(S6 참고) |
| 비ASCII 경로가 ASCII 인코딩 환경에서 `?` 로 바뀌어 원격 글롭이 됨 | **조건부** — 이 호스트는 `sun.jnu.encoding=UTF-8`(실측). `env.sh` 가 `LANG` 을 고정하지 않는 것은 맞다 | S6 |
| 앱 장악 시 `/root/git_token.txt`(public 저장소 푸시 토큰)에 닿음 | 맞다(파일 존재·권한 600 실측, 값 미열람) | 5절 표 |
| 양호 판정(host·user 검사, 원격 인용, scp, JVM 수집, 압축 해제 가드, gdb·MAT 인자, 실행 파일 경로, RAG) | 같은 결론 | 4절 |

## 7. 다음 단계로 넘기는 것 · 남은 확인

| 받는 단계 | 항목 |
|---|---|
| **사용자 결정** | **12-14 결정됨:** S4-002 조치(v2.7.15) · S4-001 수용(제작자 의도) · S4-003 수용(사용자 의도) · S4-004 해당 없음(사내망 755). **남은 것:** S1-006 서버 관리 권한 정책 |
| S3 | 업로드 코어 같은 이름 덮어쓰기(`CoreDumpApiController.java:83~87`), sysroot 번들 해제 가드 재확인, 파일명 검사에 제어문자 허용(gdb 는 안전 — 실측, 로그·헤더는 S3), **소스 보기의 프레임 위치 검사를 조작 DWARF 로 우회**(S1-007 잔여, 교차 검토) |
| S5 | `heap_user@'%'` ALL PRIVILEGES·`test` DB, 세션 테이블 역직렬화, LLM·RAG 키, truststore 를 설정한 환경에서 비밀번호가 JVM 명령줄에 실림(`env.sh:143`) |
| S6 | `/opt` 등 경로 권한 전수(S4-004), 기동 환경 정리(S4-009)·`LANG` 고정, root 키 known_hosts 24줄의 용도, `/root` 755, `/proc` `hidepid` 없음, `/root/git_token.txt` 보관 위치 |
| S7 | 고아 프로세스·힙 분석 시간 제한 무효(S4-006), gdb 출력(`rawOutput`)·ssh stdout·stderr 무제한 버퍼링 — 조작 코어·원격 서버가 앱 힙(512MB)을 채울 수 있다, 원격 `find` 대상 폭, 큰 파일 반복 전송으로 디스크 채우기 |
| S9 | MAT 1.16.1·gdb·OpenSSH 8.0p1·GNU tar 1.30 공지 대조 |
| S10 | S4-002 조치를 검증용 원격 대상(원격 서버 영향 없는 스크래치 sshd)으로 재확인할지 — S0 결정 6 을 바꾸는 일이라 사용자 승인 필요 |
| 남은 확인 | 원격 계정의 sudo 권한, 원격 로그인 셸 종류, scp 가 원격 파일 권한(실행 비트)을 보존하는지(S4-008 연계) |

## 8. 조치 (2026-12-18, 사용자 지시 "S3-007, S3-009, S3-013, S4-006 개선 진행하세요.")

| 바꾼 것 | 파일 | 검증 |
|---|---|---|
| **공용 도구** `ProcessTrees.destroyTree` — 부모가 살아 있는 동안 자손을 열거해 먼저 강제 종료하고(두 번 훑어 그사이 새로 뜬 자식도 잡는다) 부모를 종료한다. `awaitExit`·`joinQuietly` 는 상한 있는 대기 | `util/ProcessTrees`(신규) | `ProcessTreeTimeoutTest.destroyTreeKillsChildren` + 대조군 `parentOnlyKillLeavesOrphan`(부모만 죽이면 자식이 남고 `descendants()` 로도 못 찾는 것을 같은 시험에서 확인 — 방법 검증) |
| **힙 분석·단독 쿼리** — `awaitMatProcess`: `waitFor(제한)` 이 넘으면 **먼저 트리를 죽이고** 리더는 상한(분석 30초·쿼리 1초)까지만 기다린다. 종전의 시간 제한 없는 `readerThread.join()` 이 30분 제한을 무효로 만들던 것이 없어졌다. `killMatProcessTree` 는 공용 도구를 쓴다 | `HeapDumpAnalyzerService` | `matWaitHonoursTimeoutAndKillsTree`(자식 `sleep` 이 표준 출력을 쥔 `sh` — 종전 구조면 join 에서 멈춘다 → 0.7초 제한 뒤 곧 돌아오고 자식·리더 모두 끝남) · `matWaitNormalExit` |
| **원격 명령** — `executeCommand`·`executeCommandWithProgress` 가 시간 초과면 `runuser/bash` 아래 ssh·scp·tar 까지 죽이고, 인터럽트·예외로 빠져나와도 `finally` 가 같은 정리를 한다. 출력 리더는 데몬 스레드(종전 `executeCommand` 는 데몬이 아니었다) | `RemoteDumpService` | `remoteExecuteCommandKillsTreeOnTimeout`(bash 아래 백그라운드 자식의 PID 를 파일로 받아 종료 확인) · `remoteExecuteCommandNormal` |
| **연결 유지 확인** — ssh·scp 공통 옵션에 `-o ServerAliveInterval=15 -o ServerAliveCountMax=4`. 원격이 응답하지 않는 연결은 약 60초 뒤 ssh 가 스스로 끝난다(전송 중인 연결에는 영향 없음) | `RemoteDumpService.SSH_COMMON_OPTS` | `sshKeepAliveOptions` · `RemoteDumpPathGuardTest` scp 골든 갱신 |
| **앱 종료 정리** — 살아 있는 MAT(메인 분석 + 단독 쿼리)와 원격 명령을 `@PreDestroy` 에서 자손까지 죽인다. 종전엔 스레드 인터럽트로 `finally` 가 돌기 전에 JVM 이 끝나면 MAT 본체가 남았고, `restart.sh` 는 JAR 이름으로만 찾아 지우지 못했다 | `HeapDumpAnalyzerService.shutdown`·`liveMatProcesses` · `RemoteDumpService.killLiveProcesses`·`liveProcesses` | 코드 확인 |
| gdb 시간 초과도 같은 도구를 쓴다(직접 실행이라 지금은 자식이 없지만 일관성) | `CoreDumpAnalyzerService.runGdb` | 코드 확인 |

- 전체 `mvn test` **1691건 통과**(라이브 4건 skip). **v2.7.16 으로 12-18 18:01 운영 반영.** 시험 프로세스는 PID 로 정리한다(`pkill -f` 금지 — 자기 셸까지 죽인다).
- 남은 것: `SIGKILL` 로 앱이 죽으면(`stop_app` 대기 초과) `@PreDestroy` 가 돌지 않아 자식이 남을 수 있다 — 프로세스 그룹 단위 종료는 하지 않았다. `runuser -u <계정> -- ssh …`(셸 없는 실행, S4-010)·`sshLocalUser` 값 검사(S4-008)·출력 무제한 버퍼링(S7)은 그대로다.
