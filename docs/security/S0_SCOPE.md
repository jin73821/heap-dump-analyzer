# S0. 기준·범위·도구 확정 — 결과

> 기간: 2026-12-11 · 대상: `main` 2cf1ef6 (v2.7.11) + 작업 트리 미커밋분
> 상태: **완료**

## 1. 결정 사항

| # | 질문 | 결정 | 근거 |
|---|---|---|---|
| 1 | 기준 판본 | **사내 점검표는 없다.** 공개 기준을 쓴다. 소스 진단은 행안부·KISA 「소프트웨어 보안약점 진단가이드」 구현단계 49개(2021년판 번호)를 따른다. 웹 점검은 KISA 「주요정보통신기반시설 기술적 취약점 분석·평가 방법 상세가이드」 최신판의 웹 항목을 쓴다(KISA 자료실에 2025-12 게시본이 있다). 웹 체크리스트는 S10 을 시작할 때 원문에서 옮겨 만든다 | 사용자 |
| 2 | 대상 버전 | **`main` 2.7.11 만 본다.** 실제 대상은 운영 18080 에 배포된 JAR 이고, 이는 작업 트리와 같다(2절). 사내망 운영본 **2.7.10** 은 조사하지 않는다. 조치는 이후 릴리스로 사내망에 함께 올라간다 | 사용자 |
| 3 | k8s 패키지 | **제외.** 별도 디렉터리라 `main` 범위 밖이다. 계획의 S6-9 는 생략한다 | 결정 2 를 그대로 적용 |
| 4 | 동적 검증 환경 | **운영(18080)에서 직접 검증한다.** 별도 인스턴스와 DB 는 만들지 않는다. 규칙은 3절 | 사용자 |
| 5 | 외부 도구 | 사용할 수 있는 것만, `pom.xml` 을 고치지 않고 명령줄로 실행한다(4절) | 기본값 — 반대하면 알려 달라 |
| 6 | 원격 대상 서버 | **제외.** 원격 덤프·전송·스캔 기능은 운영 WAS 에 영향을 주므로 실제로 실행하지 않는다. 앱 쪽 코드만 본다 | 기본값 |
| 7 | 공유 자원 정책 | **보류.** S2 에서 코드와 문서로 판단하고, 애매한 자원만 그때 묻는다 | — |

## 2. 조사 대상의 실체

| 항목 | 값 |
|---|---|
| 운영 프로세스 | `heap-analyzer-2.7.11.jar`, 2026-12-10 16:10:42 기동, 실행 계정 **root** |
| 리슨 | `*:18080` — 모든 인터페이스 |
| JAR 빌드 시각 | 2026-12-10 16:10:41 |
| 작업 트리와의 관계 | JAR 보다 새로운 소스는 `application.properties` 하나뿐이다(16:10:55). 앱이 기동할 때 설정을 소스 트리에 다시 쓰기 때문이다(`SECRET_ENCRYPTION_FOLLOWUP.md` 항목 4). 따라서 **배포본 = 작업 트리(2cf1ef6 + 미커밋분)** 로 본다 |
| 미커밋분 중 보안 관련 | `SecurityConfig`(12-10 로그인 CSRF 만료 처리), `RemoteDumpService`(+68/−15, 신규 `RemoteDumpSftpOnlyTest`) — S4 에서 이 상태를 기준으로 본다 |

⚠ 조사 도중 작업 트리가 바뀌어 재배포되면, 결과 문서에 기준 시각을 함께 적는다.

## 3. 운영 검증 규칙 (결정 4)

**허용:** 앱의 API·화면을 통한 요청(상태 변경 포함), 검증용 계정·파일 생성, 관리자 설정 변경(아래 조건).

