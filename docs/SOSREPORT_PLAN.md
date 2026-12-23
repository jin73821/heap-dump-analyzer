# RHEL sosreport 분석 기능 구현 Plan (v2.8.0)

## Context

지금 앱은 힙 덤프·코어 덤프·GC 로그·스레드 덤프 4종을 분석한다. 장애 원인이 JVM 밖(OOM killer, 디스크 가득 참, 커널 soft lockup, 멀티패스·본딩 이상 등)에 있을 때는 OS 쪽 자료인 **sosreport** 를 따로 풀어 손으로 봐야 한다. 이를 다섯 번째 분석 대상으로 넣어, 올리면 시스템 개요와 근거 줄이 붙은 소견을 내고 AI 종합 진단·원문 열람까지 한 화면에서 하게 한다.

**확정된 결정 (2026-12-23 사용자 답변)**

| 항목 | 결정 |
|---|---|
| 입력 | 업로드 + **원격 가져오기**(대상 서버에 이미 있는 sosreport 파일을 scp. 원격에서 `sos report` 실행은 하지 않음) |
| 결과 | 시스템 개요 · 규칙 기반 소견 · AI 분석 · 원문 열람·검색 |
| 보관 | **분석 후 푼 트리 삭제**, 원본 압축본만 보관 |
| 엔진 | **외부 도구 병용(xsos)** + 자체 Java 규칙 |

**조사에서 나온 제약**

- 이 호스트의 실제 sosreport(sos 4.7.2, Rocky 8.10): 압축 21.5MiB → 해제 178MiB, **엔트리 21,011개**(파일 17,949 · 디렉토리 2,604 · 심볼릭 링크 455 · FIFO 3), 최대 파일 9.3MB.
- 기존 해제 코드 `CoreDumpSysrootService.extractBundleSafely` 는 상한 2,000엔트리·1GB, 위반 1건에 전체 중단, **링크를 전부 건너뜀** → 그대로는 못 쓴다.
- `/opt` 여유 2.3GB, 앱 힙 `-Xmx512m`. 자동 정리 스케줄러 없음.
- **xsos 는 이 호스트에 없다.** 폐쇄망·k8s 이미지에도 따로 넣어야 한다.
- LLM Guard 에는 호스트명·IP·MAC·OS 계정 규칙이 없고, 분석 프롬프트는 전송 전 자체 점검을 받지 않는다.
- 저장소가 public → **실제 sosreport 를 테스트 픽스처로 커밋 금지.**

## 설계 요점

### 1. 결정 사이의 충돌을 푸는 방식

- **"원문 열람" + "분석 후 삭제"** → 원문은 **원본 압축본에서 요청할 때마다 스트리밍으로 읽는다.** 분석 때 엔트리 색인(경로·크기·종류)만 DB 에 남긴다. xz 는 임의 접근이 안 되므로 요청당 아카이브를 한 번 훑는다(샘플 기준 수 초). 큰 sosreport 에서 느려지는 것은 감수하고 시간·동시 실행 상한으로 막는다.
- **"xsos" + "분석 후 삭제"** → 분석 중에만 `tmp/sos-<uuid>/` 에 풀고 `finally` 에서 지운다. 기동 시 `tmp/` 잔여물 정리.
- **xsos 의 역할은 "개요 원문"으로 한정한다.** xsos 출력은 사람이 읽는 텍스트라 구조화 파싱에 묶이면 버전마다 깨진다. KPI·소견은 자체 Java 파서가 같은 트리에서 직접 만든다. **xsos 가 없거나 실패해도 분석은 성공**한다(개요의 xsos 블록만 빠짐, 킬 스위치 `sosreport.xsos.enabled`).

### 2. 저장·설정

- 디렉토리 `sosreport.directory=/opt/sosreports` (`dumpfiles/`, `tmp/`) — `HeapDumpConfig` 의 `threaddump.*` 블록(`:409-433`, `initThreadDumpDirectory` `:560`)을 본뜬다. k8s 는 `/data/heapdumps/sosreports`.
- 설정은 전부 **`@Value` 전용**(스레드 덤프와 같음, 런타임 변경 없음 → 5곳 동기화 불필요). `application.properties` 에 기본값 줄:
  `sosreport.max-file-bytes`(2GB) · `extract.max-bytes`(2GB) · `extract.max-entries`(200000) · `extract.max-file-bytes`(64MB, 넘는 파일은 건너뛰고 기록) · `extract.min-free-bytes`(1GB) · `analysis.timeout-minutes`(10) · `xsos.enabled`(true) · `xsos.path`(/opt/xsos/xsos) · `xsos.timeout-seconds`(120) · `view.chunk-bytes`(512KB) · `search.max-hits`(500) · `search.timeout-seconds`(60)
