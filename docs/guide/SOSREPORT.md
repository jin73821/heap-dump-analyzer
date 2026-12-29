# sosreport

> 2026-12-23 v2.8.0 에서 추가한 다섯 번째 분석 대상(RHEL 계열 `sos report` 아카이브)의 규약·함정이다. 경로는 저장소 루트 기준이고, 함정 번호는 소스 주석이 참조하는 전체 공통 번호다. 설계 배경과 결정 과정은 `docs/SOSREPORT_PLAN.md`.

## sosreport (2026-12-23)

`sos report`(RHEL 7 은 `sosreport`)가 만든 `sosreport-<host>-<날짜>-<난수>.tar.xz`(`.gz`·`.bz2`·무압축 tar)를 그대로 받아 시스템 개요·규칙 기반 소견·AI 종합 진단·원문 열람을 한 화면에서 보여 준다. sos 4.7.1·4.7.2(Rocky 8.10) 실물 5개로 확인했다. **RHEL 7(sos 3.x)·RHEL 9 실물은 확인하지 못했다** — 경로 후보만 넣어 두었다.

흐름: 업로드(`/sosreport` · 대시보드·Files 큐) 또는 원격 가져오기(Servers 스캔) → `sosreport.directory=/opt/genspark/webapp_dump/data/sosreports/dumpfiles` → `sosreport_analysis` 등록 → 분석(자체 실행기 1스레드 + `GET /api/sosreport/{fn}/status` 폴링: `tmp/sos-<uuid>/` 에 해제 → 규칙 → xsos → 저장 → **해제본 삭제**) → 요약 컬럼 + `sosreport_result_detail`(`result_json` ≤4MB · `entry_index_json`) → 결과 화면(개요 · 소견 · 원문 · AI).

- **목록 화면 소개 모달(2026-12-24):** 계정별 첫 방문에 4장짜리 소개가 뜨고 상단바 `?` 로 다시 연다. 공용 모듈이다 — 장 내용은 `fragments/page-intro.html`, 규약은 `FRONTEND.md` '화면 소개 모달'. sosreport 화면의 동작·용어를 바꾸면 소개 글도 함께 본다.

