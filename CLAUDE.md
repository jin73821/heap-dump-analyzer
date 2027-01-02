# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Language

Always respond in Korean (한국어). Code and technical identifiers remain in English.

## 문서 지도

**해당 영역을 고치기 전에 아래 문서를 먼저 읽을 것.** 자동으로 로드되지 않으며, 규약과 함정 대부분이 여기 있다.

| 작업 영역 | 문서 |
|---|---|
| 컨트롤러·서비스·DTO·유틸 위치, 라우트, 리팩토링 이력 | `docs/guide/ARCHITECTURE.md` |
| MAT 분석·저장·캐시·설정 영속화·시크릿·코어 덤프·PDF·원격 전송 | `docs/guide/BACKEND_NOTES.md` |
| 템플릿·CSS·JS 공통 모듈, 화면별 규약 | `docs/guide/FRONTEND.md` |
| LLM·RAG·Chroma·민감정보 탐지(LLM Guard) | `docs/guide/LLM_RAG.md` |
| 로그인·세션·CSRF·2FA·계정 정책·DB 장애 표시 | `docs/guide/AUTH_SECURITY.md` |
| GC 로그 | `docs/guide/GC_LOG.md` |
| 스레드 덤프 | `docs/guide/THREAD_DUMP.md` |
| sosreport (RHEL `sos report` 분석·원문 열람·원격 가져오기) | `docs/guide/SOSREPORT.md` |
| Kubernetes·폐쇄망 설치 패키지 | `docs/guide/DEPLOYMENT.md` |
| 보안취약점 조사·조치 (단계별 진행 현황·결과 문서) | `docs/security/SECURITY_REVIEW_PLAN.md` |
| 테스트 영역별 건수 | `docs/guide/TEST_INVENTORY.md` |
| 완료된 계획·과거 보고서 | `docs/old/` |

소스 주석의 `CLAUDE.md 함정 N` 은 아래 색인으로 찾는다. 문서 안에서는 `grep -n '^N\. ' <문서>` 로 바로 찾을 수 있다.

| 문서 | 함정 번호 |
|---|---|
| `FRONTEND.md` | 4 · 6 · 7 · 8 · 11 · 12 · 13 · 14 · 17 · 18 · 19 · 22 · 23 · 26 · 30 · 33 · 35 · 36 · 59 · 65 · 92 · 96 · 97 · 102 · 111 · 112 · 116 · 119 · 123 · 136 · 149 · 162 |
| `AUTH_SECURITY.md` | 1 · 2 · 3 · 15 · 21 · 27 · 38 · 47 · 69 · 70 · 93 · 99 · 104 · 105 · 106 · 108 · 120 · 122 · 129 · 130 · 132 · 135 · 158 |
| `BACKEND_NOTES.md` | 5 · 9 · 10 · 16 · 20 · 24 · 25 · 28 · 29 · 34 · 37 · 45 · 46 · 48 · 56 · 71 · 98 · 100 · 101 · 103 · 107 · 109 · 113 · 114 · 115 · 117 · 118 · 133 · 134 · 144 · 145 · 151 · 152 · 153 · 159 · 161 |
| `LLM_RAG.md` | 31 · 32 · 39 · 40 · 41 · 42 · 43 · 44 · 81 · 82 · 83 · 84 · 85 · 86 · 87 · 88 · 89 · 94 · 110 · 124 · 125 · 126 · 127 · 128 · 131 · 146 · 147 · 148 · 150 · 154 · 155 · 156 |
| `GC_LOG.md` | 49 · 50 · 51 · 52 · 53 · 54 · 55 · 57 · 58 · 60 · 61 · 62 · 63 · 64 · 66 · 67 · 68 · 121 · 157 |
| `THREAD_DUMP.md` | 72 · 73 · 74 · 75 · 76 · 77 · 78 · 79 · 80 · 90 · 91 · 95 · 160 |
| `SOSREPORT.md` | 137 · 138 · 139 · 140 · 141 · 142 · 143 |

새 규약·함정은 해당 영역 문서에 넣는다. 함정은 마지막 번호 다음 번호를 쓰고 위 색인에도 추가한다. 소스 주석이 번호로 참조하므로 **기존 번호를 바꾸거나 재사용하지 말 것.**

## Project Overview

