# S2. 인증·인가·세션·계정 — 조사 결과

> 기간: 2026-12-13 · 대상 커밋: `7d1e45f` (v2.7.13, 운영 18080 배포본과 같음) · 기준: 행안부 1-11 · 2-1 · 2-2 · 2-9 · 2-16, KISA 웹 항목(인증·세션·권한)
> 상태: **완료** · 조치(2026-12-13, 18:20 운영 반영): S2-001 · S2-002 · S2-004 · S2-011 — 7절 · 2차 조치(2026-12-13, 12-14 00:12 운영 반영 v2.7.14): S2-005 · S2-006(Secure, properties 전용) · S2-007 · S2-008 · S2-009 — 8절 · 3차(12-14): S2-006 동시 로그인 토글 — 9절 · 4차(12-19): **S2-006 나머지(유효 시간 분 단위·승격 시 세션 ID 회전) — 10절**

## 1. 수행한 범위와 방법

| 계획 항목 | 한 것 | 하지 못한 것과 이유 |
|---|---|---|
| 1 CSRF | 현재 `SecurityConfig` 로 엔드포인트 표를 다시 만들어 상태 변경 행의 CSRF 판정을 다시 셌다. 운영 `GET /login` 의 쿠키 속성을 실측했다. CORS 설정이 있는지 찾았다 | — |
| 2 수직 인가 | USER 가 호출할 수 있는 변경 API 119행을 성격별로 나눴다. 화면이 ADMIN 전용으로 잠근 기능(`th:if="${isAdmin}"`, 설정 화면 읽기 전용 모드)과 서버 규칙을 하나씩 맞대 봤다 | — |
| 3 수평 인가 | 소유자 필드가 있는 엔티티 10개를 찾고 조회·변경 경로의 소유자 확인을 추적했다 | 공유 자원 삭제의 '의도'는 사용자 결정이 필요하다(S1-006, 10절 결정 7) |
| 4 인증 강도 | 비밀번호 정책, 잠금 정책 기본값·운영값, 관리자 OTP 정책, 기본 admin 계정, 로그인 실패 응답, 계정 신청 API | 운영 DB 에서 OTP 미등록 계정 수는 세지 않았다(DB 접속 정보를 다루지 않으려고) |
| 5 세션 | 쿠키 속성, 세션 ID 회전, 유효 시간, 계정 상태 변경 시 세션 무효화, 로그아웃, 동시 세션 | — |
| 6 부분 인증 경계 | `ROLE_PRE_AUTH`·`ROLE_PWD_EXPIRED` 로 닿는 경로를 모두 뽑고 컨트롤러 가드를 추적했다 | — |
| 7 OTP | seed 생성, 비교, 재사용 방지, 잠금, 등록 단계 | — |
| 8 SSO 스텁 | 코드 추적 + 운영 실측(비인증 GET) | — |

**검증용 계정 3개 승인은 사용자 결정으로 보류했다(12-13).** 그래서 로그인한 상태의 운영 시험은 하지 않았다. 대신 다음 두 가지로 증명했다.
- **스크래치 MockMvc 프로그램** — 운영과 같은 `SecurityConfig` 필터 체인에 같은 경로의 더미 컨트롤러를 붙여 실행했다. 세션에 인증 정보와 CSRF 토큰을 직접 넣었고, 토큰은 운영과 같은 `XorCsrfTokenRequestAttributeHandler` 로 가렸다. 저장소에는 넣지 않았다(조치 단계에서 회귀 테스트로 옮길 수 있다).
- **운영 비인증 GET 3종** — 2026-12-13 16:34 KST, 출발지 `127.0.0.1`(서버 자신, 호스트 주소 192.168.56.4). `GET /login`, `GET /sso/login`, `GET /sso/callback?code=x&state=y`, `GET /api/system/status`. 상태를 바꾸는 요청은 보내지 않았다.

**엔드포인트 표 재생성.** S1 표(`data/endpoints.csv`, 331행)는 12-12 조치 전 상태다. 같은 생성기에 현재 인가 규칙(`scp-temp-dir`·`mat/heap`·RAG 코퍼스 ADMIN)과 CSRF 규칙(변경 메서드 전부 + 상태 변경 GET 6종)을 넣어 다시 뽑았다. 결과는 332행(`POST /api/settings/client-ip` 추가)이고, 인가가 바뀐 행은 S1-002 조치 5행뿐이다. 판정을 붙여 **`data/authz-matrix.csv`** 로 남겼다(역할 × 엔드포인트 × 기대·실제·판정·발견 ID).

## 2. 요약

| 등급 | 건수 | 발견 |
|---|---:|---|
| 상 | 0 | — |
| 중 | 4 | S2-001 화면상 관리자 전용인 '전체 분석 결과 삭제'를 USER 가 실행 · S2-002 계정 비활성·삭제·강등·비밀번호 변경 뒤에도 기존 세션 유지 · S2-003 USER 비밀번호 무제한 대입 + OTP 미등록 계정은 공격자가 OTP 를 등록 · S2-004 기록 삭제가 다른 사용자의 비공개 AI 채팅까지 지운다 |
| 하 | 7 | S2-005 로그인 실패 응답으로 잠긴·비활성 계정 확인 · S2-006 세션 설정(3시간·동시 세션 무제한·승격 시 ID 유지) · S2-007 기본 관리자 비밀번호를 로그에 평문 기록 · S2-008 비밀번호 재사용 제한 없음 · S2-009 계정 신청 API 전역 상한·길이 검사 없음 · S2-010 로그인한 세션으로 현재 비밀번호 무제한 대입 · S2-011 삭제한 사용자명을 다시 만들면 채팅·메모 이력을 물려받음 |
| 정보 | 2 | S2-012 2차 인증 'SSO' 모드는 지금 비밀번호 한 겹이다 · S2-013 기타(OTP 동시 제출 경합 추정, 접근 로그의 `_csrf`, `GET /api/history` 의 지운 파일 기록, 계정 이름 선점) |
| 정책 결정 필요 | 21행 | S1-006 남이 올린 파일·결과 삭제와 원격 서버 관리가 USER 권한이다 |
| 양호 | 4절 | CSRF 전 경로 보호, ADMIN 규칙, 채팅·메모·비교 이력의 소유자 확인, 부분 인증 경계, OTP 구현, SSO 스텁 |

**인가 행렬 판정(332행):** 일치 150 · 설계상 공유로 일치 157 · **불일치 2**(S2-001) · **부분 불일치 2**(S2-001 · S2-004 · S1-006) · **정책 결정 필요 21**(S1-006).

**가설 판정:** H1 반증 유지(12-12 조치 후 회귀 없음) · H2 확인(사용자 결정으로 제외, USER 쪽은 S2-003 으로 분리) · H9 확정(소유자 검사가 없는 행 대부분은 설계상 공유, 삭제 21행은 정책 결정 필요) · H15 확정 — 하(S2-009).

## 3. 발견 사항

### S2-001 [중·확인(MockMvc)] 화면상 관리자 전용인 '전체 분석 결과 삭제'를 USER 가 서버에서 실행한다
- 기준: 행안부 2-2 부적절한 인가 · OWASP A01(Broken Access Control) · KISA 웹 '불충분한 권한 검증'
- 위치:
  - `controller/HeapHistoryApiController.java:455` `POST /api/results/clear`·`/api/cache/clear` → `service/HeapDumpAnalyzerService.java:2784` `clearCache` 를 모든 결과 키에 대해 부른다.
  - `config/SecurityConfig.java:106-143` 에 이 경로의 ADMIN 규칙이 없어 `anyRequest().hasAnyRole("ADMIN","USER")` 로 떨어진다.
  - 화면: `templates/settings.html:696` 'Clear All Results' 버튼. USER 에게는 `applyReadOnlyMode`(1534~1553)가 버튼을 끄고 "관리자만 변경 가능" 을 띄운다.
  - 같은 유형(부분): `templates/files.html:808·868·902·946` 의 '기록 영구 삭제 (관리자)' — 이미 지운 파일의 분석 기록을 지우는 버튼을 ADMIN 에게만 보인다. 서버(`HeapDumpViewController.java:712` `POST /history/delete/{f}`, `HeapHistoryApiController.java:138` `POST /api/history/bulk-delete`)는 파일이 지워졌는지와 역할을 보지 않는다.