- 엔티티(`ddl-auto=update`, JSON 은 `columnDefinition="LONGTEXT"` — 함정 16):
  - `sosreport_analysis` — 파일명·크기·상태·업로드자·출처 서버·호스트명·OS 릴리스·커널·수집 시각·종합 심각도·소견 건수·ruleset
  - `sosreport_result_detail` — `result_json`(개요+소견, 4MB 상한) · `entry_index_json`(엔트리 색인, 별도 컬럼)

### 3. 아카이브 처리 — `util/SafeArchive` 신설

`CoreDumpSysrootService` 의 `detectFormat`·`wrapDecompressor`·경로 검사(`copyEntry`)를 `util/SafeArchive` 로 빼서 양쪽이 쓴다. 코어 쪽 동작은 그대로(`CoreDumpSysrootExtractGuardTest`·`CoreDumpSysrootUploadTest` 통과 유지).

sosreport 용 추가 동작:
- 정책 인자: 위반 엔트리 **건너뛰고 집계**(전체 중단 아님), 파일당 상한, 총량·엔트리 상한 초과 시 실패.
- **트리 안을 가리키는 상대 심볼릭 링크만** 정규화 검증 후 재현(대상이 루트 밖이면 건너뜀). xsos·규칙이 루트의 바로가기(`free`, `uptime`, `dmidecode` …)를 읽기 때문. 절대 링크·하드 링크·장치·FIFO 는 건너뜀.
- `XZCompressorInputStream` 은 메모리 상한 생성자로 연다(힙 512MB).
- 해제 전 여유 공간 검사(`min-free-bytes` + 예상 해제량).
- 스트리밍 API 2종: `readEntry(archive, path, offset, limit)` · `scan(archive, visitor)` — 원문 열람·검색·색인 작성용.
- 업로드 판별: 매직 바이트(xz/gz/bz2/tar) + 최상위 디렉토리 1개 + `sos_commands/` 또는 `sos_reports/`·`version.txt` 존재. 이름 규칙이 아니라 **내용으로 판정**.

### 4. 분석 엔진 — `parser/sosreport/*` (스프링 의존 없음)

스레드 덤프 구조를 따른다(`ThreadDumpAnalyzer` `:190-221` 의 `runRule` 격리, `Finding` 의 `basis`·`related`, `Verdict`, `meta.ruleset`).

- `SosLayout` — sos 3.x/4.x·RHEL 7/8/9 경로 차이를 후보 목록으로 흡수(예: `sos_commands/memory/free_-m` ↔ 루트 `free`).
- `SosOverviewParser` — 호스트·OS·커널·가동 시간·CPU·메모리/스왑·파일시스템(`df`)·블록 장치·네트워크·패키지 수·서비스 상태·sos 버전·수집 시각.
- `SosLogScanner` — `var/log/messages*`·`dmesg`·`journalctl` 출력을 상한 있는 줄 리더(`ThreadDumpEngine.LineReader`, 함정 121)로 한 번 훑어 패턴별 건수·처음/마지막 시각·근거 줄(최대 8)을 모은다.
- `SosRules` (시그니처 한 곳) + `SosAnalyzer` — 1차 규칙:

  | 영역 | 소견 코드 |
  |---|---|
  | 커널 | `KERNEL_PANIC`·`KERNEL_OOPS`·`SOFT_LOCKUP`·`HARD_LOCKUP`·`RCU_STALL`·`HUNG_TASK`·`KERNEL_TAINTED` |
  | 메모리 | `OOM_KILLER`(희생 프로세스·횟수)·`MEM_LOW`·`SWAP_HEAVY`·`THP_ENABLED` |
  | 저장장치 | `FS_FULL`·`INODE_FULL`·`FS_READONLY`·`FS_ERROR`(ext4/xfs)·`IO_ERROR`·`MULTIPATH_DEGRADED` |
  | 부하 | `LOAD_HIGH`(CPU 수 대비)·`ZOMBIES` |
  | 서비스 | `FAILED_UNITS`·`SELINUX_DENIALS`·`TIME_UNSYNCED`·`KDUMP_OFF` |
  | 네트워크 | `NIC_ERRORS`·`BOND_DEGRADED` |
  | 설정 | `ULIMIT_LOW`(nofile/nproc)·`SYSCTL_NOTE` |
  | 수집 | `SOS_INCOMPLETE`(플러그인 시간 초과·건너뛴 파일)·`RULE_FAILED` |

  `correlate` 로 원인 연결(예: `MEM_LOW`→`OOM_KILLER`, `IO_ERROR`→`FS_READONLY`), `buildVerdict` 로 종합 진단.