- **범주 id 는 전 계층에서 `sosreport`** — 업로드 큐 유형, `AnalyzeConfirm` kind, 원격 스캔 종류(`RemoteDumpService.SCAN_SOSREPORT`), `dump_transfer_log.file_type`(컬럼 10자 — 이름을 늘리지 말 것). 메뉴 `#gbNavSosReport`, 배지 `SOS`(보라 `#EDE9FE`/`#5B21B6`. Files 목록과 업로드 큐만 분홍 `#FCE7F3`/`#9D174D` — 같은 화면의 `EXEC` 가 보라다).
- **통합 범위는 최소다:** 전용 메뉴·화면 + 업로드 큐 자동 분류 + Servers 스캔 + **Files 탭·분류 모달(2026-12-23)**. 대시보드 Recent Files·집계, 현황판 도메인, PDF 리포트에는 **넣지 않았다**. 대시보드에서 sosreport 만 올리면 `onUploadQueueDone` 이 `/sosreport` 로 보낸다(Files 는 목록에 나오므로 새로고침만 한다).
- **Files `sosreport` 탭(2026-12-23):** `filesPage` 가 `buildSosReportHistory` 로 병합한다(`fileType=sosreport`, 순번 `S-n`). `syncWithDisk` 를 거치므로 `dumpfiles/` 에 직접 둔 파일도 화면을 열 때 등록된다. 분석·다운로드·삭제(단건·일괄)는 전부 `/api/sosreport/**` 로 간다 — 힙 경로로 보내면 파일을 못 찾는다. 이 탭에서 올리면 이름과 상관없이 sosreport 로 보낸다(업로드 모드 `sosreport`, 판정은 서버).
- **파일 분류는 들어오는 방향만 있다:** 다른 유형 → `sosreport` 는 `adoptFile`(크기·형식 확인 → 이동 → 등록)이 받고 원 저장소는 기록만 정리한다. `sosreport` → 다른 유형은 버튼이 없고 서버도 400 이다 — 내용으로 확인된 파일이라 다른 유형일 수 없다. 힙 목록은 `.gz` 를 뗀 이름으로 오므로(`sosreport-x.tar`) `classifyFile` 이 디스크의 `.tar.gz` 를 찾아 옮긴다.
- **설정 `sosreport.*` 16키는 `@Value` 전용**(런타임 변경 없음, 5곳 동기화 미적용): `directory` · `max-file-bytes`(2GB) · `extract.max-bytes`(2GB) · `extract.max-entries`(200000) · `extract.max-file-bytes`(64MB — 넘는 파일은 건너뛰고 기록) · `extract.min-free-bytes`(1GB) · `extract.xz-memory-kb`(98304) · `analysis.timeout-minutes`(10) · `xsos.enabled` · `xsos.path`(`/opt/genspark/webapp_dump/bin/xsos`) · `xsos.bwrap-path`(`/usr/bin/bwrap`) · `xsos.args`(`-x -a`) · `xsos.timeout-seconds`(120) · `view.chunk-bytes`(512KB) · `search.max-hits`(500) · `search.timeout-seconds`(60). k8s 는 `/data/heapdumps/sosreports` 로 둘 것 — `DEPLOYMENT.md`.
- **판별은 이름이 아니라 내용이다**(`SosReportAnalyzerService.looksLikeSosReport`): 압축 매직 바이트 + 최상위 디렉토리 1개 + 그 아래 `sos_commands/`(또는 `sos_reports/`·`version.txt`). 브라우저(`upload-queue.js` `isSosReportFilename`)는 이름만 본다 — 전용 화면으로 보낼지 정하는 용도일 뿐이고 최종 판정은 서버가 한다.
- **업로드는 `tmp/<uuid>.part` 에 받아 판별한 뒤에만 `dumpfiles/` 로 옮긴다**(`storeUpload`). 덮어쓰지 않는다(같은 이름 409 `DUPLICATE_NAME` + `suggestedName` — 함정 145). 파일명은 마지막 경로 조각만 쓰고 480자까지(`ai_insights.filename` 500자 − 접두).
- **아카이브는 `util/SafeArchive` 만 거친다** — 해제(`extract`)·훑기(`scan`)·한 파일 읽기(`readEntry`). 경로 탈출·절대 경로·장치·FIFO·하드 링크는 **건너뛰고 집계**하고(전체 중단 아님), 엔트리 수·총량 상한을 넘으면 실패한다. 심볼릭 링크 규칙은 함정 138. 코어 덤프 라이브러리 묶음(`CoreDumpSysrootService`)은 압축 판별·해제기 열기만 공유하고 자체 상한을 그대로 쓴다.
- **분석기**(`parser/sosreport/*`, 스프링 의존 없음): `SosTree`(해제본 위의 경로 후보 탐색 — sos 버전별 위치 차이 흡수) → `SosOverviewParser`(호스트·OS·커널·가동 시간·CPU·메모리·파일시스템·NIC·프로세스·패키지·실패 유닛) → `SosLogScanner`(상한 있는 줄 리더로 messages·dmesg·journal·audit 을 한 번 훑음) → `SosAnalyzer`(규칙·원인 연결·종합 진단) → `SosResultCodec`.
  - 규칙은 `runRule` 로 하나씩 격리한다 — 한 규칙이 죽어도 나머지 결과는 나오고 `diagnostics` 에 건너뛴 규칙이 남는다.
  - 같은 커널 메시지가 messages·dmesg·journal 에 겹쳐 적힌다. 출처를 합쳐 세지 않고 **가장 많이 센 출처 하나**의 건수를 쓴다.
  - 시그니처·임계값·원인 연결표(`CAUSES`)는 `SosRules` 한 곳에 있다. 규칙을 바꾸면 `SosRules.RULESET`(현재 `2026.12-1`)을 올린다 — 목록·결과가 어느 규칙으로 만든 결과인지 보인다.