- 내용: USER 는 설정 화면에서 이 버튼을 누를 수 없다. 하지만 같은 출처에서 토큰과 함께 `POST /api/results/clear` 를 보내면 실행된다. `clearCache` 는 메모리 캐시만이 아니라 **결과 디렉터리(MAT 산출물 ZIP·`.index`·`.threads`)와 DB 의 상세 결과·dominator refs 를 지운다.** 요청 한 번으로 모든 힙 덤프의 분석 결과가 사라진다.
- 근거(MockMvc, 실제 필터 체인):

  | 요청 | 결과 |
  |---|---|
  | USER 세션 + 토큰 `POST /api/results/clear` | **200** (컨트롤러 도달) |
  | USER 세션 + 토큰 `POST /api/cache/clear` | **200** |
  | USER 세션 + 토큰 `POST /history/delete/x.hprof?deleteHeapDump=true` | **200** |
  | USER 세션 + 토큰 `POST /api/history/bulk-delete` | **200** |
  | 대조: USER 세션 + 토큰 `POST /api/settings/compress` | 403 FORBIDDEN |
  | 대조: 익명 `POST /api/results/clear` | 401 SESSION_EXPIRED |

- 전제 조건·영향: 로그인한 USER 면 된다. 원본 덤프(`dumpfiles/`)는 남으므로 재분석으로 되살릴 수 있다. 다만 대형 덤프는 MAT 파싱에 17분이 걸린 사례가 있고(`project_mat_parse_regression`), 재분석 전까지 결과 화면·비교·AI 인사이트 근거가 비어 업무가 멈춘다. 감사 로그는 남는다(`[ClearResults] action=clear-all-results … by=`). CSRF 는 막혀 있어 다른 사이트에서 유도할 수는 없다.
- 점검 도구 지적 가능성: **높음.** 수직 권한 진단은 화면에서 비활성인 기능을 낮은 권한으로 직접 호출해 보는 방식이다.
- 조치 방향(안): `SecurityConfig` 에 `POST /api/results/clear`·`/api/cache/clear` 를 ADMIN 규칙으로 추가한다. 기록 영구 삭제는 서비스에서 "파일이 이미 지워진 기록이면 ADMIN 만" 으로 막는다. `SecurityFilterChainTest` 에 USER 403 행을 더한다.
- 관련 가설: H9 · S1-006
- 상태: **조치됨(2026-12-13, 운영 반영)** — `SecurityConfig` ADMIN 규칙 + 핸들러의 지운 파일 기록 판정. 7절

### S2-002 [중·확인(코드 + MockMvc)] 계정을 비활성화·삭제·강등하거나 비밀번호를 바꿔도 기존 세션이 살아 있다
- 기준: 행안부 2-2 부적절한 인가 · OWASP A07(Identification and Authentication Failures) · KISA 웹 '불충분한 세션 관리'
- 위치:
  - `service/UserService.java:132` `updateUser`(역할·활성 변경), `:148` `resetPassword`, `:199` `deleteUser`, `:239` `changeOwnPassword`
  - 호출부 `controller/AdminController.java:224`(수정)·`259`(비밀번호 수정)·`283`(비밀번호 초기화)·`321`(OTP 초기화)·`339`(삭제)
  - 세션을 끊는 코드는 `AdminController.java:558` `terminateOne`(관리자가 활성 세션 화면에서 수동으로 끊을 때)뿐이다. 계정 변경 경로에서는 부르지 않는다.
- 내용: Spring Security 는 로그인할 때 만든 `SecurityContext`(사용자명·권한)를 세션에 저장하고, 이후 요청마다 그것을 그대로 쓴다. 사용자 테이블을 다시 읽는 필터는 이 앱에 없다(`MultipartGuardFilter` 외 커스텀 필터 없음). 그래서 다음 경우에 기존 세션이 유휴 만료(3시간)까지, 계속 쓰면 그보다 오래 유지된다.
  - **비활성화·삭제된 사용자** — 계속 파일을 내려받고 지우고 AI 를 호출한다.
  - **ADMIN → USER 강등** — 세션에는 `ROLE_ADMIN` 이 남아 관리 기능을 계속 쓴다. 남은 세션으로 `PUT /api/admin/users/{자기 id}` 에 `role=ADMIN` 을 보내 **스스로 다시 올리거나** 새 관리자 계정을 만들 수 있다. 그러면 강등이 무효가 된다.
  - **관리자 '비밀번호 수정'·'초기화', 본인 비밀번호 변경, OTP 초기화** — 탈취가 의심돼 비밀번호를 바꿔도 공격자가 가진 세션은 끊기지 않는다. 접속 중 강제 변경 모달은 화면 쪽 차단일 뿐이라는 한계가 이미 문서에 있다(`AUTH_SECURITY.md` 비밀번호 초기화 절).
- 근거(MockMvc): 세션에 `ROLE_ADMIN` 이 저장돼 있고 사용자 서비스는 같은 사용자를 '비활성 USER' 로 돌려주게 해 두었다. `GET /api/admin/users` → **200**. 요청 중 `loadUserByUsername` 호출은 **0회**였다.
- 전제 조건·영향: 퇴사·권한 회수·계정 탈취 대응이 지연된다. 관리자가 활성 세션 화면(`/admin/users`)에서 수동으로 끊으면 막을 수 있다. 하지만 그 절차가 계정 변경 화면과 이어져 있지 않다.
- 점검 도구 지적 가능성: 중간. 진단 항목 '비밀번호 변경 후 기존 세션 유지'·'권한 변경 즉시 반영' 으로 수동 점검에서 자주 나온다.
- 조치 방향(안): 활성 끄기·삭제·역할 변경·비밀번호 수정·초기화·OTP 초기화 때 `FindByIndexNameSessionRepository.findByPrincipalName(username)` 으로 그 사용자의 세션을 모두 지운다(`terminateOne` 재사용). 본인 비밀번호 변경은 현재 세션만 남기고 나머지를 지운다. 감사 로그에 끊은 세션 수를 남긴다.
- 상태: **조치됨(2026-12-13, 운영 반영)** — `UserSessionService.terminateAllFor`, 경로 9개. 7절

### S2-003 [중·확인(설정 + 코드)] USER 계정 비밀번호를 횟수 제한 없이 대입할 수 있고, OTP 미등록 계정은 맞히는 순간 공격자가 OTP 를 등록한다
- 기준: 행안부 2-16 반복된 인증시도 제한 기능 부재 · 2-1 적절한 인증 없는 중요 기능 허용 · OWASP A07
- 위치:
  - 잠금 정책 기본값 `service/AccountLockPolicyConfigService.java:42` `lockoutEnabled = false`. **운영값도 `accountLockoutEnabled=false`**(`/opt/heapdumps/data/settings.json`, 12-13 확인).
  - `POST /login` 에 IP·계정 기준 속도 제한이 없다(`SecurityConfig.java:145-165`).
  - 1차 인증을 통과하면 OTP 미등록 계정은 `/login/otp/setup` 으로 간다(`TwoFactorAuthenticationSuccessHandler.java:66`). 그 세션이 새 seed 를 받아 등록한다(`TwoFactorController.java:100·132`, `TwoFactorService.enroll`).
- 내용:
  1. 공격자는 USER 사용자명 하나를 두고 비밀번호를 계속 시도한다. 잠금도 지연도 없다.
  2. 맞히면 응답이 갈린다(`/login/otp` 또는 `/login/otp/setup` 로 302, 틀리면 `/login?error=true`). 비밀번호를 맞혔는지 알 수 있다.
  3. 그 계정이 **OTP 를 아직 등록하지 않았다면**(계정 신청 승인 뒤 한 번도 로그인하지 않은 계정, 관리자가 OTP 를 초기화한 계정) 공격자가 자기 인증 앱으로 seed 를 등록하고 완전 인증된다. 원래 사용자는 다음 로그인 때 OTP 를 모른다.
  4. OTP 를 등록한 계정은 OTP 10회 실패 잠금이 막는다. 하지만 2의 '비밀번호 맞음' 신호는 남는다. 같은 비밀번호를 다른 사내 시스템에 쓰는 경우 그쪽 위험이 된다.
- 전제 조건·영향: 사내망에서 로그인 화면에 닿아야 한다. 대상 계정의 OTP 미등록 여부는 외부에서 알 수 없지만, 2의 302 대상으로 맞힌 뒤에 바로 드러난다. 운영 DB 의 미등록 계정 수는 세지 않았다.
- 덧붙임: `/login`·`/login/otp` 모두 시도 간격 제한이 없다. 실패할 때마다 `login_history` 에 한 행이 쌓이므로, 대입이 길어지면 DB 용량도 소모된다(DB 서버는 6개 DB 가 한 파티션을 함께 쓴다).
- H2 와의 관계: **H2(관리자 비밀번호 한 겹·잠금 꺼짐)는 사용자 결정으로 제외했다.** 이 항목은 USER 계정에 관한 것이다. 관리자 예외(`accountLockoutAdminExempt=true`)를 그대로 두고 USER 잠금만 켜도 해소된다.
- 점검 도구 지적 가능성: **높음**(로그인 반복 시도 제한은 기본 점검 항목).
- 조치 방향(안):
  - **운영 설정만으로 가능:** 계정 관리 → 설정 → Account Lockout Policy 를 켠다(임계 10, 관리자 예외 유지). 코드 변경이 없다. 남의 계정을 일부러 잠그는 방해가 생길 수 있으니 관리자 잠금 해제 절차를 함께 안내한다.
  - 코드: 잠금 정책 기본값을 켬으로 바꾼다. IP 기준 로그인 시도 제한(계정 신청과 같은 `RateLimiter`)을 더한다. 승인 직후 미등록 상태로 오래 두지 않도록 첫 로그인 기한이나 관리자 승인 시 등록 안내를 둔다.