- `XsosRunner`(service) — `ProcessBuilder` 인자 목록(셸 없음), `LANG=C`, 경로는 `--` 뒤, 시간 초과 시 `ProcessTrees.destroyTree` + 상한 있는 join(함정 117·109, 본보기 `CoreDumpAnalyzerService.runGdb` `:774`). 출력은 ANSI 제거 후 섹션별 텍스트로 저장(상한 256KB).
- 나중에 추가하는 결과 블록은 null 기본값(함정 58).

### 5. 서비스·API — `SosReportAnalyzerService`, `SosReport{View,Api}Controller`

`ThreadDumpAnalyzerService` 를 본뜬다: `storeUpload`(`:199` — tmp 수신→판별→덮어쓰지 않는 move, `UploadRejectedException`) · 단일 실행기 + `/status` 폴링 · `catch Throwable`·대기 중 취소·기동 복구(`:635-693`) · `delete`(`:751` — 캐시·상세·AI 해석 동반 삭제, `clearSummary`/`forgetAnalysis` 에 새 요약 컬럼 포함).

| 경로 | 내용 |
|---|---|
| `GET /sosreport`, `/sosreport/analyze/{fn}` | 목록 / 결과 화면 |
| `POST /api/sosreport/upload` | → `MultipartGuardFilter.UPLOAD_PATHS` 추가 |
| `POST …/{fn}/analyze·reanalyze·cancel`, `GET …/status·result·history·download`, `DELETE …/{fn}` | 스레드 덤프와 같은 계약 `{success,code,error}` |
| `GET …/{fn}/entries` | 엔트리 색인(트리 표시용) |
| `GET …/{fn}/file?path=&offset=` | 원문 조각. `path` 는 **저장된 색인과 정확히 일치**해야 함, 바이너리 거부, 조각 512KB |
| `GET …/{fn}/search?q=&scope=logs\|all` | **리터럴 부분 문자열**만(정규식 없음), 적중 500·60초 상한, 동시 1건(세마포어) |
| `POST …/{fn}/ai-analyze`, `GET/DELETE …/ai-insight` | AI |

- 분석 시작은 POST + 폴링 → `STATE_CHANGING_GET_PATHS` 변경 없음. 인가는 `anyRequest` 기본(ADMIN·USER).
- 모든 변경·다운로드·**원문 열람·검색** 핸들러는 `Principal` 을 받아 `[SosReport] action=… by=` 로그(`AuthUtil.who`·`logSafe`). `FileOpAuditActorTest.FILE_CONTROLLERS`·`UploadFilenameControlCharTest` 목록에 추가.
- 다운로드 헤더는 `HttpHeaderValues`, 리다이렉트는 상대 경로.

### 6. AI 분석

- `SosReportPromptBuilder` — 원문이 아니라 **개요 요약 + 소견(최대 20건)** 만. 12,000자 상한, 넘치면 본문만 자르고 JSON 형식 지시는 끝에 다시 붙임(`ThreadDumpPromptBuilder` `:147-152`).
- **전송 전 별칭화(신규):** 호스트명·FQDN·IPv4/6·MAC·OS 계정명을 `HOST_1`·`IP_1` … 로 바꿔 보내고, 응답은 역치환한 뒤 저장한다. 파일명(호스트명 포함)도 프롬프트에서 뺀다. 순수 함수 `SosAliasMap` 로 두고 단위 테스트.
- 호출은 `LlmConfigService.callLlmAnalysis(prompt, SOS_SYSTEM_PROMPT)`(`:910` — 게이트·Prompt Security·출력 가림 포함). 새 LLM 메서드를 만들지 않는다.
- 저장은 `AiInsightManager`, 키 `__sosreport__:`+파일명(480자 제한). 맵에는 **LLM 응답 먼저, `model`·`latencyMs` 나중**(함정 110). 응답은 `LlmRateLimitService.toResponse`. `LlmGuardContext.featureOf`(`:170`)에 기능명 추가. `SosReportAiResponseNormalizer` 로 severity·길이 정규화.