- **소견 코드**(`Critical|High|Medium|Low|Info`, 종합은 Info 를 뺀 최댓값):
  - 커널: `KERNEL_PANIC` · `KERNEL_OOPS` · `SOFT_LOCKUP` · `HARD_LOCKUP` · `RCU_STALL` · `HUNG_TASK` · `SEGFAULT` · `KERNEL_TAINTED`
  - 메모리: `OOM_KILLER` · `PAGE_ALLOC_FAIL` · `MEM_LOW` · `SWAP_HEAVY` · `THP_ENABLED`
  - 저장장치: `FS_FULL` · `INODE_FULL` · `FS_READONLY` · `FS_ERROR` · `IO_ERROR` · `MULTIPATH_PATH_DOWN` · `MULTIPATH_DEGRADED` · `NFS_TIMEOUT`
  - 부하·한도: `LOAD_HIGH` · `ZOMBIES` · `FD_EXHAUSTED` · `FD_NEAR_LIMIT` · `ULIMIT_DEFAULT` · `SYSCTL_NOTE`
  - 서비스: `FAILED_UNITS` · `SELINUX_DENIALS` · `TIME_UNSYNCED` · `KDUMP_OFF`
  - 네트워크: `NIC_ERRORS` · `NIC_LINK_DOWN` · `BOND_DEGRADED` · `CONNTRACK_FULL` · `CONNTRACK_NEAR_LIMIT` · `SYN_FLOOD`
  - 수집: `REBOOT_RECENT`(재기동 직후 수집 — 메모리·부하 수치가 장애 당시 값이 아님) · `SOS_INCOMPLETE`(건너뛴 파일·플러그인 시간 초과)
  - 소견마다 근거 줄(최대 8)·근거 원문 경로·연관 소견(`related`)을 싣는다. 원인이 이어진 소견이 있으면 `verdict`(머리 = 원인이 이어진 결과 소견 중 최고 등급)를 만들고, 없으면 만들지 않는다.
- **xsos 는 개요 원문 블록 하나만 맡는다**(함정 139). 없으면 `xsos.status=MISSING` 으로 남고 화면은 그 블록만 뺀다. **격리(bubblewrap) 안에서만 실행한다**(함정 143) — 격리 도구가 없으면 `NO_SANDBOX`. 옵션은 `sosreport.xsos.args=-x -a`(색 끔·전체 보기).
- **원문 열람·찾기는 원본 압축본을 요청마다 처음부터 훑는다**(함정 137). `GET …/entries`(색인 — 행은 `[path, size, type, link?]`, type 은 `f`·`d`·`l`) · `GET …/file?path=&offset=`(512KB 조각, 바이너리 거부) · `GET …/search?q=&scope=logs|all`(리터럴 부분 문자열, 2~200자, 대소문자 무시, 적중 500·60초 상한, 동시 1건 — 겹치면 409 `BUSY`. 원문 조각 읽기는 동시 2건). 색인은 60,000행까지 담고 넘으면 잘렸다고 표시한다.
- **AI 분석**은 규칙 결과(개요 요약 + 소견 최대 20건, 12,000자)만 보낸다. 원문 로그는 보내지 않는다. 호스트명·IP·MAC·계정은 별칭으로 바꿔 보내고 응답에서 되돌린다(함정 140). 호출은 `LlmConfigService.callLlmAnalysis` 한 곳이라 호출량 게이트·Prompt Security·출력 가림이 그대로 걸린다. 저장 키는 `__sosreport__:`+파일명, 맵에는 LLM 응답 먼저·`model`/`latencyMs` 나중(함정 110). `LlmGuardContext.featureOf` 기능명은 `sos-ai`.
- **원격 가져오기**는 Servers 의 스캔 대상 네 번째(`sosreport`)다. 서버 설정에서 "sosreport 탐지"를 켜고 경로(보통 `/var/tmp`)를 넣는다. 원격에서 `sos report` 를 **실행하지 않는다** — 이미 있는 파일만 가져온다.
  - 스캔은 경로 바로 아래(`-maxdepth 1`)의 `sosreport-*.tar*` 만 보고 체크섬(`.sha256`·`.md5`)·`.gpg` 는 뺀다. 줄 앞 `R|`/`N|` 으로 SSH 계정이 읽을 수 있는지 싣는다 — sosreport 는 보통 root 0600 이라 화면이 "읽기 권한 없음" 을 미리 보인다.
  - **자동 탐지는 sosreport 를 가져오지 않는다**(목록에만 보인다). 수백 MB 가 주기적으로 쌓이지 않게 수동 전송만 한다.
  - 전송은 받기 전에 원격 크기를 보고 상한을 넘으면 받지 않으며, 받은 뒤 내용으로 sosreport 인지 확인하고 아니면 저장소에 넣지 않는다(전송 로그 FAILED + 사유). scp 제한 600초는 다른 종류와 같다.
  - 종류별 분기는 함정 141.