- 관련 가설: H2(분리)
- 상태: **해소(2026-12-14, 운영 설정)** — 사용자가 계정 관리 → 설정 → Account Lockout Policy 를 켰다. 읽기 전용 확인: 운영 `settings.json` `accountLockoutEnabled=true`·`accountLockoutThreshold=10`·`accountLockoutAdminExempt=true`(12-14 11:13 변경). 코드 변경 없음. 승인 직후 OTP 미등록 상태로 오래 두지 않는 장치(첫 로그인 기한 등)와 IP 기준 로그인 시도 제한은 하지 않았다. 9절

### S2-004 [중·확인(코드)] 분석 기록을 지울 때 'AI 채팅도 삭제' 를 고르면 다른 사용자의 비공개 채팅까지 지운다
- 기준: 행안부 2-2 부적절한 인가 · OWASP A01(IDOR 계열)
- 위치: `controller/HeapDumpViewController.java:712` `POST /history/delete/{f}?deleteAiChat=true`, `controller/HeapHistoryApiController.java:138` `POST /api/history/bulk-delete` `{deleteAiChat:true}` → `service/HeapDumpAnalyzerService.java` `deleteHistory` → `aiChatMessageRepository.deleteByFilename`·`aiChatSessionRepository.deleteByFilename`(사용자 조건 없음)
- 내용:
  - AI 채팅 세션은 사용자별 비공개 자원이다. 조회·수정·삭제는 모두 `canAccess`(소유자 또는 ADMIN)를 거친다(`AiChatController.java:592`). USER 의 목록 조회도 본인 이름으로 고정한다.
  - 그런데 분석 기록 삭제의 'AI 채팅도 삭제' 선택(분석 이력 화면 삭제 모달 — USER 에게도 보인다)은 **그 파일에 연결된 모든 사용자의 채팅 세션과 메시지를 파일명만으로 지운다.**
  - USER 는 파일명 하나(목록에 다 보인다)로 다른 사람의 채팅 기록을 지울 수 있다. 내용을 읽지는 못한다.
- 판단: S1-006(공유 자원 삭제) 정책과 무관하게, 앱이 스스로 정한 '채팅은 본인 것' 규칙과 어긋난다. 그래서 정책 결정을 기다리지 않고 별도 발견으로 둔다.
- 점검 도구 지적 가능성: 중간(수평 권한 수동 점검)
- 조치 방향(안): USER 가 요청하면 본인 채팅만 지운다(`deleteByFilenameAndUsername`). 다른 사람 채팅까지 지우는 것은 ADMIN 만 허용한다. 화면 문구도 "내 AI 채팅" 으로 바꾼다.
- 상태: **조치됨(2026-12-13, 운영 반영)** — USER 는 본인 채팅만. 7절

### S2-005 [하·**조치됨** 2026-12-13 · 확인(MockMvc)] 로그인 실패 응답으로 잠긴 계정과 비활성 계정을 비밀번호 없이 알 수 있다
- 기준: 행안부 4-1 오류 메시지 정보노출 · KISA 웹 '계정 정보 노출(사용자 열거)'
- 위치: `config/SecurityConfig.java:150-163` 실패 처리기(`DisabledException`→`error=disabled`, `LockedException`→`error=locked`), `controller/AuthController.java:26-29` 문구. 판정 순서는 Spring 의 `DaoAuthenticationProvider` 가 **비밀번호 비교 전에** 잠금·활성을 검사하는 기본 동작이다.
- 근거(MockMvc, 틀린 비밀번호로 시도):

  | 사용자 | 결과 |
  |---|---|
  | 없는 계정 | `/login?error=true` |
  | 정상 계정 | `/login?error=true` |
  | 잠긴 계정 | **`/login?error=locked`** |
  | 비활성 계정 | **`/login?error=disabled`** |

- 내용: 정상 계정과 없는 계정은 구분되지 않는다(양호). 하지만 잠긴·비활성 계정은 비밀번호를 몰라도 존재와 상태가 드러난다. S2-003 의 잠금을 켜면 '잠김' 응답이 늘어나 열거 범위도 넓어진다.
- 점검 도구 지적 가능성: 중간
- 조치 방향(안): 비밀번호가 맞았을 때만 잠김·비활성 문구를 보인다. 틀렸으면 같은 `error=true` 로 보낸다(실패 처리기에서 `BadCredentials` 와 같은 응답으로 합치고, 잠김·비활성 안내는 비밀번호 검증 뒤로 옮긴다).
- 상태: **조치됨(2026-12-13, 사용자 결정 — 비밀번호가 맞을 때만 잠김·비활성 표시)** — 8절

### S2-006 [하·**조치됨** 2026-12-13·12-14·12-19 · 확인(설정·코드·실측)] 세션 설정 — 유효 3시간, 동시 세션 무제한, 2차 인증 승격 때 세션 ID 유지
- 기준: KISA 웹 '불충분한 세션 관리' · OWASP A07
- 내용:
  - **유효 시간 3시간** — `application.properties:11` `server.servlet.session.timeout=3h`, 운영 `settings.json` `sessionTimeoutHours=3`. `AUTH_SECURITY.md:17` 은 "무동작 만료 60분" 이라고 적고 있어 문서와 다르다. 클라이언트 쪽 유휴 판정(`session-timeout.js`)도 같은 값을 따른다.
  - **동시 세션 제한 없음** — `sessionManagement().maximumSessions` 설정이 없다. 한 계정이 여러 곳에서 동시에 로그인할 수 있고, 새 로그인이 옛 세션을 밀어내지도 않는다.
  - **세션 ID 회전** — 1차(ID/PW) 로그인 때는 Spring 기본값(`changeSessionId`)으로 바뀐다(양호). OTP 통과·비밀번호 강제 변경 뒤 완전 인증으로 올라갈 때는 바뀌지 않는다(`TwoFactorService.java:188`·`264`, 활성 세션 매칭을 위해 의도한 것). 1차 단계에서 이미 바뀐 ID 라 고정 공격의 실익은 작다.
  - **쿠키** — 운영 실측 `SESSION=…; Path=/; HttpOnly; SameSite=Lax`. `Secure` 가 없다. 평문 HTTP 운영(H11)과 묶어 S5 에서 다룬다.
- 점검 도구 지적 가능성: 높음(유효 시간·`Secure`), 중간(동시 세션)
- 조치 방향(안): 유효 시간을 사내 기준에 맞춰 줄이고 문서를 고친다. 동시 세션은 정책을 정한 뒤 `maximumSessions` 로 묶는다. 승격 시 회전은 `login_history` 의 세션 ID 를 함께 갱신하면 가능하다.
- 상태: **일부 조치(2026-12-13)** — 사용자 지시로 **Secure 속성만** 넣었다. `application.properties` `security.session.secure-cookie` 로만 정하고 기본은 false(http 로 접속하는 이 서버·사내망에서 항상 붙이면 로그인이 막힌다). 화면 스위치는 위험 부담이 커서 두지 않는다(사용자 결정). **2026-12-14 동시 세션** — 사용자 지시로 계정 관리 → 설정에 '동시 로그인 제한' 토글을 넣었다(기본 꺼짐, 켜면 새 로그인이 옛 세션을 끊음). 9절. 유효 시간·승격 시 ID 회전은 그대로다. 8절
  **2026-12-19 나머지 조치** — 유효 시간을 **분 단위(10·20·30분, 1~6시간)**로 고르게 하고 기본값을 30분으로 했다(상한 6시간 유지 — 사용자 결정, 운영값 3시간은 그대로이며 관리자가 낮춘다 — 줄이면 열린 세션에도 바로 적용된다). OTP 통과와 강제 비밀번호 변경 뒤 승격 때 **세션 ID 를 바꾸고** 로그인 기록을 새 ID 로 옮긴다. 10절