Java Spring Boot **4.1.3** + Java **17** (런타임 OpenJDK 21) 웹앱. 분석 대상 5종: 힙 덤프(Eclipse MAT CLI — .hprof/.bin/.dump) · 코어 덤프(gdb) · GC 로그(자체 파서) · 스레드 덤프(자체 파서 — jstack/kill -3/jcmd Thread.print, 2026-11-26 v2.7.0. v2.7.1 힙 덤프 연계·힙 덤프의 스레드 분석·여러 파일 이어 붙이기) · **sosreport(RHEL `sos report` 아카이브 — 자체 규칙 + xsos 병용, 2026-12-23 v2.8.0. 푼 트리는 분석 뒤 지우고 원문은 압축본에서 읽는다 — `docs/guide/SOSREPORT.md`)**. **v2.7.2 AI 입·출력 민감정보 탐지(LLM Guard)** — 입력 확인/차단·출력 서버 가림·관리자 탭·탐지 이력 1년 보관(`docs/guide/LLM_RAG.md`). **v2.7.8 탐지 규칙 고도화** — 주민·외국인등록번호·카드·계좌 판정 보강 + 카드 보안코드·유효기간 규칙(함정 94). **v2.7.17 사내 Prompt Security 연동** — 모든 LLM 호출의 프롬프트·응답·채팅 첨부를 사내 PS 로 검사, Protect/Detect 는 `application.properties` 의 `prompt-security.mode` 로만 전환(화면은 표시만, 함정 150), 장애 시 허용(기본), PS 가 동작하면 자체 입력 점검·출력 가림을 대신한다(`docs/guide/LLM_RAG.md` '사내 Prompt Security 연동'). **v2.7.4 스레드 덤프 소견 점검·고도화** — 근거 줄·원인 연결·종합 진단·새 소견 3종(`docs/guide/THREAD_DUMP.md`). MariaDB(`192.168.56.9:3306/HEAPDB`) + Spring Security **7.1** 세션 기반(Spring Session **4.1** JDBC). Spring Framework **7.0** · Hibernate **7.4** · Tomcat **11** · **Jackson 3**(`tools.jackson.*`) + jakarta 네임스페이스. 이력: 2026-05-19 Boot 2.7→3.5(`docs/old/BOOT3_MIGRATION_PLAN.md`), **2026-09-11 Boot 3.5→4.1**(`docs/BOOT4_MIGRATION_PLAN.md` — 사내 CVSS 점검 조치 2단계), 2026-12-11 4.1.1→4.1.3 라이브러리 일괄 상향(`docs/security/S9_0_URGENT.md` 조치 D).

**오픈소스 취약점 조치 (2026-09-11, `docs/SECURITY_AUDIT_OSS_CVE.md`):** 기준은 **사내 점검표에 기재된 "최신 버전" 이상**이다(최소 수정 버전이 아니다).
- `pom.xml` `<properties>` 의 BOM 오버라이드 2종 — `tomcat.version` 11.0.30 / `logback.version` 1.6.8 — 은 **점검 기준 충족용**이다. 지우면 Boot 4.1.3 관리값(11.0.27 / 1.5.38)으로 내려간다. **오버라이드는 그 시점 최신을 붙잡을 뿐 따라 올라가지 않는다** — Boot 를 올릴 때마다 값도 다시 정한다.
- `mariadb-java-client` 는 **3.4 라인에 직접 고정**(3.4.5)이다. Boot 4.1.3 관리값은 3.5.11 이다.
- ⚠ Boot 4 에서 `jackson-bom.version` 은 **Jackson 3 BOM** 이다. 2.x 값을 넣으면 안 된다.
- `spring-boot-starter-logging` 직접 선언 + `log4j-to-slf4j` exclusion 은 **log4j-api 를 의도적으로 제거**한 것이다(앱은 Log4j2 API 미사용).
- OWASP sanitizer 20261110.1 은 guava 를 끌어오지 않는다(20261103.2 부터 shim 도 없다). **guava·log4j-api·Jackson 2 databind 를 다시 들이는 의존성을 추가하지 말 것.**
- **새 JSON 코드는 `tools.jackson.databind.*` 로 작성**한다. `com.fasterxml.jackson.annotation.*` 만 그대로다.
  - 예외는 unchecked `JacksonException` 이다. Jackson 호출만 감싼 `catch (IOException)` 은 컴파일 오류가 난다.
  - `JsonNode.fields()` 는 없어졌고 `properties()` 를 쓴다.
  - 매퍼는 불변이라 설정 변경은 `rebuild()…build()` 로 한다.