- **실패 코드**(`status=ERROR`, `error_code`): `NOT_SOSREPORT` · `EXTRACT_LIMIT` · `XZ_MEMORY` · `NO_SPACE` · `TIMEOUT` · `CANCELLED` · `FILE_MISSING` · `IO_ERROR` · `OUT_OF_MEMORY` · `INTERNAL` · `INTERRUPTED`. 조회 쪽은 `NO_RESULT` · `ENTRY_MISSING`. 결과 화면 `sosreport-analyze.js` 의 `HINT` 가 코드별 안내문을 갖는다.
- **로그:** `[SosReport] action=upload|upload-rejected|register|analyze-submit|analyze-done|analyze-failed|cancel|reanalyze|delete|download|view-file|search|forget-analysis|recover-interrupted|tmp-clean … by=`. 원문 열람·찾기도 수행자를 남긴다(시스템 설정·로그 원문을 읽는 행위라서). AI 는 `[SosReport-AI] action=analyze result=OK|FAIL|REJECTED … by=`. 원격 전송은 기존 `[Transfer]`·`[RemoteDump]` 로그에 `type=sosreport` 로 남는다.
- **프록시 접두사**(함정 92): `/sosreport` 는 `common.js` `PREFIXED_PAGES` 에 있고 JS 이동은 `Common.appPath`(`page()`), 서버 리다이렉트는 쓰지 않는다. `ProxyPrefixPathTest.sosReportJsPathsAreWrapped` 가 지킨다.

## 실측 (2026-12-23, 이 호스트의 sosreport 5개 · `-Xmx512m`)

| 항목 | 값 |
|---|---|
| 압축본 | 18.6~21.8MB (해제 약 180MB · 엔트리 약 21,000개 · 링크 455개) |
| 분석 1건 | 4.0~6.1초(해제 포함) |
| 결과 JSON / 색인 JSON | 6~7KB / 1.3~1.6MB |
| 분석 뒤 `tmp/` 잔여 | 0 |
| 5건 연속 분석 뒤 힙 사용 | 81MB |
| 원문 조각(`var/log/messages` 512KB) | 0.7초 |
| 찾기(로그 범위, 500건 상한 도달) | 0.1~0.2초 |

찾기는 상한에 먼저 닿아 빨리 끝난 값이다. 적중이 적은 말을 전체 범위로 찾으면 압축본을 끝까지 풀어야 해서 분석 시간과 비슷하게 걸린다.

## 확인하지 못한 것

- **xsos 를 거친 화면 표시.** xsos 0.7.42 를 격리 안에서 실물 sosreport 로 돌려 출력(약 22KB)과 옵션(`-x -a`)은 확인했다. 그 출력이 결과 화면의 xsos 블록에 어떻게 보이는지는 로그인 화면이라 확인하지 못했다.
- **RHEL 7(sos 3.x)·RHEL 9·수 GB 급 sosreport.**
- **원격 가져오기 실전송.** 명령 조립·종류별 분기·판별은 단위 테스트와 로컬 `find` 실행으로 확인했고, 실제 원격 서버에서 scp 로 받아 보지는 않았다.
- **로그인한 브라우저 화면.** 실제 템플릿을 렌더해 스텁 서버 + 헤드리스 Chrome 으로 본 것이다(목록·결과 4탭·400px 폭·`/dump` 접두사).

## 함정