### 7. 원격 가져오기 — `RemoteDumpService` 에 종류 `sosreport` 추가

- `TargetServer` 에 `scanSosReport`·`sosReportPath`(기본 `/var/tmp`) 필드, `ServerController`(`:130,201,257`) 반영.
- 스캔: `SCAN_TYPES`(`:295`)·`resolveScanPaths`·`scanRemoteDumpsWithStatus`·새 `scanSosPath`(본보기 `scanGcLogPath` `:542`, 이름 `sosreport-*.tar*`). 명령은 `buildSshCommandString` 으로만.
- 전송: `transferFile` 종류 판정(`:899`)·등록(`:972`)·JVM 수집 제외(`:949`)·`nameTaken`·`localDirFor`·`isUnderConfiguredPaths` — **하나라도 빠지면 힙 저장소로 들어가므로** 종류별 분기 전수 테스트를 넣는다.
- `RemoteDumpCommandQuotingTest.realRemoteCommandsUnchanged` 에 새 명령 추가. 화면: `servers.html`·`server-detail.html`·`server-logs.html`·`server-scan.js`.
- 알려진 한계(화면 문구로 안내): sosreport 는 보통 root 0600 이라 수집 계정이 못 읽으면 권한 오류, scp 제한 600초.

### 8. 화면

- `templates/sosreport/{index,analyze}.html`, `js/sosreport-{index,analyze}.js`, `css/sosreport.css`. 목록은 스레드 덤프 목록 틀, 결과는 탭 4개(**개요 · 소견 · 원문 · AI**). `.gcl-*` 공용 스타일·`table-grid.js`·`Common.fetchJSON`·`SessionTimeout.managedInterval` 재사용. 좌측 색 띠·그림자 카드·필 배지 남발 금지(기존 지시).
- `<head>` 에 `_csrf` meta. 인라인 `onclick` 에 값 이어 붙이지 않음(`data-*`, 함정 112).
- 프록시(함정 92): `common.js` `PREFIXED_PAGES` 에 `/sosreport` 추가, JS 이동은 `Common.appPath`, 배너 활성 판정 `stripAppPrefix`. `ProxyPrefixPathTest` 의 글자 그대로 검사 갱신.
- 배너 `fragments/banner.html` 3곳(`:472`·`:555`·`:899`) 메뉴 추가. `upload-queue.js` 판별에 sosreport 규칙 추가(지금은 heapdump 로 분류됨) → 전용 화면으로 안내.

### 9. 1차 범위에서 뺀 것

Files 화면 통합·분류 이동, 현황판(`AlertBoardService`) 도메인, 대시보드 집계, PDF 리포트, 원격 `sos report` 실행, 푼 트리 캐시. 필요하면 2차.

## 단계

| 단계 | 내용 | 산출 |
|---|---|---|
| P0 | 이 Plan 을 `docs/SOSREPORT_PLAN.md` 로 저장. xsos 입수 방법 확정(아래 '확인 필요') · `xsos --help` 로 옵션·색 끄기 확인 · 샘플 5개로 경로·링크 조사 | 경로 후보표 |
| P1 | `SafeArchive` 추출(코어 회귀 테스트 유지) · 설정·디렉토리 · 엔티티·리포지토리 · `storeUpload` | 업로드까지 |
| P2 | `parser/sosreport/*` · `XsosRunner` · 분석 실행·저장·복구·삭제 | 결과 JSON |
| P3 | API · 목록/결과 화면 · 원문 열람·검색 · 배너·프록시 | 화면 |
| P4 | AI(별칭화·프롬프트·정규화·저장) | AI 탭 |
| P5 | 원격 가져오기 | 서버 화면 |
| P6 | 문서(`docs/guide/SOSREPORT.md` 신설, `CLAUDE.md` 문서 지도·함정 색인 137~·Project Overview, `ARCHITECTURE.md`, `TEST_INVENTORY.md`, `DEPLOYMENT.md` k8s 미반영 메모, `CHANGELOG.md`) · 버전 2.8.0(`pom.xml`·`banner.html`·`index.html`·`progress.html`) · 운영 반영 | 배포 |