- Spring Session 은 **`spring-boot-starter-session-jdbc`** 가 있어야 자동설정된다. `spring-session-jdbc` 만 두면 조용히 메모리 세션으로 떨어진다.

## Build & Run

```bash
mvn clean package -DskipTests           # 빌드 (10~13초)
mvn test                                 # 단위 테스트 전체 2113건 (라이브 4건·PS 가이드 원본 샘플 1건 기본 skip, 약 80초). 영역별 내역은 docs/guide/TEST_INVENTORY.md
mvn test -Dtest=HttpHeaderValuesTest     # 단일 클래스
mvn test -Dtest='HttpHeaderValuesTest#메서드명'   # 단일 메서드
mvn test -Dtest=ChromaLiveIntegrationTest -Dchroma.live=true   # Chroma 라이브 통합 (실행 중인 Chroma 스택 필요)
java -jar target/heap-analyzer-2.8.3.jar   # 버전은 pom.xml <version>과 항상 일치
bash restart.sh                          # 운영(18080) 재기동
```

**린터 없음:** `pom.xml` 에 checkstyle·spotless 등이 없다. 소스 규약은 테스트가 지킨다(예: `EmptyCatchGuardTest`).

**Maven 요구사항:** Maven 3.6.3+ (Boot 4.1 기준). 본 시스템 설정: Maven 3.9.9 (`/opt/apache-maven-3.9.9`, alternatives 수동 모드 + `/etc/profile.d/maven.sh` 로 `MAVEN_HOME` 설정). 신규 운영 환경 배포 시 동일 버전 설치 필수.

**CRITICAL:** 모든 프론트엔드 리소스(CSS/HTML/JS)는 JAR 내부에 있음. **어떤 변경이든 `mvn clean package -DskipTests && bash restart.sh` 필수.** 빌드+기동 약 20~24초.

**버전 변경 체크리스트:** `pom.xml <version>` 변경 시 **UI 표기(`fragments/banner.html`·`index.html`·`progress.html`) 갱신**만 하면 된다. **쉘 스크립트는 전부 버전 비의존** — `run.sh`/`restart.sh`/`stop.sh` 는 `env.sh` 를 source 해 `target/heap-analyzer-*.jar` 최신본을 자동 탐색하고(`APP_VERSION` 은 파일명에서 역산), 프로세스 매칭도 버전 무관 패턴(`APP_PROC_PATTERN`)이라 **구버전 JAR 로 떠 있는 프로세스도 정상 종료**한다(2026-08-10 이전엔 버전 하드코딩 grep 이라 첫 재기동 때 포트 18080 충돌이 났다). `heap_enc.sh`/`heap_dec.sh` 도 2026-07-31 부터 JAR 자동 탐색.

**기동 스크립트 설정은 `env.sh` 단일 지점:** 경로/포트(`SERVER_PORT`)/JVM 힙(`JVM_XMS`·`JVM_XMX`)/GC 로그/truststore(`TRUSTSTORE`·`TRUSTSTORE_PASS`)/대기시간(`STOP_WAIT_SECS`·`RESTART_STOP_WAIT_SECS`·`BOOT_WAIT_SECS`)/기동 판정 패턴이 모두 여기 있고, 공용 헬퍼(`app_pids`/`require_jar`/`build_trust_opts`/`stop_app`/`start_app`/`wait_for_boot`)도 여기 있다. 세 스크립트는 얇은 래퍼일 뿐이니 **값이든 로직이든 스크립트 본문에 리터럴을 새로 넣지 말 것.** 모든 변수는 `${VAR:-기본값}` 이라 환경변수로 override 가능(`SERVER_PORT=18081 bash run.sh`). 시크릿 암호화 키는 `security/encryption.key`(env.sh 가 읽음, 2026-12-12 v2.7.13), 그 밖의 운영 값 덮어쓰기는 `env.local.sh`(있으면 자동 source) — 둘 다 `.gitignore` 대상.

**기동 검증:**
```bash
sleep 18 && grep -E "Started HeapAnalyzerApplication|FAILED|Exception in thread" \
  /opt/genspark/webapp_dump/logs/heapdump-analyzer.log | tail -3
```

**MariaDB 미연결 시 기동 실패** (Spring Session JDBC가 SPRING_SESSION 자동 생성). DB 점검: `mysql -h 192.168.56.9 -u heap_user -p<REDACTED> HEAPDB -e "..."`.