### S2-007 [하·**조치됨** 2026-12-13 · 확인(코드)] 기본 관리자 계정의 초기 비밀번호를 로그에 평문으로 남기고, 첫 로그인 때 변경을 강제하지 않는다
- 기준: 행안부 2-5 암호화되지 않은 중요정보(로그 평문) · KISA '초기 비밀번호 변경 강제'
- 위치: `service/UserService.java:35-52` `initDefaultAdmin`
- 내용: `admin` 이 없고 `HEAP_ADMIN_DEFAULT_PASSWORD` 가 비어 있으면 UUID 를 만들어 **WARN 로그에 그대로 쓴다.** 로그 파일 `logs/heapdump-analyzer.log` 의 권한은 `644` 라 같은 호스트의 다른 계정도 읽는다. 만든 계정에 `password_change_required` 를 켜지 않아, 그 값으로 계속 쓸 수 있다.
- 전제 조건·영향: **새로 설치할 때만** 해당한다(운영 서버는 이미 `admin` 이 있다). 사내망 이관·k8s 신규 설치가 해당한다.
- 점검 도구 지적 가능성: 중간(로그 내 비밀번호 패턴)
- 조치 방향(안): 생성 시 `passwordChangeRequired=true` 를 켜 첫 로그인에서 바꾸게 한다(기존 게이트 재사용). 비밀번호는 로그 대신 권한 600 파일 하나에 쓰거나 콘솔에만 찍는다.
- 상태: **조치됨(2026-12-13)** — 8절

### S2-008 [하·**조치됨** 2026-12-13 · 확인(코드)] 비밀번호 재사용 제한이 직전 1개뿐이다
- 기준: 행안부 2-9 취약한 비밀번호 허용 · KISA 비밀번호 관리
- 위치: `service/UserService.java:67-80` `validatePassword`(8자 이상, 영문·숫자·특수문자 각 1개 — 양호), `:249` 현재 비밀번호와 같은지만 검사한다.
- 내용: 이전에 쓴 비밀번호로 번갈아 돌아갈 수 있다(A→B→A). 사용자명이 들어간 비밀번호도 막지 않는다. 만료 정책(`passwordExpiryDays`)은 운영에서 꺼져 있다(0).
- 점검 도구 지적 가능성: 중간(정책 점검표 항목)
- 조치 방향(안): 최근 N개 해시를 보관해 재사용을 막는다. 사용자명 포함을 거부한다. 만료 정책 사용 여부는 사내 기준을 따른다.
- 상태: **조치됨(2026-12-13)** — 최근 5개(지금 것 포함) 재사용 금지 + 사용자명 포함 금지. 만료 정책 사용 여부는 그대로(운영 0). 8절

### S2-009 [하·**조치됨** 2026-12-13 · 확인(코드)] 계정 신청 공개 API — 전역 상한과 길이 검사가 없다 (H15)
- 기준: KISA 웹 '자동화 공격' · OWASP API4(제한 없는 자원 소비)
- 위치: `controller/AccountRequestController.java:35` `RateLimiter(5, 60_000)`(IP 당 분당 5건), `service/AccountRequestService.java:38-64`
- 내용:
  - IP 당 분당 5건은 지켜진다(12-12 S1-011 로 헤더 위조 우회도 닫혔다). 하지만 전역 상한이 없다. 여러 주소에서 보내거나 하루 내내 보내면 대기 신청이 쌓여(IP 하나에 하루 7,200건) 관리자 신청 탭이 묻힌다.
  - `displayName`·`reason` 길이를 코드에서 검사하지 않는다. DB 열 길이(100·500)를 넘으면 저장 예외가 일반 오류(400 "신청 처리 중 오류")로 바뀐다. 서버 오류 로그가 쌓이는 것 외의 피해는 없다.
  - **양호한 점:** 이미 있는 사용자명·대기 중 사용자명이어도 같은 성공 응답을 준다. bcrypt 인코딩을 존재 확인 **앞**에서 해서 응답 시간도 같다. 사용자명 형식(3~50자, `[A-Za-z0-9_.-]`)·비밀번호 정책은 검사한다.
- 조치 방향(안): 대기 신청 총량 상한(예: 50건)과 같은 사용자명 재신청 쿨다운을 둔다. 길이를 컨트롤러에서 먼저 검사해 명확한 메시지를 준다.
- 상태: **조치됨(2026-12-13)** — 대기 총량 상한 50 + 길이·제어 문자 검사. 같은 사용자명 재신청 쿨다운은 두지 않았다. 8절

### S2-010 [하·확인(코드)] 로그인한 세션으로 현재 비밀번호를 횟수 제한 없이 대입할 수 있다
- 기준: 행안부 2-16 반복된 인증시도 제한 기능 부재
- 위치: `service/UserService.java:239` `changeOwnPassword`, `:264` `resetOwnOtp` — 현재 비밀번호가 틀려도 실패 횟수를 세지 않는다. 입구는 `POST /api/account/password`·`POST /api/account/otp-reset`(`AccountController.java:144·170`)이다.
- 내용: 세션 쿠키만 가진 사람(자리 비운 PC, 세션 탈취)이 현재 비밀번호를 계속 대입할 수 있다. 맞히면 비밀번호를 바꾸고 OTP 를 초기화한 뒤 자기 기기로 다시 등록해 계정을 영구히 가져간다. 실패는 WARN 로그에만 남는다(`[Account] action=password-change result=FAIL`). S2-002(세션이 끊기지 않음)와 겹치면 원래 사용자가 비밀번호를 바꿔도 막지 못한다.
- 전제 조건·영향: 먼저 유효한 세션이 있어야 한다. bcrypt 비교가 시도마다 수십 ms 걸려 대입 속도는 제한적이다.
- 조치 방향(안): 현재 비밀번호 실패를 세어 임계(예: 5회)에서 세션을 끊고 감사 로그를 남긴다. 로그인 잠금 정책(S2-003)의 카운터를 함께 쓸 수 있다.
- 상태: **조치됨(2026-12-23, 사용자 지시, v2.7.18 12-23 16:16 운영 반영)** — 한 세션에서 5번 틀리면 세션을 끊는다(비밀번호 변경·OTP 초기화 합산). AUTH_SECURITY.md 함정 130

### S2-011 [하·확인(코드)] 사용자를 지워도 사용자명에 묶인 데이터가 남아, 같은 이름으로 새 계정을 만들면 물려받는다
- 기준: 행안부 2-2 부적절한 인가 · 6-1 잘못된 세션에 의한 데이터 정보 노출(유사)
- 위치: `service/UserService.java:199` `deleteUser` — `users` 행만 지운다. AI 채팅(`ai_chat_session.username`), 메모 이력(`memo_history.username`), 비교 이력 실행자, 로그인 이력은 사용자명 문자열로 남는다(외래 키 없음).
- 내용: 삭제 뒤에는 `existsByUsername` 이 거짓이 되어 같은 이름으로 계정 신청(공개 API)이나 관리자 생성이 가능하다. 그 이름으로 승인되면 **이전 사용자의 비공개 AI 채팅과 메모 이력을 그대로 본다.** 퇴사자 이름을 외부인이 신청하는 경우가 대표적이다.
- 전제 조건·영향: 관리자가 같은 이름의 신청을 승인해야 한다. 관리자 화면은 그 이름이 예전에 쓰였는지 알려 주지 않는다.
- 조치 방향(안): 사용자 삭제 때 채팅·메모 이력을 함께 지우거나 익명화한다. 또는 지운 사용자명의 재사용을 막는다(삭제 대신 비활성 보관). 비교 이력·로그인 이력은 감사 목적이라 남기되 소유 판정에 쓰지 않는다.
- 상태: **조치됨(2026-12-13, 운영 반영)** — 사용자 삭제 시 채팅·메모 이력 함께 삭제(이름 재사용 금지는 하지 않음). 7절

### S2-012 [정보] 2차 인증 'SSO' 모드는 지금 비밀번호 한 겹이다
- 위치: `config/TwoFactorAuthenticationSuccessHandler.java:47-50`(OTP 모드가 아니면 1차 인증이 최종 완료), `controller/SsoController.java`(스텁 — `/sso/login`·`/sso/callback` 모두 `/login?ssoNotice=1` 로 되돌린다)
- 내용: 관리자가 2차 인증 방식을 `sso` 로 바꾸면 OTP 가 꺼지고, SSO 는 아직 연동 전이라 ID/PW 만으로 완전 인증된다. `sso` 모드는 Endpoint URL·Client ID·Secret 이 저장돼야 켜지므로 실수로 바뀌지는 않는다. **운영은 `otp` 모드라 해당 없다.**
- 조치 방향(안): SSO 구현 전에는 설정 화면에서 `sso` 를 고르지 못하게 하거나 "2차 인증이 꺼집니다" 경고를 띄운다.
- 상태: 정보