**지킬 것**
1. 검증용 자원은 이름을 `sectest-` 로 시작한다. 단계가 끝나면 정리하고, 정리 목록을 결과 문서에 남긴다.
2. 실사용자 계정·데이터·업로드 파일은 바꾸거나 지우지 않는다.
3. **DB 에 직접 쓰지 않는다(SQL).** 운영 DB 는 여전히 읽기 전용이다(`CLAUDE.md`, 함정 20). 쓰기는 앱을 통해서만 한다.
4. 가용성 시험(대용량 업로드·부하·ReDoS 실발동·zip bomb)은 운영에서 하지 않는다. 코드 근거와 작은 경계값으로만 판정한다.
5. 계정 잠금·OTP 실패 시험은 검증용 계정에만 한다.
6. 관리자 설정을 바꿔야 하는 시험은 **원래 값 기록 → 시험 → 즉시 원복** 순서로 한다. 감사 로그가 남는다는 점을 결과 문서에 적는다.
7. 원격 서버에 영향을 주는 기능은 실행하지 않는다(결정 6).
8. 시험 요청은 운영 접근 로그·앱 로그에 남는다. 실제 공격과 구분할 수 있게 **시험 시각과 출발 IP 를 결과 문서에 기록**한다.
9. 재기동이 필요하면 JAR 이름이 들어가지 않은 단독 명령으로 한다(함정 45).

## 4. 도구 가용성

| 도구 | 상태 | 사용 방법 | 쓰는 단계 |
|---|---|---|---|
| Maven Central | 접근 가능(200) | — | — |
| SpotBugs + FindSecBugs | 로컬 저장소에 없다. Central 에서 받을 수 있다 | `mvn com.github.spotbugs:spotbugs-maven-plugin:<ver>:check` 에 FindSecBugs 플러그인 지정. `pom.xml` 은 고치지 않는다 | S7(전 단계 보조) |
| OWASP Dependency-Check | 설치 안 됨. NVD API 접근 가능(200) | Maven 플러그인을 명령줄로 실행한다. NVD API 키가 없으면 첫 데이터 내려받기가 오래 걸린다 | S9 |
| OWASP ZAP | 설치 안 됨. podman 있음 | 컨테이너 이미지로 baseline 스캔(이미지 내려받기 필요) | S10 |
| Semgrep | 사용 불가(Python 3.6) | 필요하면 podman 이미지로 실행한다. 기본은 grep 으로 대체 | — |
| node 24 + puppeteer-core | 있음 | 화면 XSS 렌더 확인 | S3 · S8 · S10 |
| gdb · ssh | 있음 | gdb auto-load 로컬 재현(H8) | S4 |

## 5. 검증용 계정 (S2 시작 전 준비)

수평 권한(사용자 A 의 자원을 B 가 접근)과 수직 권한(USER → ADMIN 기능)을 증명하려면 계정이 필요하다.

| 계정 | 권한 | 용도 |
|---|---|---|
| `sectest-user1` | USER | 자원 소유자 |
| `sectest-user2` | USER | 다른 사용자 시점 |
| `sectest-admin` | ADMIN | ADMIN API 의 CSRF 확인 등 |

**준비 방법(비밀번호를 대화에 올리지 않는다):**
1. 공개 API `POST /api/account-requests` 로 세 계정을 신청한다. 비밀번호는 무작위로 만들어 운영 서버의 `/root/.config/heapapp-sectest/`(권한 600)에만 보관한다. 이 신청은 H15(공개 API) 관찰도 겸한다.
2. 사용자가 `/admin/users` 의 계정 신청 탭에서 승인한다. `sectest-admin` 만 ADMIN 으로 승인한다.
3. USER 는 OTP 모드라 첫 로그인에서 OTP 를 등록한다. OTP 시크릿도 같은 보관 위치에만 둔다.
4. S10 이 끝나면 세 계정을 삭제하고 보관 파일도 지운다.

## 6. 기존 보안 회귀 테스트

계획 4절의 조치 항목을 지키는 테스트다. S11 의 회귀 테스트 계획은 여기서 빈 곳을 채운다.