137. **푼 트리는 남기지 않는다 — 원문 기능은 압축본을 요청마다 처음부터 훑으므로 `path` 는 저장된 색인과 정확히 일치해야 하고, 상한 없이 열면 요청 하나가 수 GB 를 푼다 (2026-12-23)** — "분석 후 삭제"와 "원문 열람"을 함께 만족시키려고 해제본 대신 **엔트리 색인만** DB 에 둔다. xz 는 임의 접근이 안 되어 파일 하나를 읽는 데도 그 앞을 전부 푼다. 그래서 ① `readFile` 은 요청 `path` 가 색인에 있는 **일반 파일**일 때만 연다(없는 경로로 아카이브를 끝까지 훑게 하는 요청, `..` 경로를 미리 막는다 — 링크는 색인 안에서만, 최대 8번 따라간다) ② 조각은 `view.chunk-bytes` 씩, 바이너리(NUL 포함)는 거부 ③ 찾기는 정규식이 아닌 리터럴, 파일당 256MB·적중·시간 상한, **동시 1건**(세마포어 — 겹치면 409 `BUSY`) ④ 해제는 `tmp/sos-<uuid>/` 에만 하고 `finally` 에서 지우며, 죽은 프로세스가 남긴 것은 기동 때 지운다(`tmp-clean`). **해제본을 캐시해 두는 최적화를 넣지 말 것** — 디스크 여유가 2GB 대인 호스트에서 sosreport 몇 개가 디스크를 채운다. 넣어야 한다면 총량 상한·보관 기한 정리부터 만든다. 회귀 방어 `SosReportAnalyzerServiceTest`(분석 성공·실패·취소 뒤 tmp 비어 있음, 색인에 없는 경로 거부) · `SosReportEndpointTest`.

138. **심볼릭 링크는 파일을 모두 쓴 뒤에, 대상이 루트 안인지 실제 경로로 확인하고 만든다 — 읽는 쪽 검사만으로는 링크를 거쳐 루트 밖에 쓰는 것을 막지 못한다 (2026-12-23)** — sosreport 는 루트의 바로가기(`free` → `sos_commands/memory/free_-m`, `uptime`, `df`, `installed-rpms` 등 수백 개)에 의존하고 xsos 도 그것을 읽는다. 그래서 링크를 전부 버리던 종전 해제기(`CoreDumpSysrootService`)를 그대로 쓸 수 없었다. 위험은 두 가지다: ① 링크 `a → /etc` 를 먼저 만들고 뒤따르는 엔트리 `a/passwd` 를 쓰면 루트 밖에 쓰인다 ② 링크 대상이 `../../..` 로 루트를 벗어난다. `SafeArchive.extract` 는 **1차로 일반 파일·디렉토리만** 쓰고(이때는 트리에 링크가 하나도 없다), **2차로 링크를** 만든다 — 상대 경로만, 정규화한 대상이 루트 안일 때만, 상위 디렉토리가 링크·파일이면 거부, 만든 뒤 `toRealPath` 가 루트 밖이면 지운다. 절대 링크·하드 링크·장치·FIFO 는 건너뛰고 `Report` 에 센다. **엔트리를 받은 순서대로 한 번에 처리하도록 "단순화"하지 말 것.** 회귀 방어 `SafeArchiveTest`(루트 밖 링크·링크를 거친 쓰기·상위가 링크인 경우 포함 12건).