### S2-013 [정보] 기타 — 교차 검토에서 나온 낮은 위험 항목
- **OTP 동시 제출 경합(추정)** — `TwoFactorService.verifyOtp` 는 행 잠금 없이 읽고 `otp_last_used_step` 을 저장한다. 같은 코드를 거의 동시에 두 번 보내면 둘 다 통과할 수 있다. 같은 사람이 같은 PRE_AUTH 세션에서 보내는 경우라 실익은 거의 없다. 재현하지 않았다.
- **접근 로그의 `_csrf`** — EventSource 는 토큰을 쿼리로 보낸다(함정 102). 접근 로그 형식 `"%r"`(`application.properties:381`)에 그대로 남는다. 토큰은 세션에 묶여 있고 세션 쿠키는 로그에 없으므로, 로그만으로는 쓸 수 없다. 로그 파일 권한(S6)과 함께 본다.
- **`GET /api/history` 가 지운 파일의 기록도 돌려준다** — `HeapHistoryApiController.java:318` 은 역할을 보지 않는다. 화면(`/history`·`/files`)은 USER 에게 지운 파일 기록을 숨긴다(`isAdmin` 필터). 드러나는 것은 파일명·크기·상태 같은 메타데이터다.
- **계정 이름 선점** — 대기 중 신청이 있으면 같은 이름의 뒤 신청은 조용히 무시된다(존재를 숨기려는 의도, S2-009 양호 항목). 그래서 신입 예정자의 ID 를 남이 먼저 신청할 수 있다. 관리자가 승인 전에 신원을 확인하는 절차가 대책이다.

### S1-006 (정책 결정 필요) 남이 올린 파일·결과의 삭제와 원격 서버 관리가 USER 권한이다
S0 결정 7 에 따라 코드와 문서로 판단하고, 애매한 것만 묻는다.

- **설계상 공유로 판단한 것(157행):** 목록·결과 조회, 업로드, 분석·재분석·취소, 묶기, 메타데이터 편집, 알람 확인, AI 분석.
  - 근거 1: `/files`·`/history`·현황판이 업로더를 구분하지 않고 전체를 보여 준다. ADMIN 은 지운 파일의 기록까지 더 볼 뿐이다(`HeapDumpViewController.java:276`).
  - 근거 2: `uploadedBy` 는 엔티티 4종에 저장되지만 인가에는 쓰이지 않는 표시용 값이다.
- **애매해서 묻는 것(21행):** 다른 사람이 올린 덤프·코어 덤프·GC 로그·스레드 덤프의 **삭제**와 AI 인사이트 삭제(14행), 원격 서버 등록·변경·삭제·스캔·전송(7행).
  - 같은 앱 안에서 **비교 이력은 "본인이 실행한 것만 삭제(ADMIN 은 전부)"** 규칙이 있다(`ComparisonHistoryController.java:62-80`, 화면 `canDelete`). 덤프 삭제에는 같은 규칙이 없어 일관성이 없다.
  - 원격 서버 등록값은 ssh 로 운영 WAS 에 접속하는 데 쓰인다. S1-001 로 명령 주입은 막았지만, USER 가 접속 대상과 전송 경로를 바꿀 수 있다는 점은 그대로다.
- 결정에 따른 판정:
  - '팀 공용, 누구나 삭제 가능' 이면 → 정보(수용), 감사 로그만 유지
  - '본인 것만, ADMIN 은 전부' 이면 → **중**(수평 권한 21행), 비교 이력과 같은 방식으로 조치

## 4. 양호·해당 없음 (근거 포함)

**CSRF (H1 회귀 확인)**
- 상태 변경 207행 중 변경 메서드 171행이 모두 '보호'다. 상태 변경 GET 6행은 토큰을 요구한다. 면제는 ERROR 디스패치 8행(DB 장애 표시)뿐이다.
- 나머지 22행은 GET 의 부수 쓰기다(화면 렌더 중 캐시 저장, PDF 생성, 지연 이관). 작업을 시작하지 않으므로 다른 사이트에서 링크로 열게 해도 피해자가 조회하는 것과 같다(S1-003 판정 유지).
- CORS 설정(`CorsConfiguration`·`@CrossOrigin`·`addCorsMappings`)이 없다. 다른 출처의 스크립트는 응답을 읽지 못한다.
- 로그인 폼 자체도 CSRF 토큰을 요구한다(Spring 기본). 매처가 디코딩한 경로로 비교해 인코딩 우회가 없다(S1-008 조치, `SecurityFilterChainTest`).

**수직 인가**
- `/admin/**`·`/api/admin/**` 는 ADMIN 이다. 계정·신청·LLM Guard 컨트롤러는 `@PreAuthorize("hasRole('ADMIN')")` 를 함께 단다.
- `/api/settings/**` 는 POST 만 ADMIN 규칙인데, 이 아래에 PUT·DELETE·PATCH 매핑이 없다(재생성 표로 확인). 그래서 공백이 아니다.
- 역할 지정은 ADMIN 경로에서만 일어난다(신청 승인의 `role`, 사용자 수정). 공개 신청 API 는 역할을 받지 않는다.

**수평 인가**
- AI 채팅 세션 조회·수정·삭제·메시지 저장·스트림 5경로는 `canAccess`(소유자 또는 ADMIN, `AiChatController.java:592`)를 거친다. S1 표의 '없음' 2행은 생성기 오검출이라 행렬에서 고쳤다.
- 메모 이력은 `findByIdAndUsername` 으로 조회해 남의 ID 를 넣어도 404 다(`MemoHistoryService.java:176`).
- 계정 자기서비스(`/api/account/**`)는 세션 사용자명만 쓴다. 본인 OTP 초기화와 비밀번호 변경은 현재 비밀번호를 확인한다.

**부분 인증 경계**
- `ROLE_PRE_AUTH`·`ROLE_PWD_EXPIRED` 로 닿는 곳은 `/login/otp`·`/login/otp/setup`·`/login/password` 와 익명 허용 경로뿐이다(`anyRequest().hasAnyRole("ADMIN","USER")`).
- 각 컨트롤러 가드가 단계를 다시 확인한다. OTP 대기 상태로 `/login/password` 에 가면 `/` 로 돌려보내 비밀번호 변경으로 OTP 를 건너뛸 수 없다(`PasswordChangeController.java` `guard`). 이미 등록한 계정은 `/login/otp/setup` 에서 다시 등록하지 못한다(`TwoFactorController.java:107·137`). 현재 비밀번호 없이 바꾸는 경로는 초기화 표시를 DB 에서 다시 확인한다(함정 93).

**OTP**
- seed 는 `SecureRandom` 160비트다(`TotpUtil.java:35`). 비교는 `MessageDigest.isEqual` 로 상수 시간이다. 허용 오차는 ±1 스텝이다.
- `otp_last_used_step` 으로 재사용을 막는다. USER 는 10회 연속 실패 시 잠긴다. seed 복호화가 실패하면 미등록으로 떨어지지 않고 거부한다(fail-closed).

**SSO 스텁**
- `/sso/callback` 은 어떤 입력에도 인증을 만들지 않는다. 운영 실측 `GET /sso/callback?code=x&state=y` → 302 `/login`(12-13 16:34, otp 모드).

**세션·로그아웃**
- 1차 로그인 시 세션 ID 를 바꾼다. 로그아웃은 POST + CSRF 이고 세션을 무효화한다. 비인증 `/api/**` 는 401 JSON 이다(실측 `GET /api/system/status` → 401).

**제외(사용자 결정, 12-12):** H2 — 관리자는 OTP 면제(`twoFactorAdminPolicy=exempt`)이고 잠금도 예외다. 참고로 기본 정책 `enforce_no_lock` 은 관리자 OTP 실패를 무제한 허용한다(`HeapDumpConfig.java:312`). H3 — root 실행.

## 5. 다음 단계로 넘기는 것 · 남은 확인

| 받는 단계 | 항목 |
|---|---|
| S5 | 쿠키 `Secure` 없음·평문 HTTP(H11), 세션 저장소 직렬화와 DB 계정 권한 |
| S6 | `AUTH_SECURITY.md:17` 세션 60분 표기 정정, 로그 파일 권한 644(S2-007 과 함께)·접근 로그의 `_csrf` 쿼리(S2-013). 세션 종료 수 감사 로그는 S2-002 조치로 남는다(`[Session] action=terminate-user … terminated=`) |
| S7 | 계정 신청 대기 건수 상한(S2-009), PDF 생성 GET 반복 호출 |
| S10 | 검증용 계정이 승인되면 S2-001·S2-002·S2-005 를 운영에서 재현한다(현재는 MockMvc 증명) |
| S11 | S2-001~013 우선순위, S1-006 결정 반영. 인가 회귀 테스트는 S2-001·002·004·011 조치 때 추가했다(7절) |
| 사용자 결정 | S1-006 공유 자원 삭제 정책. ~~S2-003 잠금 정책을 운영에서 켤지~~ — 12-14 켬(9절) |

## 6. AI 교차 검토

독립 에이전트 1회(코드만 읽기, 운영·DB 요청 금지, 앞선 결론을 알려 주지 않음). 9개 묶음을 받아 하나씩 코드로 확인했다.

