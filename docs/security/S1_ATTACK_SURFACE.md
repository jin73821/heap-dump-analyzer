# S1. 공격 표면 인벤토리 — 조사 결과

> 기간: 2026-12-11 · 대상: 운영 18080 배포본 `heap-analyzer-2.7.12.jar`(= `main` 2cf1ef6 + 미커밋 작업분 + 라이브러리 상향) · 기준: 부록 A 전 항목의 체크리스트(S1 자체는 특정 항목을 판정하지 않는다)
> 상태: **완료** — 전체 표는 `data/endpoints.csv`(331행. `-` 는 해당 없음 — 예: `authz_partial`·`consumes`·`cond_params` 는 전 행이 해당 없음. 교차 검토 확인 사항은 `notes` 열)

## 1. 수행한 범위와 방법

| 항목 | 방법 | 결과 |
|---|---|---|
| 매핑 추출 | 컴파일된 클래스(`target/classes`)를 읽어 `@Controller`·`@RestController` 를 고르고, Spring 의 `AnnotatedElementUtils` 로 `@RequestMapping` 계열을 병합했다(클래스 접두사·`@GetMapping` 등 별칭 포함). 컨텍스트를 띄우지 않으므로 운영 DB 에 닿지 않는다 | 컨트롤러 29개(28 + `DbAwareErrorController`), 매핑 321개. 메서드 제한이 없는 `/error` 2개를 5개 메서드로 펼치고 필터 처리 경로 2개(`POST /login`·`POST /logout`)를 더해 **331행** |
| 인가 열 | `SecurityConfig` 의 `authorizeHttpRequests` 규칙 12개를 선언 순서대로 옮겨 행마다 첫 일치 규칙을 계산했다(`/**` 는 접두사 자체도 일치). 경로 변수가 정확 일치 규칙과 겹칠 수 있는 경우도 따로 계산했다. 여기에 `@PreAuthorize` 와 핸들러 본문의 관리자 판정(`isAdmin` 등)을 붙였다 | 부분 일치(변수 겹침) 0건 |
| CSRF 열 | `csrf.ignoringRequestMatchers` 람다를 그대로 옮겨, 경로 변수를 임의 값으로 채운 URI 로 평가했다. GET 은 CSRF 검사 대상이 아니다 | 보호 87 · **면제 83** · GET 153 · `/error` 8(외부 직접 요청은 보호, 내부 ERROR 디스패치는 면제 — 교차 검토로 정정) |
| 입력 열 | 파라미터 어노테이션·타입·이름과 `Map` 본문의 `get("키")` 로 분류했다 | 경로변수-파일명 112, JSON 본문 85, multipart 9, URL·호스트 7, 정규식·패턴 8 등 |
| 부작용·상태 변경 열 | 소스를 가볍게 파싱해 메서드 호출 그래프(필드 타입으로 수신자 해석, 같은 클래스 호출, 메서드 참조, `publishEvent` → `@EventListener`)를 만들고, 직접 부작용(프로세스·HTTP·파일 쓰기/삭제·압축·리포지토리 쓰기·JdbcTemplate)을 고정점까지 전파했다. GET 은 원인 경로로 '실제 변경'과 '부수 쓰기(이관·동기화)'를 나눴다 | 상태 변경 159행(GET 6) |
| 감사·소유 열 | 핸들러 본문과 1단계 호출 서비스에서 `by=`·`AuthUtil.who`, 관리자 판정·소유자 비교 흔적을 찾았다 | **추정치**다. 표본 확인 결과는 S1-005 |
| 싱크 인벤토리 | grep 전수 + 호출 그래프 | 4절 |
| AI 교차 검토 | 결론을 알려 주지 않은 독립 에이전트가 표에서 빠진 입구·싱크와 잘못 평가된 행을 찾았다(계획 8절, 단계당 1회) | 6절 |

**한계.** 부작용·감사·소유 열은 정규식 기반 호출 그래프에서 나온 값이다. 그래서 '닿을 수 있음'을 넓게 잡는다(과대 추정). 동적 디스패치(인터페이스 구현 선택), 리플렉션, 람다를 변수로 넘기는 경우는 놓칠 수 있다. **DB·설정 파일에 저장했다가 다른 흐름(스케줄러·다른 API)이 꺼내 쓰는 경로도 놓친다** — 서버 등록 → 자동 스캔 명령, `scp-temp-dir` → 라이브러리 수집 명령이 그 예다(교차 검토). 이런 행은 `notes` 열에 적었다. 인가 열은 규칙을 정적으로 평가한 값이고, 실제 요청으로 확인하는 것은 S2 의 일이다. 스크립트는 스크래치에 두었고 커밋하지 않는다.

**CSV 열 설명** (`data/endpoints.csv`)
- `authz_rule` 첫 일치 규칙(`#번호 결과`) · `preauthorize` · `authz_effective` 셋을 합친 값(`+ 인라인` = 본문 관리자 판정)
- `csrf` 보호 / 면제 / 해당 없음(GET)
- `input` 입력 종류 · `params` 원 파라미터
- `side_effects` 닿을 수 있는 부작용 · `state_change` 상태 변경 판정 · `effect_tags` 근거 태그(`종류:클래스`)
- `filename_validation` 파일명을 받는 행의 핸들러 내 검증 호출 여부
- `audit_by` `by=` 감사 로그 · `owner_check` 관리자·소유자 판정 흔적
- `notes` 교차 검토와 수작업으로 확인한 사항(발견 ID)

## 2. 요약

### 2.1 엔드포인트

| 구분 | 행 |
|---|---:|
| 전체 | 331 (API 277 · 화면 52 · 필터 2) |
| 비인증 허용(permitAll) | 16 — `/login`, `/error`(10), `/sso/login`·`/sso/callback`, `POST /api/account-requests`, 필터 2 |
| 부분 인증 허용 | 6 — OTP 4, 비밀번호 만료 변경 2 |
| ADMIN 전용 | 85 — 경로 규칙 #7~#10 이 85행, 그 가운데 28행은 `@PreAuthorize("hasRole('ADMIN')")` 도 붙어 있다 |
| ADMIN·USER | 224 — 기본 규칙 #12 가 209행, `/account/**` 15행 |
| 상태 변경 | 159 — 그중 **CSRF 면제 75**, **GET 6** |
| 상태 변경인데 `by=` 감사 로그 없음(추정) | 51 |

### 2.2 컨트롤러별