139. **xsos 출력은 파싱하지 않는다 — 텍스트로만 싣고, 없거나 실패해도 분석은 성공이어야 한다 (2026-12-23)** — xsos 는 사람이 읽는 색 입힌 표를 낸다. 여기서 값을 뽑으면 xsos 버전·로케일·터미널 폭에 따라 깨지고, 폐쇄망·k8s 이미지에 xsos 가 없으면 기능 전체가 죽는다. 그래서 KPI·소견은 자체 파서(`SosOverviewParser`·`SosLogScanner`)가 같은 트리에서 직접 만들고, `XsosRunner` 의 결과는 `result.xsos`(`status`=`OK|MISSING|NO_SANDBOX|FAILED|TIMEOUT`, 본문 256KB 상한, ANSI 제거)에 **원문 그대로** 둔다. `sosreport.xsos.enabled=false` 면 실행하지 않고 블록 자체가 null 이다. 실행은 셸 없이 인자 목록으로, `LANG=C`, 경로는 `--` 뒤, 시간 초과는 `ProcessTrees.destroyTree` + 상한 있는 join(함정 117·109). xsos 는 GPL 이라 저장소에 넣지 않고 MAT 처럼 외부 설치물로 둔다(`sosreport.xsos.path`). **xsos 출력에 기대는 규칙을 추가하지 말 것.** `xsos.args` 는 옵션 모양(`-x`·`--name`)만 받는다 — 셸 문자·경로·값이 든 조각은 거부한다. 회귀 방어 `XsosRunnerTest`(없음·실패·시간 초과·출력 상한·인자 검증 + 격리 3건 = 9건).

140. **AI 프롬프트에 넣는 모든 문자열은 `SosAliasMap.mask` 를 거친다 — 새 항목을 프롬프트에 그냥 이어 붙이면 호스트명·IP 가 그대로 나간다 (2026-12-23)** — LLM Guard 내장 규칙에는 호스트명·IP·MAC 이 없고, 분석 프롬프트는 전송 전 자체 입력 점검을 받지 않는다(출력만 가린다). sosreport 는 인프라 식별 정보가 본문 그 자체라 프롬프트를 만드는 쪽에서 바꾼다. IP·MAC 은 **모양으로** 찾아 `IP_n`·`IP6_n`·`MAC_n` 으로, 호스트명·FQDN·일반 계정은 결과에서 알아낸 **값으로** 찾아 `HOST_n`·`USER_n` 으로 바꾼다(모양으로는 일반 단어와 구분할 수 없다). 루프백·`0.0.0.0`·넷마스크와 시스템 계정(root·tomcat·mysql 등)은 식별 정보가 아니고 진단에 필요해 그대로 둔다. `22:03:35` 같은 시각이 IPv6 모양에 걸리지 않게 따로 걸러 낸다. 응답은 `unmaskDeep` 으로 되돌린 뒤 저장한다 — 긴 별칭부터 바꿔 `IP_1` 이 `IP_10` 을 먹지 않게 한다. 파일명(호스트명이 들어 있다)은 프롬프트에 넣지 않는다. ⚠ 프로세스 명령줄에 든 **다른 호스트의 이름**(예: `-Ddb.host=db01`)은 값으로 알 수 없어 남는다 — 명령줄은 120자로 잘라 넣을 뿐이다. 회귀 방어 `SosAliasAndPromptTest`(프롬프트에 원래 호스트명·IP 없음, 역치환, 형식 지시 보존). 실물 프롬프트(2,317자)에서도 호스트명 0건·루프백 외 IP 0건을 확인했다.

141. **`RemoteDumpService` 는 모르는 종류를 힙 저장소로 보낸다 — 원격 수집 종류를 추가하면 분기 아홉 곳을 모두 고친다 (2026-12-23)** — 종류 판정이 곳곳에서 `gclog 면 … 아니면 힙` 꼴이라, 한 곳만 빠져도 sosreport 가 `/opt/genspark/webapp_dump/data/heapdumps/dumpfiles` 에 들어가 힙 덤프 목록에 뜨거나, 힙 경로의 파일을 sosreport 로 받을 수 있게 된다. 고칠 곳: ① `SCAN_TYPES` ② `resolveScanPaths`(목록 순서 `[heap, core, gclog, sosreport]` — 호출부가 인덱스로 읽는다) ③ `scanRemoteDumpsWithStatus`(빈 목록 판정 두 곳·스캔 호출) ④ 종류별 스캔 메서드(`scanSosReportPath` — 명령은 `sosReportFindCommand` + `buildSshCommand`, 경로는 `shellSingleQuote`) ⑤ `transferFile` 의 `log.setFileType`(컬럼 10자) ⑥ JVM 정보 수집 제외 ⑦ `nameTaken`(파일 없이 남은 분석 기록의 이름을 피한다 — 안 피하면 옛 결과가 새 파일에 붙는다) ⑧ `localDirFor` ⑨ `isUnderConfiguredPaths`. 그리고 전송 뒤 등록(`registerTransferred`), 자동 탐지에서 뺄지(`autoDetectAndTransfer`), `ServerController` 저장·수정·`checkPathColumns`, 화면(`server-scan.js` `TARGET_DEFS`·배지·kind, `servers.html` 모달, `server-detail.html`, `server-logs.html` 배지, `analyze-confirm.js` `KIND_LABEL`·`OWN_RUNNER`·이동 경로). 회귀 방어 `RemoteDumpSosReportTest`(9 — 분기를 하나씩 확인, find 명령은 실제 bash 로 주입·선택 대상 확인).