| 교차 검토 항목 | 판정 | 반영 |
|---|---|---|
| 'Clear All Results' 화면 전용 차단 — 상 | 확인. 등급은 **중 유지**: 원본 덤프로 재분석해 되살릴 수 있고, 로그인한 USER 만 할 수 있고, 감사 로그가 남는다 | S2-001 |
| 기록 삭제가 모든 사용자의 AI 채팅을 지움 · 관리자 영구 삭제 화면 전용 | **새로 확인** — 채팅 삭제는 앞선 조사에서 놓쳤다 | **S2-004 신규**, S2-001(영구 삭제) |
| 권한 변경 뒤 세션 유지 — 강등된 관리자가 스스로 다시 올라감 | 확인. 재상승 시나리오를 더했다 | S2-002 |
| 무차별 대입 방어 없음(특히 관리자 OTP) | USER 쪽은 S2-003. 관리자 OTP 무제한은 H2 제외 범위라 4절 '제외' 에 남김. `login_history` 증가는 S2-003 에 덧붙임 | S2-003 |
| 잠김·비활성 계정 노출 | 확인(MockMvc 와 같은 결론, Spring 7.1.3 클래스로도 확인했다고 보고) | S2-005 |
| 세션으로 현재 비밀번호 무제한 대입 | **새로 확인** | **S2-010 신규** |
| 삭제한 사용자명 재사용 시 데이터 승계 | **새로 확인** | **S2-011 신규** |
| 계정 이름 선점 | 정보로 낮춤(관리자 승인 절차가 막는다) | S2-013 |
| OTP 동시 제출 경합 · 승격 시 ID 유지 · Secure 쿠키 · 기본 관리자 비밀번호 로그 · `_csrf` 접근 로그 · `/api/history` 지운 기록 · SSO 모드 | 대부분 앞선 조사와 같다. 새 것은 `_csrf` 로그·`/api/history`·OTP 경합(추정) | S2-006·007·012·013 |

교차 검토가 '안전' 으로 본 항목(부분 인증 격리, 초기화 경로 DB 재판정, 관리자 API 이중 보호·일괄 대입 없음, 채팅·메모·비교 이력 소유자 검사, LLM Guard 로그 보호, TOTP 구현, OTP 등록 바꿔치기 불가, 로그인 세션 고정 보호, 로그아웃, 디코딩 경로 CSRF, 오픈 리다이렉트 없음, 계정 신청 열거 방지, ClientIp, 관리자 화면 출력 이스케이프, SSO 스텁)은 4절과 일치한다. 새로 더한 양호 근거는 두 가지다. 로그인 성공 뒤 항상 `/` 로 가서 오픈 리다이렉트가 없다. 관리자 화면이 신청자가 넣은 값(사용자명·표시 이름·사유·UA)을 `escHtml` 로 출력한다.

## 7. 조치 (2026-12-13, 사용자 지시 · 18:20 운영 반영, 2.7.13)

사용자 지시: "S2-001은 관리자만 수행할 수 있도록 하세요. S2-002, S2-004 개선 진행하세요. 사용자를 삭제시 이전채팅, 메모 이력을 같이 삭제하도록 개선하세요." 버전은 그대로(2.7.13)이고 같은 날 18:20 운영 재기동으로 반영했다. `mvn test` 1548건 통과(새 25건).

| 발견 | 조치 | 파일 | 회귀 테스트 |
|---|---|---|---|
| S2-001 | `POST /api/results/clear`·`/api/cache/clear` 를 ADMIN 규칙에 넣었다. 지운 파일 기록의 영구 삭제는 URL 이 일반 삭제와 같아 핸들러가 판정한다 — USER 인데 덤프가 목록에 없으면(`isDumpFilePresent`, 파일 목록의 '삭제됨' 판정과 같은 기준) 지우지 않는다. 일괄 삭제는 그 파일만 `failed` 로 넣고 나머지를 계속한다 | `SecurityConfig` · `HeapDumpViewController.deleteHistory` · `HeapHistoryApiController.bulkDeleteHistory` · `HeapDumpAnalyzerService.isDumpFilePresent/presentDumpFileNames` | `SecurityFilterChainTest.clearAllResults`(퍼센트 인코딩 포함) · `HistoryDeleteScopeTest` |
| S2-002 | 새 `UserSessionService` — `terminateAllFor(username, keepSessionId, reason, by)` 가 `SPRING_SESSION.PRINCIPAL_NAME` 으로 세션을 찾아 지운다. 관리자: 역할 변경(승격 포함)·비활성화·비밀번호 수정·초기화·OTP 초기화·삭제. 본인: 비밀번호 변경·OTP 초기화·강제 변경 화면(지금 세션은 남긴다). 자기 역할을 바꾼 관리자는 지금 세션까지 끊는다. 세션 삭제가 실패해도 계정 변경은 되돌리지 않고 -1 + WARN. 활성 세션 화면의 단건·일괄 종료도 같은 서비스로 옮겼다 | `UserSessionService`(신규) · `AdminController` · `AccountController` · `PasswordChangeController` | `UserSessionServiceTest` 7 · `AccountChangeSessionTerminationTest` 11 · `PasswordResetRequiredTest` 보강 |
| S2-004 | `deleteHistory` 에 `chatOwner` 인자를 더했다. USER 요청은 본인 이름(그 파일의 본인 채팅만), ADMIN 은 `null`(전체). 저장소에 `deleteByFilenameAndUsername` 추가. 기록 삭제 모달 설명을 역할별로 나눴다 | `HeapDumpAnalyzerService.deleteHistory` · `AiChatSessionRepository` · `AiChatMessageRepository` · `history.html` | `HistoryDeleteScopeTest` |
| S2-011 | `UserService.deleteUser` 가 한 트랜잭션에서 채팅 메시지 → 채팅 세션 → 메모 이력 → 계정 순으로 지우고 건수를 돌려준다(감사 로그에 남김). 로그인 이력·민감정보 탐지 이력·계정 신청 기록은 감사 기록이라 남긴다. 지운 이름의 재사용 금지는 하지 않았다 | `UserService` · `MemoHistoryService.deleteAllOfDeletedUser` · 저장소 `deleteAllByUsername` | `UserDeleteCascadeTest` 3 |

**같이 바뀌는 동작(사용자 안내 필요):**
- 관리자가 사용자의 역할을 바꾸거나(USER → ADMIN 승격도) 비밀번호·OTP 를 초기화하면 그 사용자는 즉시 로그아웃된다. 승격된 권한은 다시 로그인해야 생긴다.
- 본인 비밀번호·OTP 를 바꾸면 다른 PC·브라우저의 세션이 끊긴다.
- USER 가 'AI Chat 기록도 함께 삭제' 를 골라도 다른 사용자의 채팅은 남는다.

**끊긴 이유 안내 (같은 날 사용자 지시로 추가):** 종전엔 끊긴 사용자가 "세션이 만료되어…" 를 보거나(배너 폴링) 문구 없이 로그인 화면으로 갔다(링크 클릭). 이제 사용자가 정한 문구 5종(역할 변경·비활성화·비밀번호 수정/초기화·OTP 초기화·삭제)을 보인다. 끊기 전에 세션 ID → 이유 코드를 메모리에 7일 기억하고, 미인증 진입점·CSRF 실패 처리가 쿠키의 세션 ID 로 찾아 API 는 401 본문 `ended`, 화면은 `/login?ended=코드` 로 알린다(`EndedSessionRegistry`, AUTH_SECURITY.md '끊긴 이유 안내'). 본인이 다른 곳에서 비밀번호·OTP 를 바꾼 경우도 같은 문구를 쓴다. 테스트 1560건 통과.

**남은 것:** GC 로그·스레드 덤프의 '기록 영구 삭제 (관리자)' 버튼은 일반 삭제와 같은 DELETE 라 서버 판정을 넣지 않았다(지울 원본이 없어 영향이 작고, S1-006 정책 답과 함께 본다). S2-003·S1-006 은 사용자 답 대기. 역할을 바꾸면 실제로 로그아웃되는 것은 사용자가 운영에서 확인했다(12-13).

## 8. 2차 조치 (2026-12-13, 사용자 지시 · 2026-12-14 00:12 운영 반영, v2.7.14)

사용자 지시: S1-009·S2-005·S2-007·S2-008·S2-009 "개선 진행", S2-006 "쿠키에 Secure 를 추가". 진행 중 두 가지를 물어 정했다.
- **Secure 쿠키** — 이 서버(18080)와 사내망이 http 로 접속해 항상 붙이면 아무도 로그인할 수 없다 → 처음엔 **화면 설정 ON/OFF**(기본 OFF, https 화면에서만 켤 수 있음)로 정했다. 구현 뒤 "http 접속에서 켜면 어떻게 되느냐" 는 질문에 실측으로 답했고(아래), 사용자가 **"application.properties로만 정하도록하세요. 화면 스위치는 위험부담이 큽니다."** 로 바꿨다 — 화면 스위치·API·settings.json 영속화를 걷어냈다.
- **잠김 안내** — 원래 안(비밀번호가 맞을 때만 '잠김')은 잠긴 계정에 계속 넣어 보면 맞는 순간을 알 수 있다. 대안(잠김은 항상 일반 문구)과 비교해 **원래 안**으로 정했다.