단계마다 `mvn test` 통과 후 다음으로. 커밋·푸시는 지시가 있을 때만(작업 트리에 미커밋 민감 문서가 있어 `git add -A` 금지).

## 확인 필요 (구현 중 물을 것)

1. **xsos 입수** — 이 호스트에 없다. GitHub(`ryran/xsos`, 단일 bash 스크립트)에서 받아 `/opt/xsos/xsos` 에 두는 방식을 제안한다. 저장소에는 넣지 않는다(GPL, MAT 처럼 외부 설치물로 취급). 인터넷에서 받아도 되는지, 사내 반입본을 쓸지 P0 에서 확인.
2. **별칭화 범위** — 호스트명·IP·MAC·계정을 가려 보내는 것을 기본으로 잡았다. 원문 그대로 보내길 원하면 P4 에서 뺀다.
3. `/opt` 여유 2.3GB — 큰 sosreport 는 해제 전 여유 검사에서 거부된다. 저장 위치를 다른 디스크로 둘지.

## 검증

- **단위 테스트(신규, 픽스처는 테스트 코드가 만드는 가짜 tar — 실제 sosreport 커밋 금지)**
  - `SafeArchiveTest` — `..`·절대 경로·루트 밖 링크·엔트리/총량/파일당 상한·xz 메모리 상한·건너뛰기 집계
  - `parser/sosreport/*Test` — 규칙별 양성/음성, RHEL 7/8/9 경로 후보, 규칙 예외 격리, 원인 연결·종합 진단
  - `SosReportAnalyzerServiceTest` — 업로드 거부 코드(413/409/형식), 분석 뒤 `tmp/` 비어 있음(성공·실패·취소·시간 초과), 기동 복구, 삭제 시 AI 해석 동반 삭제
  - `SosReportEndpointTest` — 색인에 없는 `path` 거부, 조각 상한, 검색 상한·동시 1건
  - `SosAliasMapTest`·`SosReportPromptBuilderTest` — 프롬프트에 원래 호스트명·IP 가 남지 않음, 역치환, 형식 지시 보존
  - `XsosRunnerTest` — 없음/실패/시간 초과에도 분석 성공
  - 원격: 종류 `sosreport` 가 힙 저장소로 새지 않음, 명령 인용 불변
- **기존 규약 테스트 통과**: `EmptyCatchGuardTest` · `MultipartGuardFilterTest` · `FileOpAuditActorTest` · `DownloadFrontContractTest` · `InlineHandlerStringGuardTest` · `CsrfFrontendContractTest` · `ProxyPrefixPathTest` · `CoreDumpSysrootExtractGuardTest` · `AdminChangeAuditActorTest`
- **전체**: `mvn test` (현재 1872건 + 신규)
- **실물 확인(로컬, 커밋 안 함)**: `mvn clean package -DskipTests` → `bash restart.sh`(단독 명령, 함정 45) → 기동 로그 확인 → `/var/tmp/sosreport-<호스트명>-*.tar.xz` 5개를 화면에서 업로드·분석
  - 개요 값이 원본(`uname`, `free`, `df`)과 일치하는지 대조
  - 분석 뒤 `/opt/sosreports/tmp/` 가 비었는지, 소요 시간·힙 사용(`-Xmx512m`) 확인
  - 원문 열람·검색 응답 시간 실측
  - xsos 를 치운 상태에서도 분석 성공하는지
  - 헤드리스 Chrome(메모리의 puppeteer 절차)으로 목록·결과 4탭·좁은 폭 확인, `/dump` 접두사 경로 이동 확인
  - AI: LLM 로그에서 전송 프롬프트에 실제 호스트명·IP 가 없는지 확인
- DB 는 읽기 전용 조회로만 검증(`sosreport_analysis` 행·상태).