| 컨트롤러 | 행 | ADMIN | 상태 변경 | CSRF 면제 | 변경인데 `by=` 없음 |
|---|---:|---:|---:|---:|---:|
| ThreadDumpApiController | 32 | 0 | 12 | 16 | 0 |
| HeapAiApiController | 27 | 16 | 22 | 7 | 17 |
| GcLogApiController | 26 | 0 | 14 | 16 | 1 |
| HeapSystemApiController | 24 | 16 | 16 | 1 | 10 |
| ServerController | 22 | 2 | 10 | 7 | 3 |
| CoreDumpApiController | 18 | 0 | 11 | 10 | 0 |
| HeapDumpViewController | 16 | 0 | 4 | 0 | 0 |
| LeakRuleAdminController | 16 | 16 | 8 | 0 | 0 |
| AccountController | 15 | 0 | 10 | 0 | 8 |
| HeapHistoryApiController | 15 | 0 | 8 | 8 | 0 |
| HeapReportApiController | 14 | 0 | 3 | 0 | 3 |
| RagCorpusController | 14 | 7 | 3 | 0 | 0 |
| AdminController | 13 | 13 | 9 | 0 | 3 |
| DbAwareErrorController | 10 | 0 | 0 | 0 | 0 |
| LlmGuardAdminController | 10 | 10 | 4 | 0 | 0 |
| AiChatController | 9 | 0 | 5 | 5 | 2 |
| HeapFileApiController | 7 | 0 | 5 | 6 | 0 |
| AccountRequestController | 6 | 5 | 4 | 1 | 2 |
| AlertBoardController | 6 | 0 | 3 | 3 | 0 |
| HeapAnalysisApiController | 5 | 0 | 1 | 1 | 0 |
| ThreadDumpViewController | 5 | 0 | 0 | 0 | 0 |
| ComparisonHistoryController | 4 | 0 | 2 | 2 | 0 |
| CoreDumpViewController | 4 | 0 | 0 | 0 | 0 |
| TwoFactorController | 4 | 0 | 2 | 0 | 1 |
| GcLogViewController | 2 | 0 | 0 | 0 | 0 |
| PasswordChangeController | 2 | 0 | 1 | 0 | 1 |
| SsoController | 2 | 0 | 0 | 0 | 0 |
| AuthController | 1 | 0 | 0 | 0 | 0 |
| (필터) | 2 | 0 | 2 | 0 | 0 |
| **합계** | **331** | **85** | **159** | **83** | **51** |

### 2.3 발견

| 등급 | 건수 | 발견 |
|---|---:|---|
| 상 | 2 | **S1-001** 원격 명령 문자열에 USER 입력이 그대로 들어간다(서버 host·sshUser, scp 임시 디렉터리) · **S1-007** 코어 덤프 소스 보기로 서버의 아무 파일이나 root 권한으로 읽는다 — **둘 다 12-11 조치됨(2.7.12 재배포)** |
| 중 | 6 | S1-002 ADMIN 규칙 공백(설정 변경 2건, RAG 코퍼스 내보내기) · S1-003 상태를 바꾸는 GET · S1-004 CSRF 면제 + 상태 변경 75행 · S1-008 퍼센트 인코딩으로 CSRF 보호 78행 우회 · S1-009 설정 파일 줄 주입 · S1-010 인증 전 multipart 파싱(20GB) |
| 하 | 3 | S1-005 감사 로그 `by=` 누락 · S1-011 IP 헤더 신뢰(가입 신청 제한 우회·이력 IP 위조) · S1-012 MAT HTML 원문 응답 |
| 정보 | 1 | S1-006 공유 자원 변경이 USER 권한이다(정책 판단 필요) |

S1 은 인벤토리 단계라 운영 재현은 하지 않았다. 각 발견의 '근거'에 코드 확인·정적 증명·실측 여부를 적었다. 확정·재현은 괄호 안의 단계에서 한다.

**S11 을 기다리지 않고 알릴 것**(2A절 원칙 3 '고위험은 일 단위로 처리', S9-0 과 같은 기준): S1-001·S1-007 은 로그인한 USER 누구나 할 수 있고 root·sscuser 권한과 원격 서버 키에 닿는다. S1-008 은 ADMIN 대상 CSRF 다. 조치 시점은 사용자가 정한다. → **12-11 사용자 결정: S1-001·S1-007 을 바로 고쳐 2.7.12 로 재배포했다.** S1-008 은 S2 에서 다룬다.

## 3. 발견 사항

### S1-001 [상·**조치됨** 2026-12-11] USER 가 넣은 값(서버 host·sshUser, scp 임시 디렉터리)이 셸 명령 문자열에 그대로 들어간다 (→ S4 에서 잔여 확인)
- 기준: 행안부 1-5 운영체제 명령어 삽입 · OWASP A03(Injection) · 금융위 대응요령(침해 확산)
- 위치:
  - `service/RemoteDumpService.java` `buildSshCommandString`(1429~1435), `scpCommandString`(1453~1460) — `server.getSshUser() + "@" + server.getHost()` 를 인용 없이 붙인다.
  - 같은 파일 `wrapWithLocalUser`(1484~1492) — 완성된 문자열을 `runuser -l <localUser> -c` 또는 `bash -c` 로 실행한다.
  - 입력: `controller/ServerController.java` `createServer`(112)·`updateServer`(165) — `host`·`sshUser` 를 형식 검사 없이 저장한다(경로 컬럼 길이만 검사).
- 내용: 원격 경로(`remotePath`)와 로컬 경로는 이스케이프·작은따옴표 처리가 돼 있다. 하지만 **host 와 sshUser 는 아무 처리 없이 셸 문자열에 들어간다.**
- **두 번째 경로(교차 검토, 코드 확인):** `fetchRemoteLibBundle`(`RemoteDumpService.java:1093~1111`)이 `" > '" + tempFile.getAbsolutePath() + "'"` 를 붙인다. 이때 경로 안의 `'` 를 이스케이프하지 않는다. `tempFile` 은 `scpTempDir` 아래에 만들어지고, 이 값은 USER 가 `POST /api/servers/scp-temp-dir`(S1-002)로 바꿀 수 있다. 실행 경로는 `POST /api/core-dump/{f}/collect-libs` 다. 같은 파일 `scpCommandString`(:1459)은 `'` 를 이스케이프한다.
- **세 번째 후보(S4):** `buildSshCommandString` 은 원격 명령을 큰따옴표로 감싸고 `"` 만 이스케이프한다. 그래서 원격 명령 안의 `$(…)`·백틱은 **로컬 셸에서** 먼저 펼쳐진다. 원격 명령에 들어가는 서버 경로 값(`dumpPath`·`coreDumpPath`·`gcLogPath`)의 검증 여부는 S4 에서 확인한다.
- 근거(정적 증명, 실행하지 않음): 스크래치에서 명령 조립 함수만 호출해 출력 문자열을 확인했다.
  - host = `10.0.0.1$(touch /tmp/sectest-PROOF)` → `ssh … -p 22 sscuser@10.0.0.1$(touch /tmp/sectest-PROOF) "echo ok"`
  - sshUser = `u;id` → `ssh … u;id@10.0.0.1 "echo ok"`
  - host = ``10.0.0.1 `id` `` (scp) → `` scp … sscuser@10.0.0.1 `id`:"/tmp/a.hprof" '/tmp/x' ``
  - 위 문자열은 셸이 해석하는 형태다. 증명 중 아무 명령도 실행되지 않았다(`/tmp/sectest-PROOF` 없음 확인).
- 도달 경로:
  - **인가:** `POST /api/servers`·`PUT /api/servers/{id}` 와 `POST /api/servers/{id}/test`·`/scan`·`/transfer` 는 모두 규칙 #12(ADMIN·USER)이고 CSRF 면제다.
  - **자동 실행:** `autoDetect=true` 로 등록하면 `@Scheduled autoDetectAndTransfer`(`RemoteDumpService.java:1350`, 10초 주기, 스캔 간격 도달 시)가 같은 명령을 만든다. 등록만 해 두면 이후 사용자 조작 없이 실행된다.
- 전제 조건·영향:
  - 로그인한 USER 면 누구나 앱 호스트에서 명령을 실행할 가능성이 있다.
  - 운영 설정은 `remote.ssh.local-user=sscuser` 라 `runuser -l sscuser -c` 로 실행된다 → 실행 계정은 **sscuser** 다.
  - `ssh-local-user` 가 비어 있거나 앱 실행 계정과 같으면 `bash -c` 로 **root** 실행이 된다. 이 값은 ADMIN 만 바꿀 수 있다.
  - sscuser 는 원격 대상 서버로 가는 SSH 키를 가진 계정이므로 다른 서버로 번지는 발판이 된다(H18).