`mvn test` 1591건 통과(새 31건). 사용자 지시("2.7.14로 재기동하세요")로 v2.7.14 로 올려 2026-12-14 00:12 운영 재기동했다. 같은 날 S1-009 도 조치했다(`S1_ATTACK_SURFACE.md`).

| 발견 | 조치 | 파일 | 회귀 테스트 |
|---|---|---|---|
| S2-005 | ID/PW 인증 제공자를 빈으로 두고 사전 검사를 비우고 사후 검사(`AccountStatusUserDetailsChecker`)로 잠김·비활성을 본다. `HttpSecurity` 에는 따로 등록하지 않는다 — 지역 실패 뒤 전역 기본 제공자가 다시 검사하면 잠김이 비밀번호 앞으로 돌아온다(AUTH_SECURITY.md 함정 106). 비활성 계정은 실패 횟수를 세지 않는다 | `SecurityConfig` · `LoginAttemptService` · `application.properties`(Spring 의 의도된 구성 경고 끔) | `LoginStatusDisclosureTest`(실제 필터 체인 + bcrypt) · `AccountLockoutPolicyTest.disabledNotCounted` |
| S2-006 | `CookieSerializer` 빈이 기동 때 `application.properties` `security.session.secure-cookie` 를 한 번 읽어 true 면 항상 Secure, false(기본)면 종전대로. 화면·API·settings.json 으로는 바꿀 수 없다(재빌드 없이 바꾸려면 `env.local.sh` 의 환경변수 `SECURITY_SESSION_SECURECOOKIE`). true 인데 http 로 온 요청이 CSRF 로 막히면 원인 WARN(`hint=secure-cookie-over-http`, https 판정 `ClientIp.isHttps`) | `SessionCookieConfig`(신규) · `SecurityConfig` · `ClientIp` · `application.properties` | `SessionCookieSecureTest` 8(화면·API 연결이 다시 생기면 실패) |
| S2-007 | 자동 생성 비밀번호는 데이터 디렉토리 `initial-admin-password.txt`(처음부터 600)에만 쓰고 로그에는 경로만. 파일을 못 쓰면 계정을 만들지 않는다. 환경변수 비밀번호 포함 `password_change_required` 를 켠다. admin 이 바꾼 뒤 기동하면 파일을 지운다 | `UserService.initDefaultAdmin` | `DefaultAdminInitTest` 3 |
| S2-008 | `users.password_history`(지금 것을 뺀 최근 4개 bcrypt 해시) — 본인 변경·초기화 뒤 설정·관리자 '비밀번호 수정' 모두 최근 5개와 비교. 사용자명 포함 금지(계정 생성·신청 포함). 화면 안내 문구 3곳 | `User` · `UserService` · `AccountRequestService` · `login.html`·`account.html`·`login-password-expired.html` | `PasswordReuseTest` 4 |
| S2-009 | 대기 신청 50건이면 429(사용자명 확인보다 앞 — 존재 여부 비노출 유지). 표시 이름 100자·사유 500자·제어 문자 400 | `AccountRequestService` · `AccountRequestController` | `AccountRequestLimitTest` 4 |

**운영 반영 시 바뀌는 것(안내 필요):**
- **DB 스키마:** 재기동 때 ddl-auto 가 `users.password_history`(VARCHAR 512, NULL 허용) 열을 추가한다. 기존 행은 NULL 이라 이력 없이 시작한다.
- 잠긴·비활성 계정에 틀린 비밀번호를 넣으면 "아이디 또는 비밀번호가 올바르지 않습니다" 가 나온다(종전엔 잠김·비활성 문구). 로그인 이력에도 '자격 증명 실패' 로 남는다.
- 비밀번호를 바꿀 때 사용자명이 든 비밀번호와 최근에 쓴 비밀번호는 거부된다. 관리자 '비밀번호 수정' 도 같다.
- Secure 쿠키는 기본 false 라 바로 바뀌는 것은 없다. 모든 사용자가 https 로 접속하게 된 뒤 `application.properties`(또는 환경변수)로 켠다.

**http 접속에서 Secure 를 켜면 (사용자 질문, 12-13 실측):** 별도 시험 서버 + 헤드리스 Chrome 128 — http 로 받은 Secure 쿠키를 `http://192.168.56.4` 에선 버리고 `http://127.0.0.1`·`localhost` 에선 저장한다. 그래서 IP 로 http 접속하면 로그인 화면의 세션 쿠키가 버려지고 `POST /login` 이 CSRF 실패 → "세션이 만료됐습니다. 다시 입력해 주세요." 만 되풀이된다(관리자 포함). 이미 로그인한 세션은 끝날 때까지 쓸 수 있다(코드 판단). 환경변수가 JAR 안 properties 를 덮는 것은 Spring `Environment` + `ConfigurationPropertySources` 로 확인했다(`SECURITY_SESSION_SECURECOOKIE`·`SECURITY_SESSION_SECURE_COOKIE` 둘 다).

**남은 것:** S2-006 의 유효 시간 3시간·동시 세션·승격 시 세션 ID 회전, S2-010(현재 비밀번호 대입), S2-003(USER 잠금 켜기 — 사용자 답 대기), S1-006(공유 자원 정책 — 답 대기).

## 9. 3차 조치 (2026-12-14, 사용자 지시)

사용자 알림: "S2-010는 활성화 하였습니다." — S2-010(현재 비밀번호 대입)은 켜고 끄는 설정이 없는 항목이라 운영 설정을 읽어 확인했다. 켠 것은 **S2-003 의 잠금 정책**이다(`settings.json` `accountLockoutEnabled=true`, 12-14 11:13). S2-003 은 운영 설정으로 해소, **S2-010 은 미조치로 남는다.**

사용자 지시: "S2-006 동시 로그인 제한 토글 설정을 /admin/users 에 추가하세요."

| 항목 | 내용 |
|---|---|
| 화면 | 계정 관리(`/admin/users`) → 설정 → **Concurrent Login** 카드(잠금 정책과 Client IP 사이), 토글 하나 |
| 설정 | `security.session.concurrent-login-limit`(기본 false) ↔ settings.json `concurrentLoginLimit` — 함정 40 의 5곳. `POST /api/settings/concurrent-login?enabled=`(ADMIN+CSRF) |
| 동작 | 켜면 계정당 세션 1개. 비밀번호(·OTP)까지 통과해 로그인을 끝내면 그 계정의 다른 세션(부분 인증 포함)을 끊는다. 새 로그인을 막지는 않는다 — 막는 방식은 창을 닫고 떠난 세션이 3시간 동안 본인 재로그인도 막는다. 켤 때 이미 열린 세션은 그대로, 다음 로그인부터. 관리자 예외 없음 |
| 끊는 자리 | 완전 인증을 저장한 네 곳(2FA 미사용·관리자 OTP 예외의 1차 성공, OTP 통과, 강제 변경 뒤 승격). OTP 모드의 비밀번호 단계에서 끊지 않는다 — 비밀번호만 아는 사람이 정상 사용자를 끊는 방해를 막는다(AUTH_SECURITY.md 함정 108) |
| 끊긴 쪽 | 다음 요청에서 `/login?ended=concurrent` · API 401 `ended=concurrent` — "다른 곳에서 같은 계정으로 로그인하여 접속이 종료되었습니다. 본인이 아니면 비밀번호를 변경하세요." |
| 감사 | 정책 변경 `[Session] action=concurrent-login-policy enabled=a->b by=` · 끊을 때 `[Session] action=terminate-user … reason=concurrent-login` + `[Session] action=concurrent-login user= ip= terminated=` |
| 파일 | `ConcurrentLoginConfigService`·`ConcurrentLoginGuard`(신규) · `UserSessionService`(`terminateOtherLogins`) · `EndedSessionRegistry` · `TwoFactorAuthenticationSuccessHandler` · `TwoFactorService` · `HeapDumpAnalyzerService` · `HeapDumpConfig` · `HeapSystemApiController` · `AdminController` · `admin/users.html` · `application.properties` |
| 검증 | `mvn test` 1611건 통과(새 20). Spring Session JDBC 4.1.2 의 세션 ID 변경이 요청 끝에 DB 로 반영되는 점은 바이트코드로 확인 — 재로그인 때 지금 세션을 지우지 않도록 쿠키 ID 도 남긴다(함정 108). **12-14 11:37 운영 반영**(2.7.14 유지, 사용자 지시) — 비로그인 확인: `/login?ended=concurrent` 문구 표시, 정책 기본 꺼짐. 두 브라우저 실측은 사용자 확인 대기 |