## Architecture

Spring MVC + JPA + MariaDB. **하이브리드 저장**: 메타데이터 + 분석 상세는 DB(`analysis_history` 요약, `analysis_result_detail` 상세 JSON, `analysis_dominator_refs` 사전계산 refs, `ai_insights`, `ai_chat_*`, `login_history`, `memo_history` 등), MAT 산출물(ZIP/`.index`/`.threads`/`mat.log`)만 파일 시스템. **2026-07-31 이전의 `data/{base}/result.json`·`dominator-refs.json` 은 폐지** — 기동 시 DB 이관 후 삭제된다.

**디렉토리 (2026-12-23 `/opt` 에서 저장소 안으로 이동, 함정 144):** 분석 데이터는 `data/{heapdumps,coredumps,gclogs,threaddumps,sosreports}/`, 외부 도구는 `bin/{mat,chroma}/`·`bin/xsos`. ⚠ **둘 다 `.gitignore` 대상(`/data`·`/bin`)이고 백업이 따로 없다 — `git clean -x` 금지, 저장소 폴더를 지우고 다시 받지 말 것.** 과거 기록(CHANGELOG·`docs/old`·보안 문서)의 `/opt/heapdumps` 등은 옛 경로다.
```
/opt/genspark/webapp_dump/data/heapdumps/
├── dumpfiles/    원본 보존 (.hprof/.gz). 업로드 도착지
├── data/         결과 산출물(mat.log/*.zip/*.index/*.threads) + settings.json
│              디렉토리명 = **확장자 포함 파일명**(`data/jeus_admin.hprof/`, `data/jeus_admin.hprof.gz/`)
│              내부 파일명은 MAT 가 생성한 hprof base 기준 유지
└── tmp/          분석 중 복사본 (분석 후 항상 삭제)
```

다른 분석 대상은 저장 루트가 따로다(각 영역 문서). **sosreport 는 `/opt/genspark/webapp_dump/data/sosreports/`** — `dumpfiles/` 원본 압축본 · `tmp/sos-<uuid>/` 분석 중 해제본(분석 뒤 항상 삭제).

**분석 흐름:** Upload → dumpfiles → tmp/ copy → MAT CLI(tmp 대상) → 성공 시 tmp 삭제 + data/{filename}/ 에 MAT 산출물 저장 + 상세 JSON 은 `analysis_result_detail` 저장 + (옵션)dumpfiles gzip / 실패 시 tmp만 삭제. **MAT CLI 성공 직후 `enrichWideHistogram()` 이 격리 디렉토리 `tmp/histq-*` 에서 `histogram` 단독 쿼리를 1회 더 돌려 Class Histogram 을 25→500행으로 바꾼다**(2026-09-13, 소형 덤프 ~3초, 실패 시 25행 유지, 킬 스위치 `mat.histogram.wide-query.enabled` — 함정 48).

## 어디서든 지킬 규칙

영역 문서를 읽지 않은 작업에도 적용되는 요약이다.