- 점검 도구 지적 가능성: 높음(ProcessBuilder + 문자열 연결 명령)
- 조치 방향(안): host·sshUser 를 허용 목록 정규식으로 검증한다(저장 시점과 명령 조립 시점 모두). 셸을 거치지 않는 인자 배열 실행으로 바꾼다(H7). 서버 등록·변경은 ADMIN 전용으로 둔다(S1-006 결정에 따라).
- 관련 가설: H7(셸 경유) · H18(침해 확산) · H4(같은 명령의 `StrictHostKeyChecking=no`)
- 상태: **조치됨(2026-12-11, 사용자 결정으로 S11 이전 조치, 운영 2.7.12 재배포)** — 함정 100
  - **원격 명령을 작은따옴표로 감싼다**(`shellSingleQuote`). 원격 경로 값·원격 서버가 준 파일명 안의 `$(…)`·백틱이 로컬에서 실행되던 세 번째 경로까지 닫았다.
  - **host·sshUser·port 를 허용 문자로 검사한다**(`validateSshTarget`). 서버 등록·수정 때와 ssh/scp 조립 때 두 번 검사하므로 DB 에 이미 든 값도 막는다. 운영 등록 3건은 통과한다(읽기 전용 조회로 확인).
  - **scp 임시 디렉토리를 안전 문자 절대경로로만 받는다**(`normalizeScpTempDir`). `> '경로'` 도 인용한다. 줄바꿈이 막혀 이 경로로 들어오던 S1-009 도 함께 닫혔다.
  - 회귀 테스트 `RemoteDumpCommandQuotingTest` 9건은 실제 bash 로 확인한다.
    - 공격 문자열이 로컬에서 실행되지 않는다.
    - 실제 쓰는 원격 명령 7종은 종전 방식과 ssh 가 받는 문자열이 같다.
    - 대조: 종전 방식은 `$(…)` 를 실행했다.
  - 남은 것(S4):
    - 셸을 거치지 않는 인자 배열 실행으로 바꾸기(H7)
    - 서버 등록 권한 정책(S1-006)
    - `sshLocalUser`(ADMIN) 값 검사
    - `StrictHostKeyChecking=no`(H4)

### S1-002 [중·**조치됨** 2026-12-12] ADMIN 규칙 공백 — 설정 변경 2건과 RAG 코퍼스 GET 내보내기가 USER 에게 열려 있다 (→ S2)
- 기준: 행안부 2-2 부적절한 인가 · OWASP A01
- 위치: `SecurityConfig.java` 규칙 #10(`/api/servers/scan-interval`, `/api/servers/ssh-local-user`)과 CSRF 보호 목록
- 내용:
  - **`POST /api/servers/scp-temp-dir`**(`ServerController.java:779`) — 같은 묶음인 `scan-interval`·`ssh-local-user` 는 ADMIN 전용이고 CSRF 보호 대상인데, 이것만 목록에 없다. 그래서 USER 권한 + CSRF 면제다. 값은 검증 없이 원격 전송 임시 파일 위치로 쓰인다(`RemoteDumpService.java:884·1106`, root 가 그 경로에 쓰고 지운다). `settings.json`·`application.properties` 에도 영속된다.
  - **`POST /api/mat/heap`**(`HeapSystemApiController.java:598`) — MAT 의 `-Xmx`·`-Xms` 를 `MemoryAnalyzer.ini` 에 쓴다. 형식(`\d+[mMgG]`)만 검사한다. USER 권한 + CSRF 면제다. 너무 큰 값이나 작은 값으로 분석을 모두 실패시킬 수 있다(가용성).
  - **RAG 코퍼스 GET 내보내기**(교차 검토, 코드 확인) — 규칙 #8 이 `POST /api/settings/**` 만 ADMIN 으로 묶는다. 그래서 같은 접두사의 GET 은 USER 에게 열린다.
    - 열린 GET: `GET /api/settings/rag/learning/export`(학습 코퍼스 전량 CSV, `RagCorpusController.java:218`), `…/knowledge/export`(:229), `…/knowledge/docs`·`learning/docs`
    - 같은 성격의 `knowledge-export` 는 "USER 에게 열리지 않게 `/api/admin` 아래 둔다"는 주석과 함께 `/api/admin/rag/…` 에 있다(`HeapAiApiController.java:997`).
    - 일반 설정 조회(`GET /api/settings`)는 USER 조회 허용이 의도다(규칙 주석).
- 근거: 규칙 평가(`authz_rule=#12`), 설정 영속화 지점(`persistRuntimeSettings`)으로 가는 호출 경로 추적. ADMIN 규칙 밖에서 그 지점에 닿는 변경 API 는 `scp-temp-dir` 하나다. `mat/heap` 은 ini 파일을 직접 쓴다.
- 조치 방향(안): 두 경로를 규칙 #10 과 CSRF 보호 목록에 넣는다. `scp-temp-dir` 은 허용 디렉터리 검증을 추가한다. RAG 코퍼스 GET 은 `/api/admin` 아래로 옮기거나 `@PreAuthorize` 를 붙인다.
- 상태: **조치됨(2026-12-12, 사용자 결정으로 S11 이전 조치)** — `POST /api/servers/{scan-interval,ssh-local-user,scp-temp-dir}`·`POST /api/mat/heap`·RAG 코퍼스 내보내기 2종·문서 본문을 ADMIN 전용으로. 목록은 USER 읽기 전용 화면용으로 유지. 운영에서 익명 요청 401 확인, USER 403 은 `SecurityFilterChainTest` 로 고정(검증용 USER 계정 미발급)

### S1-003 [중·**조치됨** 2026-12-12] 상태를 바꾸는 GET — CSRF 검사가 적용되지 않는다 (→ S2)
- 기준: 행안부 1-11 CSRF · 웹 항목(CSRF)
- 내용: 다음 GET 은 열기만 해도 작업이 시작된다. GET 은 CSRF 토큰 검사 대상이 아니다. 세션 쿠키가 `SameSite=Lax` 라 다른 사이트에서 **최상위 이동(링크·`location` 변경)으로 열면 쿠키가 실린다.**

| GET 경로 | 위치 | 일어나는 일 |
|---|---|---|
| `/analyze/progress/{filename}` | `HeapAnalysisApiController.java:44` | MAT 분석 시작(코드 주석: "진행 화면 진입 = 분석 시작") |
| `/core-dump/analyze-progress/{filename}` | `CoreDumpApiController.java:217` | gdb 분석 시작 |
| `/api/servers/{id}/transfer/stream?remotePath=…` | `ServerController.java:325` | 원격 서버에서 파일 전송 시작(scp) |
| `/api/class-instances/{f}` · `/api/classloader-classes/{f}` · `/api/dominator-refs/{f}` | `HeapReportApiController` | MAT 단독 쿼리 실행 + 결과 캐시 저장 |