**12-14 두 브라우저 실측(사용자):** 1번 브라우저(admin 접속) → 2번에서 admin 로그인 → 1번은 그대로 있다가 다른 화면으로 이동할 때 로그인 화면에 문구가 나왔다. 끊긴 쪽은 다음 요청에서야 알 수 있다(배너 폴링은 보이는 탭·최근 2분 활동일 때만, 함정 38). 사용자 지시 "안내 문구를 모달 형태로 표시하도록 하세요" → `/login?ended=concurrent` 에서 카드 문구 대신 **모달**(제목 '접속 종료', 확인·Esc 로 닫고 입력란으로 포커스). 다른 이유 코드 5종은 카드 문구 그대로. `AuthController`·`login.html`, 테스트 `LoginEndedModalSmokeTest` 3건. 12-14 17:52 운영 반영(2.7.15 유지).

남은 것: S2-006 의 유효 시간 3시간·승격 시 세션 ID 회전, S2-010, S1-006(답 대기).

## 10. 4차 조치 (2026-12-19, 사용자 지시 "S3-002, S2-006 개선 진행 하세요.")

유효 시간은 물어서 정했다 — 보기 셋(분 단위·최대 1시간 / **분 단위·상한 6시간 유지** / 30분 고정) 중 사용자가 **"분 단위, 상한 6시간 유지"** 를 골랐다. 운영값 3시간은 그대로 180분으로 이어지고, 낮추는 것은 관리자가 Settings 화면에서 한다. S3-002 는 `S3_INPUT_VALIDATION.md` 9절.

| 항목 | 바꾼 것 | 파일 | 검증 |
|---|---|---|---|
| 유효 시간 단위 | Settings → Session timeout 선택지를 **10·20·30분, 1·2·3·4·5·6시간**으로 바꿨다. 서버도 이 값만 받는다(`SessionTimeoutPolicy.ALLOWED_MINUTES`, 그 밖은 400). API 는 `POST /api/settings/session-timeout?minutes=`(바뀌기 전 화면을 열어 둔 브라우저의 `hours=` 도 × 60 으로 받는다). 기본값 30분 | `config/SessionTimeoutPolicy`(신규) · `HeapSystemApiController` · `HeapDumpAnalyzerService` · `settings.html` | `SessionTimeoutPolicyTest` 5(허용값·기본값, 복원, Duration 표기, 화면 선택지 = 서버 허용값, API 400·저장소 반영·hours 환산) |
| 저장·이어받기 | settings.json 키를 `sessionTimeoutMinutes` 로 바꿨다. 옛 `sessionTimeoutHours`(1~6)만 있으면 × 60 으로 이어받는다 — **운영의 3시간은 180분**. `application.properties` 동기화 값은 `180m` 처럼 분 표기 | `HeapDumpAnalyzerService`(복원·저장·properties 동기화) | 같은 테스트(`restore`·`formats`) |
| 열린 세션에 바로 적용 (같은 날 추가 — 사용자 지시 "줄이는 즉시 모두에게 적용하는 기능을 추가하세요.") | 새 `SessionTimeoutEnforcer` — 값을 **줄이면** 설정보다 긴 `SPRING_SESSION` 행의 `MAX_INACTIVE_INTERVAL`·`EXPIRY_TIME`(마지막 접근 + 새 시간)을 줄인다. 줄인 시간보다 오래 쉬고 있던 세션은 다음 요청에서 만료된다(Spring Session 은 읽을 때 마지막 접근 + 간격으로 판정). 늘릴 때는 열린 세션을 건드리지 않는다(짧은 쪽 유지). 요청이 끝날 때 Spring Session 이 시작 때 읽은 옛 간격을 다시 쓰므로 ① 바꾸는 관리자 세션의 메모리 값도 줄이고 ② **1분마다 다시 줄인다**(진행 중이던 다른 요청이 되돌린 행). 기동 때 세션 저장소 기본값도 설정값으로 맞춘다(먼저 만든 `SessionTimeoutApplier` 를 이 클래스로 합쳤다). 응답 `cappedSessions` 와 문구로 몇 개를 줄였는지 알린다(DB 실패면 "1분 안에 적용"). 감사 로그 `[Settings] action=session-timeout value= before= openSessionsCapped= by=` · `[Session] action=timeout-cap minutes= sessions= trigger=change|periodic|startup`. AUTH_SECURITY.md 함정 122 | `service/SessionTimeoutEnforcer`(신규) · `HeapSystemApiController`(쓰지 않게 된 세션 저장소 주입 제거) · `settings.html`(설명) | `SessionTimeoutEnforcerTest` 8(SQL·인자, 관리자 세션 메모리 값, 늘릴 때 안 늘림, 1분 주기, 기동, DB 실패, 저장소 없음, Spring Session 만료 판정 근거) · `SessionTimeoutPolicyTest.endpoint`(줄임·늘림·DB 실패 문구) · **SQL 논리 실측**(아래) |
| 승격 시 세션 ID 회전 | OTP 통과(`completeAuthentication` — 완전 인증·강제 변경 대기 두 갈래 모두)와 강제 변경 뒤 승격(`upgradeAfterPasswordChange`)에서 `request.changeSessionId()` 로 ID 를 바꾼다. 세션 속성(SecurityContext·CSRF 토큰)은 그대로 옮겨진다. OTP 통과는 새 ID 로 로그인 성공을 기록하고, 강제 변경 승격은 기존 기록을 옛 ID → 새 ID 로 옮긴다(`LoginHistoryRepository.updateSessionId`) — 활성 세션 화면이 세션 ID 로 IP·브라우저를 찾기 때문. 승격을 거부하면(비활성·잠김) 바꾸지 않는다. Spring Session JDBC 는 새 ID 를 요청 끝에 DB 에 반영하므로 동시 로그인 제한은 지금처럼 두 ID 를 모두 남긴다(함정 108). AUTH_SECURITY.md 함정 120 | `TwoFactorService.rotateSessionId` · `LoginHistoryRecorder.moveSessionId` · `LoginHistoryRepository` · `PasswordChangeController`(주석) | `SessionIdRotationTest` 5(두 승격의 ID 변경·기록 ID·속성 유지, 거부 시 그대로, 세션 없음) + 기존 `ConcurrentLoginWiringTest`·`PasswordResetRequiredTest` 통과 |

**운영 반영:** **12-19 20:57 운영 반영**(사용자 지시 "2.7.16 그대로 반영하세요" — `restart.sh`, 기동 16.6초, ERROR 없음, WARN 8 은 기존 dominator_tree ZIP 없음. 로그 `Restored sessionTimeoutMinutes=180`·`[Session] action=timeout-apply minutes=180` — 운영 3시간이 180분으로 이어짐. 기동 때 열린 세션 줄이기 UPDATE 가 운영 MariaDB 에서 오류 없이 실행(180분 넘는 세션 없어 0행). 비인증 확인: `/login` 200 · `/api/system/status` 401 · `/settings` → 로그인).

**운영 반영 시 바뀌는 것(안내 필요):**
- Settings 화면의 Session timeout 이 분 단위로 보인다. 운영값은 **3시간(180분) 그대로**다 — 점검 기준(보통 30분 이하)에 맞추려면 관리자가 30분 이하로 고른다. **줄이면 열려 있는 세션에도 바로 적용된다** — 그 시간보다 오래 쉬고 있던 사용자는 다음 클릭에서 로그인 화면으로 간다. 늘리면 새로 로그인하는 세션부터다.
- OTP 를 통과하거나 강제 비밀번호 변경을 마치면 세션 쿠키 값이 한 번 더 바뀐다. 사용자 화면에서 달라지는 것은 없다.

**SQL 논리 실측(열린 세션 줄이기):** 운영 DB 에는 쓰지 않았다. 같은 열을 가진 임시 sqlite3 표에 180분 세션 둘(40분 쉼·1분 전 사용)·20분 세션·30분 세션을 넣고 같은 UPDATE 를 30분으로 실행 — 바뀐 행 2(180분 둘만), 40분 쉰 세션은 Spring 판정식(마지막 접근 + 간격 < 지금)으로 **만료**, 1분 전 세션은 29분 남음, 20분 세션은 늘어나지 않음. MariaDB 에서 같은 문장이 도는 것은 운영 반영 뒤 `[Session] action=timeout-cap` 로그로 확인한다.

**남은 것:** 로그인 상태에서 OTP 통과 뒤 쿠키가 바뀌는 것은 운영 브라우저로 확인하지 않았다(실제 Spring Session 필터의 쿠키 재기록은 1차 로그인 때와 같은 경로). S2-010 · S1-006(답 대기).