- **운영 MariaDB 는 읽기 전용으로 검증한다.** UNIQUE 키에 `ON DUPLICATE KEY UPDATE` 금지 (함정 20).
- **재기동은 JAR 이름이 들어가지 않은 단독 명령으로 실행한다.** `stop_app` 이 JAR 이름이 든 명령줄의 프로세스를 호출 셸까지 죽인다 (함정 45).
- **계정 상태·권한·자격을 바꾸는 새 경로는 저장 뒤 `UserSessionService.terminateAllFor` 로 대상 세션을 끊는다.** 세션의 권한은 요청마다 다시 읽히지 않는다 (함정 104).
- **새 ADMIN 변경 API:** `SecurityConfig` authorize 에 넣는다. CSRF 는 2026-12-12 부터 POST/PUT/PATCH/DELETE 전부에 저절로 걸린다 — **GET 인데 작업을 시작하는 경로만 `STATE_CHANGING_GET_PATHS` 에 추가**한다. 관리·변경 작업은 `[Domain] action=… by={who}` 감사 로그를 남긴다(AUTH_SECURITY.md 'CSRF').
- **저장소(`dumpfiles/`)로 옮길 땐 `util/StoreFiles.moveNoReplace`, 겹친 이름을 바꿀 땐 `util/UniqueNames` 만 쓴다.** `Files.move` 는 `REPLACE_EXISTING` 이 없어도 동시 이동에서 덮어쓴다. 새 업로드 화면은 `/js/upload-name.js` 로 전송 전에 이름을 확인한다 (함정 145).
- **새 업로드(MultipartFile) API 는 `MultipartGuardFilter.UPLOAD_PATHS` 에도 넣는다.** 안 넣으면 415 로 막힌다 (AUTH_SECURITY.md 'multipart 가드').
- **로그인 없이 부르는 JSON API 나 4MB 넘는 JSON 본문을 받는 API 는 `RequestBodyLimitFilter` 에 경로를 넣는다.** 안 넣으면 4MB 를 넘을 때 413 이다 (함정 158).
- **아카이브(tar·xz·gz)를 풀거나 읽는 새 코드는 `util/SafeArchive` 를 거친다.** 받은 순서대로 한 번에 풀면 링크를 거쳐 루트 밖에 쓰인다 (함정 138). **실제 sosreport·덤프를 테스트 픽스처로 커밋하지 않는다** (함정 142).
- **올린 파일을 외부 도구에 먹일 땐 그 도구가 입력을 실행하지 않는지 먼저 확인한다.** xsos 는 sosreport 안의 파일을 `source`·`eval` 한다 — `XsosRunner` 의 bubblewrap 격리를 벗기거나 끄는 설정을 만들지 말 것 (함정 143).
- **원격 수집 종류를 추가하면 `RemoteDumpService` 의 종류별 분기를 모두 고친다.** 모르는 종류는 힙 저장소로 들어간다 (함정 141).
- **클라이언트 IP 는 `ClientIp.resolve(req)` 로만 얻는다.** `X-Forwarded-For` 를 직접 읽지 말 것. 프록시 뒤 배포는 계정 관리 → 설정 → "Client IP (Proxy)" 에서 프록시 IP 사용을 켜고 프록시 주소를 넣는다(기본 OFF).
- **파일 조작(업로드·삭제·다운로드·분류·페어링·전송·분석 시작/취소) 핸들러는 `Authentication`/`Principal` 을 받아 `by=AuthUtil.who(…)` 를 남긴다.** 별도 스레드에서 끝나는 작업은 요청 스레드에서 수행자를 잡아 넘긴다. `FileOpAuditActorTest` 가 파일 컨트롤러 7종의 POST/DELETE·다운로드 핸들러를 검사한다.
- **`/settings/llm`·`/settings/rag` 에 저장 버튼이나 입력칸을 더하면 `SettingsDirty.watch` 단위에 넣고, 불러온 뒤·저장 성공 뒤 `mark` 한다.** 빠뜨리면 이탈 경고가 안 뜨거나 저장했는데도 뜬다 (함정 149).
- **예외 문구를 응답에 직접 싣지 않는다.** `PublicErrors.text/only/forViewer` 를 쓰고, 사용자에게 보일 문구는 `UserFacingException`/`UserFacingIOException` 으로 던진다 (함정 152).
- **사용자가 요청한 삭제는 `util/FileDeletes` 로 지우고 실패를 알린다.** 원본이 남았는데 기록만 지우거나 성공으로 답하지 않는다 (함정 151).
- **USER 도 읽는 설정·상태 API 에 주소·경로·계정·버전을 더할 땐 ADMIN 응답에만 싣는다** (함정 153).
- **빈 catch 금지.** JS 는 `Common.logIgnored`/`logError`, Java 는 `logger.debug`/`warn` 을 쓴다.
- **인라인 `onclick="…"` 의 JS 문자열에 값을 이어 붙이지 않는다.** `escHtml` 은 JS 문자열을 지키지 못한다 — 값은 `data-*`(escHtml)에 두고 `this.dataset` 으로 읽는다 (함정 112).
- **런타임 설정 추가는 5곳 동기화** (`HeapDumpConfig` `@Value` · `init()` · 3-hook). 변경은 `HeapDumpAnalyzerService` setter 를 거친다 (함정 40). `application.properties` 에 기본값 줄도 넣는다 — 동기화는 있는 줄만 바꾼다. setter 는 저장 결과(boolean)를 돌려주고 컨트롤러는 `PersistOutcome.put` 으로 응답에 싣는다 — 저장 실패를 성공으로 보이지 않게(함정 133·136).
- **`application.properties` 에 값을 쓰는 코드는 `PropertiesLines.replaceValues` 를 거친다.** `key + "=" + value` 로 이으면 줄바꿈으로 다른 속성 줄이 생긴다 (함정 107). 파일 쓰기는 `PropertiesLines.updateFile`, 설정 파일 일반은 `AtomicFiles` 로 한다 — 제자리 쓰기는 디스크가 차면 파일을 자른다 (함정 133).
- **ID/PW 인증 제공자는 `SecurityConfig.daoAuthenticationProvider` 빈 하나다.** `HttpSecurity` 에 따로 등록하지 말 것 — 잠김 검사가 비밀번호 앞으로 돌아온다 (함정 106).
- **새 MAT 호출은 `runMatSingleQuery`/`runMatCliWithProgress` 경유,** 새 LLM 호출은 `acquireGate` + `Lease` 를 거친다. 외부 프로세스를 시간 초과·중단으로 끝낼 땐 `ProcessTrees.destroyTree`(자식부터)를 쓰고 출력 리더는 상한 있는 join 으로 기다린다 (함정 117).
- **새 배경 폴러는 `SessionTimeout.managedInterval` 경유,** 자동 갱신에 `location.reload()` 금지 (함정 38·69).
- **파일명을 응답 헤더·`redirect:` 에 직접 붙이지 말고 `HttpHeaderValues` 를 쓴다** (함정 71).
- **내부망 프록시는 `/dump` 접두사를 떼고 넘긴다.** 프록시가 보정하지 않는 새 화면 경로(현재 `/thread-dump`)는 JS 이동을 `Common.appPath` 로 감싸고, 서버 리다이렉트는 상대 경로로 보낸다 (함정 92).
- **원격(ssh·scp) 명령은 `buildSshCommandString`/`scpCommandString` 으로만 만든다.** 원격 명령은 작은따옴표로 감싸이고 host·sshUser 는 `validateSshTarget` 을 거친다. 로컬 셸 문자열에 값을 넣을 땐 `shellSingleQuote` 를 쓴다 (함정 100). 원격 프로그램에 경로를 인자로 넘길 땐 `--` 뒤에 두고 `-` 로 시작하는 조각을 거부한다 — 따옴표는 옵션 해석을 막지 못한다 (함정 109).
- **새 시크릿 필드는 `SecretValue` + `putSecret()` 패턴을 쓴다.** 화면 마스킹은 `SecretMask` 로 하고, 마스킹 문자열은 ADMIN 응답에만 싣는다(BACKEND_NOTES.md 'AES 암호화', S5-006). 암호화 키는 **`security/encryption.key`**(`bash security/create_key.sh` 로 생성, 디렉토리 700·파일 600, `.gitignore` 대상 — `env.sh` 가 `HEAP_ANALYZER_ENCRYPTION_KEY` 로 읽는다). 바꿀 때는 `create_key.sh --rotate`(옛 키 → `encryption.key.old`) 후 재기동한다(자동 재봉인, BACKEND_NOTES.md 'AES 암호화'·함정 103). **이 저장소는 public 이다 — 키 파일을 어디에도 커밋·복사하지 말 것.**
- **사용자가 입력한 내용을 LLM 에 보내는 새 경로는 저장·RAG·게이트보다 앞에서 `LlmGuardService.checkInput` 을 거친다** (함정 85). 점검 없이 저장하는 값은 `exceedsInputLimit` 으로 길이를 먼저 본다 (함정 146). 채팅 `messages` 는 그보다 앞에서 `ChatMessages.parse`, 첨부는 `ChatAttachments.parse` 를 거친다 (함정 154·155).
- **LLM 프롬프트에 명령줄·인자·로그 줄을 실을 땐 `util/CommandLineSecrets.mask` 를 거친다** (함정 147).
- **LLM 출력은 `LlmConfigService` 게이트 지점이 가린다 — 결과를 따로 저장·조회하는 우회 경로를 만들지 말고, 만들면 다시 가린다** (함정 81·89).
- **사내 Prompt Security 검사도 같은 게이트 지점에 있다.** 사용자 입력을 저장하는 새 채팅 경로는 `checkInput` 바로 뒤에서 `PromptSecurityService.screenChatInput` 을 부르고 가린 문구를 저장한다 (함정 125). 새 결과 저장 API 는 `screenResponse`/`screenResponseJson` 을 거친다. APP-ID·검사 본문은 로그·문서에 남기지 않는다.

## Changelog

모든 변경 내용은 `docs/CHANGELOG.md`에 누적 기록. 작업 완료 후 날짜·대상 파일·상세 내역과 함께 추가.