- 그 밖의 GET 쓰기는 부수 쓰기다(옛 AI 인사이트 파일 → DB 이관 9행, 디스크와 DB 동기화·중단 표시 6행, 비교 이력 기록 1행, 로그인 단계 처리 3행). 판정 근거는 CSV `state_change` 열에 있다.
- 영향: 피해자 브라우저로 분석·전송을 일으켜 자원을 소모시킨다. 원격 전송은 `remotePath` 를 공격자가 정하므로 S1-001·S4 와 겹친다.
- Spring MVC 는 GET 매핑으로 HEAD 도 처리하므로 같은 작업이 HEAD 로도 시작된다(교차 검토).
- 조치 방향(안): 시작 동작을 POST 로 분리하고 GET 은 구독만 하게 한다. 또는 SSE 요청에 CSRF 토큰·Origin 확인을 둔다.
- 상태: **조치됨(2026-12-12)** — 6개 경로를 `SecurityConfig.STATE_CHANGING_GET_PATHS` 로 묶어 GET·HEAD 에도 CSRF 토큰을 요구. 화면은 EventSource 3곳이 `Common.withCsrfParam`, fetch 기반 SSE 3곳은 헤더 자동 부착. 운영에서 토큰 없는 `GET /analyze/progress/…` → `/login?error=expired` + `csrf-denied` 로그 확인

### S1-004 [중·**조치됨** 2026-12-12] CSRF 면제 83행 중 75행이 상태를 바꾼다 — H1 범위 확정 (→ S2)
- 기준: 행안부 1-11 · OWASP A01
- 위치: `SecurityConfig.java` CSRF 람다 — `/api/admin/**`·`/api/settings/**`·LLM 설정 8개·서버 설정 2개·`/api/account/**` 를 뺀 **모든 `/api/**`** 가 면제다.
- 내용: 면제이면서 상태를 바꾸는 75행의 부작용 분포는 DB 변경 63 · 파일 쓰기·삭제 38 · 압축 해제 28 · LLM 호출 8 · 원격 서버(ssh/scp) 5 · RAG 호출 3 이다. 대표 경로:
  - 파일 삭제: `POST /api/files/bulk-delete`, `POST /api/history/bulk-delete`, `DELETE /api/{core-dump|gc-log|thread-dump}/{f}`, `POST /api/results/clear`
  - 업로드: `POST /api/upload`, `/api/core-dump/upload`, `/api/gc-log/upload`, `/api/thread-dump/upload`, `POST /api/core-dump/{f}/libs`(tar 번들)
  - 원격: `POST /api/servers/{id}/test`·`scan`·`transfer`, `POST /api/core-dump/{f}/collect-libs`, `POST /api/history/{f}/jvm-heap/recollect`
  - 서버 등록·변경·삭제: `POST/PUT/DELETE /api/servers…`
  - LLM: `POST /api/llm/analyze`·`chat`·`chat/stream`, `/api/{core-dump|gc-log|thread-dump}/{f}/ai-analyze`, `POST /api/ai-chat/sessions/{id}/stream`
- 완화 요인: 쿠키가 `SameSite=Lax` 라 다른 사이트의 POST·fetch 에는 실리지 않는다. 같은 사이트(다른 포트·하위 도메인 포함)에서 오는 요청은 막지 못한다. 그리고 면제 자체가 점검 도구의 지적 대상이다.
- 조치 방향(안): 면제를 없애고 `Common.fetchJSON` 이 CSRF 헤더를 싣게 한다. 업로드·SSE 도 같은 방식으로 처리한다.
- 관련 가설: H1 → 범위 확정
- 상태: **조치됨(2026-12-12)** — `/api/**` 면제를 없애고 POST/PUT/PATCH/DELETE 전부에 CSRF 를 요구(면제는 ERROR 디스패치만). 화면 JS 79곳을 고치는 대신 `common.js` 가 같은 출처 fetch·XHR 에 토큰을 자동 부착 — 실제 Chrome 측정 9가지(맨 fetch·Request 객체·Common.fetchJSON·XHR 업로드·자체 헤더 보존·다른 출처 미부착·EventSource 쿼리). FRONTEND.md 함정 102

### S1-005 [하·**조치됨** 2026-12-12] 상태 변경 51행에 `by=` 감사 로그가 없다 (→ S6)
- 기준: 행안부 보안 기능(감사) · `CLAUDE.md` 규칙("관리·변경 작업은 `[Domain] action=… by={who}`")
- 내용: 자동 판정은 추정이므로 표본을 직접 확인했다.
  - `POST /api/settings/session-timeout` 등 일반 설정 변경: `[Settings] Session timeout changed to {}h` 처럼 **수행자 없이** 남긴다(`HeapSystemApiController`, 10행).
  - `POST /api/admin/users`(사용자 생성, `AdminController.java:164`): 컨트롤러와 `UserService.createUser` 모두 **로그가 없다.** `PUT`·`DELETE /api/admin/users/{id}` 도 `by=` 가 없다.
  - LLM·RAG 설정 변경 9행(`/api/llm/config`·`apikey`·`enabled` 등)도 `by=` 가 없다.
  - 본인 계정 변경(`/api/account/*` 8행)은 대상이 곧 수행자라 username 을 남기는 곳이 있다. 다만 형식이 `by=` 와 다르다.
- 조치 방향(안): ADMIN 변경 API 전부에 `[Domain] action=… by=` 를 남기고, 테스트로 지킨다(`FileOpAuditActorTest` 방식 확장).
- 상태: **조치됨(2026-12-12)** — 계정·사용자 관리·AI·설정·서버·2차 인증 컨트롤러의 변경 핸들러에 `[Domain] action=… by=` 로그 추가(사용자 생성 포함, 비밀값은 `changed`/`set` 여부만, 사용자 입력은 `AuthUtil.logSafe` 로 줄바꿈 제거). 고빈도 메모 자동 저장은 debug. 회귀 방어 `AdminChangeAuditActorTest`. 서비스 계층에서 이미 남기는 GC 로그 묶기는 제외

### S1-006 [정보] 공유 자원 변경이 USER 권한이다 — 정책 판단 필요 (→ S2, S0 결정 7)
- 내용: 다음은 모든 사용자에게 영향을 주는 작업인데 USER 가 할 수 있다.
  - 원격 대상 서버 등록·변경·삭제·스캔·전송(`/api/servers…`)
  - 전체 결과 캐시 지우기(`POST /api/results/clear`, `/api/cache/clear`)
  - 남이 올린 파일·이력·AI 인사이트의 삭제(`bulk-delete`, `DELETE …/{f}`, `…/ai-insight`)
- 소유자 판정 흔적이 있는 곳은 AI 채팅 세션 등 소수다(`owner_check` 열).
- 판단: 업로드 파일과 분석 결과를 모두가 함께 쓰는 것이 설계 의도인지에 따라 수평 권한(S2-3)의 판정이 바뀐다. S2 시작 때 사용자에게 확인한다.

### S1-007 [상·**조치됨** 2026-12-11] 코어 덤프 소스 보기로 서버의 아무 파일이나 root 권한으로 읽는다
- 기준: 행안부 1-3 경로 조작 · OWASP A01 · 웹 항목(파일 다운로드)
- 위치: `controller/CoreDumpApiController.java:274` `GET /api/core-dump/{filename}/source?location=…&context=…` → `service/CoreDumpAnalyzerService.java:1531` `readSourceContext`
- 내용:
  - 컨트롤러는 `{filename}` 이 분석된 코어 덤프인지만 확인한다.
  - `location` 은 `경로:줄번호` 문자열이다. `Paths.get(rawPath).toRealPath()` 로 그대로 연다. 허용 디렉터리 제한(sysroot·소스 루트)이 없다.
  - `context` 에 상한이 없어 `context=99999` 면 파일 전체가 응답으로 나온다.