142. **실제 sosreport 를 테스트 픽스처로 커밋하지 않는다 — 저장소가 public 이다 (2026-12-23)** — sosreport 한 개에 호스트명·IP·MAC·계정 목록·`/etc` 설정·명령 이력·로그 원문이 통째로 들어 있다. 테스트는 `SosFixtures`(테스트 코드가 메모리에서 만드는 가짜 tar — 호스트 `web01.example.com`, 주소는 문서용 대역 `192.0.2.0/24`)만 쓴다. 새 규칙의 양성 사례가 필요하면 실물에서 **줄 하나의 모양만** 옮기고 이름·주소는 바꾼다. 실물로 한 실측은 저장소 밖(스크래치 디렉토리)에서 하고 결과 수치만 문서에 남긴다.

143. **xsos 는 sosreport 안의 파일을 실행한다 — 반드시 bubblewrap 격리 안에서만 돌리고, 격리 도구가 없으면 돌리지 않는다 (2026-12-23)** — xsos 0.7.42 는 `source "$1/etc/os-release"` 를 하고 `etc/selinux/config`·`sestatus` 의 값을 `eval` 한다. 올린 사람이 그 파일에 명령을 적어 두면 **앱 계정(운영은 root)으로 실행된다** — 가짜 트리로 표식 파일이 생기는 것을 재현했다. 업로드는 로그인한 사용자 누구나 할 수 있으므로 격리 없이 xsos 를 켜면 서버 전체를 내주는 것이다. 4천 줄짜리 스크립트에서 위험한 줄을 골라 막거나 트리를 미리 소독하는 방식은 빠진 곳을 보장할 수 없어 택하지 않았다. `XsosRunner.sandboxCommand` 는 `bwrap --unshare-all --die-with-parent --new-session --cap-drop ALL` 로 네트워크·PID·IPC 를 떼고, 호스트에서 **읽기 전용 `/usr`·`/etc/alternatives`·스크립트(`/xsos`)·해제본(`/sos`) 넷만** 들여오며, nobody(65534)로 돌린다. 앱의 설정·암호화 키·덤프·홈은 보이지 않는다. 환경변수는 `ProcessBuilder` 에서 비운다(`HEAP_ANALYZER_ENCRYPTION_KEY` 가 넘어가지 않게 — bubblewrap 0.4 에는 `--clearenv` 가 없다). 격리 도구(`sosreport.xsos.bwrap-path`, 기본 `/usr/bin/bwrap`)가 없거나 실행할 수 없으면 `status=NO_SANDBOX` 로 남기고 **실행하지 않는다 — 격리를 끄는 설정은 일부러 두지 않았다. 만들지 말 것.** 컨테이너(k8s)는 사용자 네임스페이스가 막혀 있으면 bwrap 이 실패해 xsos 블록만 빠진다(분석은 성공). 스크립트는 root 소유·다른 계정 쓰기 불가로 둔다(`/opt/genspark/webapp_dump/bin/xsos`, 755). 회귀 방어 `XsosRunnerTest`(9 — 격리 없으면 미실행, 심어 둔 명령이 호스트에 쓰지도·호스트 파일과 환경변수를 읽지도 못함, 명령 모양·들여오는 호스트 경로 넷). 실물 xsos 로도 격리 안에서 정상 출력(전체 보기 약 22KB·1초)과 악성 트리 봉쇄를 확인했다.