| 영역 | 테스트 (건수) |
|---|---|
| CSRF·세션 | `LoginCsrfExpiredTest`(4), `SessionTimeoutTemplateSmokeTest`(6), `LiveRefreshSessionContractTest`(5), `AdminActiveSessionsTerminateTest`(4) |
| 계정·비밀번호 | `AccountLockoutPolicyTest`(18), `PasswordExpiryTest`(6), `PasswordResetRequiredTest`(8), `PasswordResetUiTest`(5) |
| 시크릿·암호 | `AesEncryptorTest`(17), `LlmApiKeySecretTest`(11), `RagConfigServiceSecretTest`(11), `SecretSanityTest`(6) |
| 파일·경로·헤더 | `RemoteDumpPathGuardTest`(8), `RemoteDumpTransferNameGuardTest`(8), `RemoteDumpDedupFilenameTest`(6), `RemoteDumpSftpOnlyTest`(4, 미커밋), `CoreDumpSysrootExtractGuardTest`(8), `DownloadHeaderEndpointTest`(5), `HttpHeaderValuesTest`(6), `HttpHeaderValuesTomcatTest`(3), `ProxyPrefixPathTest`(4) |
| 감사·오류 처리 | `FileOpAuditActorTest`(2), `EmptyCatchGuardTest`(2) |
| LLM | `AiChatGuardFlowTest`(7), `LlmConfigServiceOutputGuardTest`(6), `LlmGuardAdminControllerTest`(7), `LlmRateLimitServiceTest`(15), `AckTokenTest`(4), `RegexDeadlineTest`(4), `StreamingMaskerTest`(7), `LlmGuardDetectors*Test`(16+14) 외 |

**빈 곳 (S11 회귀 테스트 계획에 넘긴다)**
- **인가 규칙을 필터 체인째 검사하는 테스트가 없다.** `springSecurity()`·`@WithMockUser` 를 쓰는 테스트가 0건이다. `SecurityConfig` 의 authorize·CSRF 규칙이 바뀌어도 테스트가 잡지 못한다. `LoginCsrfExpiredTest` 는 거부 처리기만 검사한다.
- `HtmlSanitizer` 를 직접 검사하는 테스트가 0건이다. MAT HTML 의 XSS 방어선인데, 2026-09-11 회귀 비교는 일회성이었다.
- `FilenameValidator` 는 테스트 3개 파일에서 참조하지만, 모든 파일명 입력 엔드포인트에 적용됐는지 보는 가드 테스트는 없다(S1 표로 확인).

## 7. 계획 문서 반영

- `SECURITY_REVIEW_PLAN.md` 의 2절(기준)·3절(범위)·8절(안전 규칙)·10절(결정 사항)과 S2·S6·S10 방법을 위 결정에 맞게 고쳤다.
- 5절 가설은 바뀌지 않았다. H4(SSH)는 미커밋 `RemoteDumpService` 변경 후에도 `StrictHostKeyChecking=no`(1426행)가 남아 있다.

## 8. 추가 반영 — 2026 AI발 취약점 환경 (2026-12-11)

사용자 요청으로 기준과 순서를 보강했다. 내용은 마스터 문서 2A절이다.
- 기준 추가: 금융위·금보원 「프런티어 AI 보안위협 금융분야 대응요령」(2026-06-30), 과기정통부·KISA 보안 공지, OWASP Agentic Top 10
- 순서 변경: **S9-0 긴급 공지 대조를 S1 앞에 둔다.**
- 실측(운영, GET 만 사용):
  - 실행 JDK 는 Temurin 21.0.12.1 이다. Java4Shell 수정판 21.0.13.1 보다 낮다. CPU 가 AVX-512 VBMI 를 지원하지 않아 이 호스트에서는 취약 경로가 실행되지 않는다(H16).
  - `GET /login` 응답에 CSP·`Referrer-Policy` 가 없고, 쿠키에 `Secure` 가 없다. 화면과 헤더에는 버전 노출이 없고, TRACE 는 405 다.
  - Spring AI 의존성이 없다.

## 9. 다음 단계

S9-0(AI발 고위험 공지 긴급 대조), 그다음 S1. 둘 다 검증용 계정이 필요 없다. 계정 신청(5절)은 S2 를 시작할 때 한다.