- 근거: 코드 확인(교차 검토가 찾고 직접 검증). 운영 요청은 보내지 않았다 — 응답에 비밀이 담기기 때문이다.
- 전제 조건·영향:
  - 로그인한 USER 면 된다. 분석된 코어 덤프가 하나 있어야 하는데, USER 가 직접 올릴 수 있다.
  - 앱이 root 로 실행되므로(H3) 다음을 읽을 수 있다.
    - `/root/.ssh/id_*`: 원격 대상 서버로 가는 키
    - `application.properties`·`settings.json`: `ENC(…)` 값. 소스의 기본 키로 풀린다(H6) → DB 비밀번호·LLM API 키
    - `/etc/shadow`
  - 그래서 침해 확산(H18)의 출발점이 된다.
- 점검 도구 지적 가능성: 높음(경로 조작)
- 조치 방향(안): 소스 경로를 분석 결과의 sysroot·소스 루트 아래로 제한한다(`toRealPath` 후 접두사 확인). `context` 상한을 둔다. 줄 수가 아니라 파일 크기도 제한한다.
- 상태: **조치됨(2026-12-11, 운영 2.7.12 재배포)** — 함정 101. 잔여: 조작한 디버그 정보(`#line`)로 프레임 위치를 정하면 금지 목록 밖 소스 확장자 파일을 읽는다 → **S3-004**(12-15 재현)
  - 다섯 겹으로 거른다.
    1. 그 코어 덤프의 현재·리비전 결과에 나온 프레임 위치일 것
    2. 절대경로일 것
    3. 소스 확장자일 것 — 요청 경로와 링크를 따라간 실제 경로 둘 다. `.java`·설정 파일은 제외
    4. `/etc`·`/root`·`/proc`·`/sys`·`/dev`·`/boot`·`/run`·`/var/lib`·`/var/log`·앱 작업 디렉토리 밖일 것
    5. 일반 파일·4MB 이하일 것
  - `context` 는 30 으로 자른다. 거부는 `action=source-denied … by=` 로 남는다.
  - 조치 방향(안)의 "분석 폴더 아래로 제한"은 쓰지 않았다. gdb 가 가리키는 소스는 분석 폴더가 아니라 `/usr/src/debug` 같은 원래 경로에 있어서, 그렇게 하면 기능이 없어진다.
  - 회귀 테스트 `CoreDumpSourceViewGuardTest` 8건은 실제 파일과 심볼릭 링크로 확인한다.
    - 거부: `/etc/shadow`, 프레임 위치로 위장한 `.txt`·`.properties`·`.java`, `.c` 링크 → `/etc/passwd`, 상대경로, 4MB 초과
    - 허용: 리비전 위치
  - S3 에서 남은 확인: 로그인 세션으로 운영 재현(무해 파일)

### S1-008 [중·**조치됨** 2026-12-12 · 확인(정적 증명 + 방화벽 실측)] 퍼센트 인코딩 경로로 CSRF 보호 78행을 우회한다 (→ S2)
- 기준: 행안부 1-11 CSRF · OWASP A01
- 위치: `SecurityConfig.java` CSRF 람다 — `request.getRequestURI()`(**디코딩 전** 원문)로 접두사를 비교한다.
- 내용:
  - 인가 매처(`PathPatternRequestMatcher`)와 MVC 라우팅은 **디코딩한** 경로로 비교한다.
  - 그래서 `/api/%73ettings/…` 는 인가에서는 `/api/settings/**`(ADMIN)로 맞고, CSRF 에서는 "나머지 `/api/**` 면제"로 빠진다.
  - 대상은 CSV 에서 CSRF '보호'인 `/api/**` 행 78개 전부다(#7 28 · #8 30 · #9 8 · #10 2 · #11 10). 관리자 사용자 변경, OTP 초기화, 보안 설정, LLM 설정, 본인 비밀번호 변경이 들어 있다.
  - 교차 검토에 따르면 이 가운데 23행은 JSON 본문이 아니어서 HTML 폼으로 바로 보낼 수 있다.
- 근거:
  - 스크래치에서 Spring Security 7.1.3 `PathPatternRequestMatcher` 와 람다 사본에 같은 요청을 넣었다.

    | 요청 경로 | 인가 규칙 판정 | CSRF 람다 판정 |
    |---|---|---|
    | `/api/%73ettings/compress` | settings 규칙 일치 | **면제** |
    | `/api/%61dmin/users` | admin 규칙 일치 | **면제** |
    | 인코딩 없는 `/api/settings/compress` | settings 규칙 일치 | 보호 |

  - 운영에 비인증 GET 을 보냈다. `/api/%73ettings`·`/api/%61dmin/users` 는 방화벽을 통과해 401 을 받았다(인코딩 없는 경로와 같음). `/api/%2e%2e/x` 는 400 으로 막혔다.
  - 관리자 세션으로 실제 변경까지 재현하는 것은 S2 의 일이다.
- 완화 요인: `SameSite=Lax` 라 다른 사이트의 POST 에는 쿠키가 실리지 않는다. 같은 사이트(같은 호스트의 다른 포트 앱, 하위 도메인)에서는 성립한다.
- 조치 방향(안): CSRF 면제 판정을 인가와 같은 매처(`PathPatternRequestMatcher`)로 바꾼다. 근본적으로는 S1-004 처럼 면제 자체를 없앤다.
- 상태: **조치됨(2026-12-12)** — CSRF 판정을 원시 URI 접두사 비교에서 `PathPatternRequestMatcher`(디코딩 경로) 기반 `requireCsrfProtectionMatcher` 로 교체. 운영에서 `GET /api/%73ettings` 익명 401, 실제 필터 체인 테스트로 인코딩 경로 POST 403 고정

### S1-009 [중·**조치됨** 2026-12-13 · 확인(코드)] 설정 값의 줄바꿈으로 `application.properties` 에 임의 줄을 넣는다 (→ S6)
- 기준: 행안부 1-? 입력 검증(설정 주입) · 2-? 설정
- 위치: `HeapDumpAnalyzerService.java:2125` `syncApplicationProperties` — 설정을 `key=value` 줄로 쓰는데 값의 `\n`·`\r` 를 거르지 않는다. 쓰는 파일은 `findExternalPropertiesFile` 이 고른다. 운영 로그상 **`src/main/resources/application.properties`(소스 트리)** 다.
- 내용:
  - 줄바꿈이 든 값을 저장하면 그 뒤에 임의 속성 줄이 생긴다(예: `mat.cli.path=…`).
  - 실행 중인 앱은 이 파일을 읽지 않는다. 하지만 운영 절차상 **다음 빌드 때 JAR 에 들어간다**(`mvn package && restart.sh`).
  - 그러면 root 로 실행되는 경로 설정을 바꿀 수 있다.
- 입구:
  - USER: `POST /api/servers/scp-temp-dir`(`trim()` 만 한다, S1-002)
  - ADMIN: LLM·RAG·SSO 등 문자열 설정
- 부수 관찰: 운영 앱이 git 으로 관리되는 소스 파일을 실행 중에 고쳐 쓴다.
- 조치 방향(안): 값에서 제어 문자를 거부한다. `Properties` 형식으로 이스케이프해 쓴다. 소스 트리를 쓰는 폴백을 없앤다.
- 상태: **조치됨(2026-12-13, 사용자 지시)** — USER 경로(`scp-temp-dir`)는 12-11 S1-001 조치(`normalizeScpTempDir`, 줄바꿈 거부)로 닫혔고, 남은 ADMIN 문자열 설정은 이번에 막았다.
  - 쓰는 곳 두 군데(`syncApplicationProperties`·DB 설정 저장)가 모두 새 `util/PropertiesLines.replaceValues` 를 거친다. 값의 `\`·제어 문자·앞 공백을 properties 형식으로 이스케이프한다 — 한 줄을 벗어나지 않고, Spring 이 다시 읽으면 원래 값이 나온다. 일반 값의 파일 모양은 그대로다.
  - DB 설정 저장·연결 시험은 host·port·database 를 JDBC URL 에 그대로 이어 붙였다(메모로만 남아 있던 'saveDatabaseSettings 무검증'). 형식 검사(`validateDbTarget` — 호스트 이름/IP, 포트 1~65535, DB 이름 `[A-Za-z0-9_$]{1,64}`, 계정 제어 문자·80자)를 넣어 `allowLoadLocalInfile` 같은 드라이버 옵션 끼워 넣기도 막았다.
  - 남김: "소스 트리를 쓰는 폴백을 없앤다" 는 하지 않았다 — 운영이 지금 그 폴백으로 설정을 소스에 남기고 다음 빌드에 싣는 방식으로 돌고(DB 설정 저장도 이 파일을 쓴다), 없애면 그 흐름이 바뀐다. S6 에서 운영 절차와 함께 본다.
  - 회귀 방어: `PropertiesLinesTest`(줄바꿈·끝 역슬래시·제어 문자 왕복·쓰기 지점 직접 연결 금지)·`DatabaseSettingsValidationTest`. BACKEND_NOTES.md 함정 107

### S1-010 [중·**조치됨** 2026-12-12] 인증 전에 multipart 본문(최대 20GB)을 디스크로 파싱한다 (→ S7)
- 기준: 행안부 4-? 자원 고갈 · DoS
- 내용:
  - `CsrfFilter` 는 토큰이 헤더에 없으면 `request.getParameter("_csrf")` 를 부른다(spring-security-web 7.1.3 `CsrfTokenRequestHandler.resolveCsrfTokenValue` 바이트코드에서 확인).
  - multipart 요청이면 이 호출에서 Tomcat 이 DispatcherServlet 의 multipart 설정(`max-file-size`·`max-request-size` 20GB)으로 본문 전체를 파싱한다.
  - 이 일은 인가 판정보다 먼저 일어난다. CSRF 면제가 아닌 모든 POST(`/login` 포함)에서 **익명 사용자**가 큰 본문을 디스크에 쓰게 할 수 있다. 요청이 끝나면 지워지지만, 동시에 여러 개면 디스크가 찬다.
- 근거: 바이트코드·설정 확인. 운영 시험은 하지 않았다(S0 3절 가용성 시험 금지).
- 조치 방향(안): 업로드 엔드포인트만 큰 한도를 쓰게 한다. 전역 한도를 낮추고, 프록시에서 본문 크기를 제한한다.
- 상태: **조치됨(2026-12-12)** — `MultipartGuardFilter`(CsrfFilter 앞)가 업로드 경로가 아닌 곳의 multipart 는 415, 완전 인증이 아닌 요청의 multipart 는 401/로그인 리다이렉트로 **본문을 읽지 않고** 끊는다(`Connection: close`). 운영 실측: 익명 `POST /login` multipart 415, 익명 `POST /api/upload` multipart 401. 업로드 경로 목록은 MultipartFile 핸들러와 테스트로 대조

### S1-011 [하·**조치됨** 2026-12-12 · 확인(코드)] 클라이언트 IP 를 요청 헤더에서 그대로 믿는다 (→ S2·S6)
- 위치: `LoginHistoryRecorder.java:66` `extractIp`(`X-Forwarded-For`·`X-Real-IP`·`Proxy-Client-IP`·`WL-Proxy-Client-IP` 우선), `AccountRequestController.java:188` `clientIp`
- 영향:
  - 비인증 `POST /api/account-requests` 의 요청 제한 키가 IP 다. 헤더만 바꾸면 제한이 사라진다(H15).
  - 로그인 이력과 LLM Guard 이력의 IP 를 위조할 수 있다.
- 조치 방향(안): 신뢰하는 프록시 주소에서 온 요청일 때만 헤더를 쓴다(`server.forward-headers-strategy` + 내부 프록시 목록).
- 상태: **조치됨(2026-12-12)** — `ClientIp` 가 직접 연결 주소가 등록한 프록시 IP 일 때만 프록시 헤더를 믿는다. 운영 실측: 외부 IP 로 접속하며 `X-Forwarded-For: 6.6.6.6` → 실제 IP 기록. **v2.7.13 에서 "프록시 IP 사용" ON/OFF 를 관리자 화면(계정 관리 → 설정 → Client IP)에 추가하고 기본을 OFF 로 했다**(OFF 면 루프백에서 보낸 헤더도 무시 — 운영 실측 `X-Forwarded-For: 7.7.7.7` → `ip=127.0.0.1`). ⚠ 사내망은 켜고 프록시 IP 를 넣어야 한다

### S1-012 [하·잠정] MAT HTML 원문을 정제 없이 같은 출처로 응답한다 (→ S3)
- 위치: `HeapReportApiController.java:295` `GET /report/{f}/mat-page/{reportType}/**`
- 내용: MAT 결과 ZIP 의 HTML 을 `suppressMatProtocolLinks` 만 거쳐 `text/html` 로 보낸다. 화면에 넣는 다른 경로는 `HtmlSanitizer` 를 거치지만 이 경로는 거치지 않는다. CSP 도 없다(H13).
- 영향: 덤프 안의 문자열(클래스명·필드 값)이 MAT 에서 이스케이프되지 않는 경우가 있으면 저장형 XSS 가 된다. MAT 의 이스케이프 여부는 확인하지 않았다.
- 상태: S3(H22 와 함께) → **12-15 S3-013 으로 확정** — 조작 덤프로 MAT 를 돌려 덤프 문자열이 모두 이스케이프되는 것을 실측했다. 지금은 공격 경로가 없고 정제기 `javascript:` 허용·같은 출처 서빙을 심층 방어로 고친다(`S3_INPUT_VALIDATION.md`)

## 4. 싱크 인벤토리

### 4.1 프로세스 실행 (8곳)

| 위치 | 실행 | 명령 조립 | 입력 출처 |
|---|---|---|---|
| `HeapDumpAnalyzerService.java:3220` `runMatCliWithProgress` | MAT CLI(java) | 인자 배열 | 업로드 덤프 경로(검증된 파일명) |
| `HeapDumpAnalyzerService.java:3405` `runMatSingleQuery` | MAT 단독 쿼리 | 인자 배열 | 쿼리 문자열 — OQL 은 클래스명이 `[\w.$\[\]]+` 검증을 거친다(`HeapReportApiController.java:816`) |
| `CoreDumpAnalyzerService.java:666` `runGdb` | gdb(root) | 인자 배열 | 업로드 코어·실행 파일·sysroot(H8 auto-load → S4) |
| `RemoteDumpService.java:1279` `executeCommand` · `:1495` `executeCommandWithProgress` | ssh·scp | **`bash -c` / `runuser -l … -c` 문자열** | 서버 등록값·원격 경로(S1-001) |
| `RagIndexRunner.java:191` | RAG 색인 스크립트 | 인자 배열 | 관리자 설정 |
| `ServerController.java:822` `getLocalPubkey` | `bash -c "echo ~user"` | 문자열 | `user.name` 시스템 속성, `^[a-zA-Z0-9_-]+$` 검증(H7) |
| `HeapDumpConfig.java:529` `validateGdbCli` | `which <gdbCliPath>` | 인자 배열 | 설정값(기동 시) |

### 4.2 외부 HTTP (4개 클래스)

| 클래스 | 호출 지점 | 목적지 출처 | TLS |
|---|---|---|---|
| `LlmConfigService` | `doCallLlmAnalysis`·`doCallLlmChat`·`doCallLlmChatStream`·`doVisionChatStream`·`doTestLlmConnection`(583·766·970·1149·1365) | ADMIN 설정 `apiUrl` | trust-all·호스트명 검증 해제 코드 `:420~431` — `llm.ssl.verify=false` 일 때만. **운영값 true**(H5) |
| `RagService` | `openConnection` `:550`(ES 검색·헬스) | ADMIN 설정 `url` | trust-all `:560~568` — `sslVerify=false` 일 때. **운영값 `rag.elasticsearch.ssl-verify=false` → 동작 중**(S5) |
| `EmbeddingService` | `openConnection` `:298`(임베딩·사이드카 헬스) | ADMIN 설정 `embeddingApiUrl` | trust-all `:308~316` — 호출부(`:99·200`)가 항상 `true` 를 넘겨 쓰이지 않는 분기 |
| `ChromaSearchService` | `RagService.openConnection` 재사용 `:618` | ADMIN 설정 `chromaUrl` | RagService 와 같은 토글. **운영값 `rag.chroma.ssl-verify=true`** |

- 목적지 URL 은 모두 ADMIN 설정이다. USER 가 URL 을 정하는 경로(SSRF)는 표에서 찾지 못했다. 다만 S1-001 의 ssh 는 USER 가 정한 host 로 접속한다(네트워크 탐색 용도로 쓰일 수 있다).

### 4.3 파일 쓰기·삭제·업로드 저장

- 업로드 저장: `CoreDumpApiController.java:87·98·381·529`(`transferTo`), `GcLogApiController.java:104`, `ThreadDumpAnalyzerService.java:213`, `FileManagementService.java:327`(`Files.copy`)
- 파일명을 받는 행 117개 중 112개가 핸들러에서 검증 함수를 부른다. 부르지 않는 5행은 다음과 같다.
  - `GET·DELETE /api/llm/insight/{filename}`: `resultDirectory()` 가 `new File(name).getName()` 으로 경로를 자른다. `..` 가 그대로 남는 경계는 S3 에서 본다.
  - `POST /api/thread-dump/upload`: 서비스 `storeUpload` 에서 검증한다(S3 에서 확인).
  - `GET /api/servers/{id}/transfer/stream`: `remotePath` 는 `validateRemotePath` 를 거친다.
  - `GET /api/ai-chat/sessions`: `filename` 은 조회 필터다.
- 데이터 루트: `/opt/heapdumps/{dumpfiles,data,tmp}`, `settings.json`, `MemoryAnalyzer.ini`(S1-002), scp 임시 디렉터리(S1-002)

### 4.4 압축 해제·읽기 (업로드 내용 = 공격자 제어)

| 형식 | 위치 | 입력 |
|---|---|---|
| tar(+gz/xz) | `CoreDumpSysrootService.java:375·377·502·575·580` | 업로드 sysroot 라이브러리 번들(zip-slip·링크·폭탄 가드 있음 — S3 확인) |
| gzip | `GcLogEngine.java:123·227`, `GcLogAnalyzerService.java:395·574·1351`, `ThreadDumpEngine.java:124·267·305`, `ThreadDumpFormatDetector.java:72`, `FileManagementService.java:141·652`, `HeapDumpAnalyzerService.java:3904` | 업로드 GC 로그·스레드 덤프·힙 덤프(.gz) — 압축 폭탄 상한 → S7 |
| zip(MAT 산출물) | `MatReportParser.java:677·1139·1208`, `HeapThreadService.java:408·422`, `HeapReportApiController.java:359` | MAT 가 만든 결과 ZIP. 내용(HTML·클래스명)은 덤프에서 왔다 |
| zip(RAG) | `RagZipCodec.java:48` | ADMIN 의 RAG 코퍼스 가져오기 |

### 4.5 SQL

- `AdminController.java:382·500·509·513` `JdbcTemplate` — `SPRING_SESSION` 조회·삭제. 파라미터 바인딩(`?`)을 쓴다. `:364·510` 은 상수 문자열 연결이다 → S3 에서 확정한다.
- `LoginHistoryRepository.java:27` native query 1건, `@Query` 21건(JPQL). 문자열로 만든 JPQL 은 찾지 못했다.

### 4.6 HTML·스크립트 출력 (XSS 싱크)

- `th:utext` 6곳:
  - `analyze.html:1085`(`s.advice`)·`:1506`(`histogramHtml`)·`:1514`(`threadOverviewHtml`)
  - `index.html:948`(JSON)
  - `gc-log/analyze.html:393`(JSON)
  - MAT HTML 은 `HtmlSanitizer` 를 거친다(S3)
- `th:inline="javascript"` 템플릿 16개 — 덤프에서 나온 문자열이 `[[…]]` 로 들어간다(H22, Thymeleaf 3.1.7 로 `<` 이스케이프는 수정됨 → S3 재현)
- `[(…)]` 비이스케이프 인라인 0건 · `eval`/`new Function`/문자열 `setTimeout` 0건
- `innerHTML`·`insertAdjacentHTML`·`outerHTML`·`document.write` **389곳**:
  - JS 파일 상위 `analyze.js` 79 · `thread-dump-analyze.js` 33 · `gc-log-analyze.js` 29 · `core-dump-analyze.js` 21 · `llm-guard-admin.js` 16
  - 템플릿 인라인 스크립트에 142곳
  - 값 출처별 판정은 S3 에서 한다

### 4.7 정규식·식 평가

- 관리자가 정의한 정규식: `LeakRuleService.java:54`(누수 규칙), `CompiledRule.java:92·128`(LLM Guard) — ReDoS 는 ADMIN 입력이라 '하' 후보(S7)
- XML 파서(`DocumentBuilderFactory` 등)·Java 역직렬화(`ObjectInputStream`) 는 앱 코드에 0건이다. Spring Session JDBC 의 세션 직렬화는 라이브러리 경로다(S9-0 에서 다룸).

### 4.8 HTTP 밖의 입구

| 종류 | 위치 | 처리하는 외부 데이터 |
|---|---|---|
| `@Scheduled` 10초 | `RemoteDumpService.java:1350` `autoDetectAndTransfer` | 원격 서버 파일 목록·파일(S1-001 의 자동 실행 경로) |
| `@Scheduled` | `AccountRequestController.java:177`(가입 제한기 정리), `LlmRateLimitService.java:248`, `AlertBoardService.java:644`(03:40), `MemoHistoryService.java:213`(03:30 정리), `LlmGuardLogService.java:76`(03:50 정리) | 내부 데이터 |
| 기동 | `LeakRuleSeeder`·`LlmGuardRuleSeeder`(ApplicationRunner), `ThreadDumpAnalyzerService.java:671`·`HeapRecordNameMigration.java:67`(ApplicationReadyEvent), `@PostConstruct` 13곳(`settings.json` 읽기 포함) | `settings.json`, 디스크의 기존 결과 |
| 이벤트 | `AuthEventListener.java:46·74`(로그인 성공·실패), `GcLogMatchService.java:189`(힙 분석 저장 후 매칭) | 로그인 요청, 분석 결과 |
| 필터·인터셉터·WebSocket | 없음(앱 정의 0건) | — |

## 5. 신뢰 경계

```
[브라우저] ──HTTP(평문)──▶ [사내 프록시 /dump 접두사 제거] ──▶ [앱 :18080 · root · Tomcat 11.0.30 · Spring Security 세션(SESSION 쿠키, SameSite=Lax)]
                                                                   │
   ┌───────────────┬──────────────────┬───────────────────────────┼─────────────────────────────┬──────────────────────────┐
   ▼               ▼                  ▼                           ▼                             ▼                          ▼
 MariaDB        파일 시스템          자식 프로세스(root)         원격 대상 서버                  LLM 게이트웨이              RAG
 192.168.56.9   /opt/heapdumps      MAT CLI · gdb ·            ssh/scp — runuser sscuser,     HTTPS(검증 켬)             ES · 임베딩 · Chroma
 (평문 연결,     settings.json       RAG 색인 스크립트            StrictHostKeyChecking=no,                                   (ES 만 검증 끔)
  heap_user)    MemoryAnalyzer.ini                              bash -c 문자열(S1-001)
```

**공격자가 제어하는 입력으로 다룰 것**
1. HTTP 요청 전체 — 경로·쿼리·본문·multipart 파일명. 비인증 입구는 2.1 의 16행이다.
2. **업로드 파일의 내용** — 힙 덤프 안의 클래스명·문자열·스레드 이름, 코어 덤프 ELF·sysroot tar, GC 로그, 스레드 덤프. MAT·gdb·자체 파서를 거쳐 화면(`th:utext`·JS 인라인·`innerHTML`)과 LLM 프롬프트로 간다.
3. **원격 서버에서 온 데이터** — 스캔 결과 파일명, 전송된 파일, ssh 출력(stderr 디코딩 포함)
4. **LLM·RAG 응답** — 화면에 렌더되고(마스킹 게이트 경유, 함정 81·89) 저장된다.
5. **USER 가 바꿀 수 있는 설정** — `scp-temp-dir`·MAT 힙(S1-002), 서버 등록값(S1-001). 원래 신뢰 경계 안쪽이어야 할 값이다.

## 6. AI 교차 검토

결론을 알려 주지 않은 독립 에이전트에게 CSV 와 싱크 범주만 주고, 빠진 입구·잘못 평가된 행·범주 밖 싱크·비 HTTP 입력을 찾게 했다(읽기 전용, 운영 요청 금지). 나온 항목은 직접 검증한 것만 발견으로 올렸다.

| 교차 검토 항목 | 판정 | 반영 |
|---|---|---|
| 코어 덤프 소스 보기 임의 파일 읽기 | **확인**(코드) | S1-007 |
| 퍼센트 인코딩 CSRF 우회 | **확인**(정적 증명 + 방화벽 실측) | S1-008 |
| `scpTempDir` 의 `'` 미이스케이프 셸 주입 | **확인**(코드) | S1-001 두 번째 경로 |
| `application.properties` 줄 주입 | **확인**(코드 + 운영 로그의 대상 파일) | S1-009 |
| 인증 전 multipart 파싱 | 코드 경로 확인, 운영 시험 안 함 | S1-010(잠정) |
| IP 헤더 신뢰 | **확인**(코드) | S1-011 |
| RAG 코퍼스 GET 내보내기 USER 개방 | **확인**(코드) | S1-002 확장 |
| MAT HTML 원문 응답 | 코드 확인, MAT 이스케이프는 미확인 | S1-012(잠정) |
| `/error` 행 CSRF 값 | **맞다** — 외부 직접 `POST /error` 는 REQUEST 디스패치라 보호 | CSV 정정 |
| 영속 데이터(DB·설정)를 거치는 흐름을 호출 그래프가 놓침(서버 등록 → 자동 스캔 명령) | 맞다 — 방법의 한계 | CSV `notes`, 1절 한계 |
| HEAD 로 상태 변경 GET 실행 | 맞다(Spring MVC 기본 동작) | S1-003 |
| `GlobalExceptionHandler`(`:30~45`)가 `IllegalArgumentException` 메시지를 400 본문에 그대로 반환 | 추정 | S6 로 넘김 |
| DB 장애 화면(`DbAwareErrorController.java:87`)이 익명 요청에도 예외 문구(최대 200자)를 표시 | 추정 | S6 로 넘김 |
| DB 연결 시험(`POST /api/settings/database/test`, ADMIN)이 host·port·database 를 JDBC URL 에 그대로 조립 — 임의 접속·드라이버 옵션 주입 | 추정(ADMIN 전용) | S5 로 넘김 |
| Spring Session JDBC 의 JDK 역직렬화 — DB 쓰기 권한이 있으면 앱 프로세스(root)에서 코드 실행 | 추정(라이브러리 기본 동작) | S5·S6 로 넘김(DB 계정 권한·같은 서버의 다른 DB) |
| 누수 규칙 정규식(`LeakSuspectAdvisor.java:98`)에 실행 시간 제한이 없다(LLM Guard 는 있음) | 추정(ADMIN 입력) | S7 로 넘김 |
| 로그 위조 — `%msg` 가 개행을 이스케이프하지 않는다(`ServerController.java:134` 등) | 추정 | S6 로 넘김 |
| gdb 자동 로드 차단이 배포판 safe-path 에만 의존(`set auto-load off` 없음) | 추정 | S4(H8) |
| 업로드·원격·LLM 응답의 첫 파서 목록 | 참고 | 5절 신뢰 경계와 S3·S4·S8 의 출발점 |
| 누락 없음 확인: view controller·websocket·조건부 컨트롤러·서블릿 필터 없음, 정적 리소스는 JAR 안 classpath 뿐, `@ModelAttribute` 2종은 요청을 읽지 않음, 대소문자·끝 슬래시·`/**` 판정 오류 없음 | 양호 | 4.8 |

## 7. 다음 단계로 넘기는 것 · 남은 확인

| 받는 단계 | 항목 |
|---|---|
| **S4(최우선)** | S1-001 셸 명령 주입 확정(host·sshUser, scpTempDir, 원격 명령 큰따옴표 안 `$()` 의 로컬 확장, `dumpPath`·`coreDumpPath`·`gcLogPath`), H7·H8(auto-load)·H4 |
| **S3(최우선)** | S1-007 임의 파일 읽기 재현(무해 파일)·조치안 |
| S2 | S1-002 인가 공백(설정 2건·RAG 코퍼스 GET), S1-003 상태 변경 GET(HEAD 포함), S1-004 CSRF 면제 범위, **S1-008 인코딩 우회 재현(관리자 세션)**, S1-011 IP 헤더(H15), S1-006 공유 자원 정책 확인, H9 소유자 검증(`owner_check` 열 '없음' 258행 중 상태 변경 행) |
| S3 | 파일명 검증 미호출 5행·`getName()` 의 `..` 경계, HTML 싱크 389곳 출처 판정, `th:utext` 6곳, JS 인라이닝 16개(H22), S1-012 MAT HTML 원문, sysroot tar 해제 가드, SQL 상수 연결 2곳 |
| S5 | trust-all 3곳 — 운영에서 동작하는 것은 ES 1곳(H5), DB 평문 연결·`allowLocalInfile`(S9-0-006), DB 연결 시험 URL 조립, 세션 JDK 역직렬화와 DB 계정 권한 |
| S6 | S1-005 감사 로그, S1-009 설정 파일 줄 주입·소스 트리 쓰기, 예외 메시지 노출 2곳, 로그 위조, S1-011 감사 IP 신뢰성, root 실행(H3) |
| S7 | S1-010 인증 전 multipart 파싱, gzip 압축 폭탄 상한, MAT 단독 쿼리 GET 반복 호출, 누수 규칙 정규식 실행 시간 제한 없음 |
| S8 | LLM 호출 행(`side_effects` 에 'LLM 호출') — 입력 점검 경로(`LlmGuardService.checkInput`) 대조 |
