# S9-0. AI발 고위험 공지 긴급 대조 — 결과

> 기간: 2026-12-11 · 대상: 운영 18080 배포본 `heap-analyzer-2.7.11.jar`(작업 트리와 같음)와 실행 호스트(Rocky Linux 8.10)
> 기준: 2026-09-11 OSS 조치 이후 나온 공지 — CISA KEV(카탈로그 2026.12.10), OSV(GHSA), Maven Central, Rocky 보안 공지(`dnf updateinfo`), 1차 공지(교차 검토 에이전트, 4절)
> 상태: **완료** · 12-11 즉시 조치 진행(5.1~5.3): C OS 업데이트 완료(S9-0-002·003 조치됨), **D 라이브러리 일괄 상향 완료**(S9-0-004~009 버전 조치됨), B 보류, A 건너뜀

## 1. 요약

| 등급 | 건수 | 발견 |
|---|---:|---|
| 상 | 3 | S9-0-001 Java 런타임, S9-0-002 호스트 OS 보안 업데이트 611건 미적용, S9-0-003 gdb(업로드 ELF) |
| 중 | 3 | S9-0-004 Thymeleaf, S9-0-005 Jackson, S9-0-006 MariaDB 드라이버 |
| 하 | 4 | S9-0-007 Tomcat, S9-0-008 Spring 11/19 공지, S9-0-009 OWASP sanitizer, S9-0-010 기타 라이브러리 |
| 정보 | 3 | S9-0-011 OpenSSH KEV(해당 없음), S9-0-012 Tomcat KEV(해당 없음), S9-0-013 openhtmltopdf 유지보수 중단 |

**판정 원칙.** 버전이 영향 범위 안이어도 이 앱이 그 기능을 쓰지 않으면 실영향 '해당 없음'으로 본다(근거는 3.6). 다만 사내 OSS 기준은 "기재 최신 이상"이므로, 실영향이 없어도 **버전 기준 미달**은 따로 표시한다.

**AI발 환경 관찰.** 기계 대조(OSV)는 Jackson·MariaDB 만 찾았다. Thymeleaf Critical, Spring 11/19 공지, Tomcat 11.0.26~29 공지, OWASP sanitizer 공지는 1차 공지 대조에서만 나왔다. **SCA 도구 결과만으로는 부족하다**는 계획 2A절 원칙 2 가 실제로 확인됐다.

## 2. 발견 사항

### S9-0-001 [상] Java 런타임 — Java4Shell 미수정 + 2026-10 CPU 미적용
- 기준: OSS 기준 · 7-2 취약한 API 사용 · 과기정통부·KISA 긴급 점검 권고(2026-11-18)
- 위치: 실행 JVM `/usr/lib/jvm/jdk-21.0.12.1+1`. MAT 도 PATH 의 같은 JVM 을 쓴다.
- 내용:
  - Temurin 21.0.12.1 은 **Java4Shell(CVE-2026-114938)** 수정판 `21.0.13.1+2` 보다 낮다. 2026-10 CPU(CVE 41건, 수정판 21.0.13)도 받지 않았다.
  - Java4Shell 은 HotSpot 의 AVX-512 Base64 디코더 intrinsic 이 메모리를 손상시켜, 인증 전 원격 코드 실행에 이를 수 있는 결함이다.
- 근거:
  - **이 앱의 비인증 도달 경로 2곳(실측):**
    - ① 모든 요청의 `SESSION` 쿠키. Spring Session `DefaultCookieSerializer` 가 Base64 로 디코딩한다. 쿠키 값은 48자 Base64 이고, 디코딩하면 UUID 다.
    - ② 로그인 등 CSRF 보호 POST 의 `_csrf` 값. Spring Security 기본 처리기 `XorCsrfTokenRequestAttributeHandler` 가 URL-safe Base64 로 디코딩한다(96자).
  - 인증 후 경로: LLM 첨부(`LlmConfigService`), 업로드 multipart 헤더(Tomcat `MimeUtility`, Spring `ContentDisposition`)
  - JAR 전체에서 `java.util.Base64$Decoder` 를 쓰는 클래스 목록은 3.3절에 있다.
- 전제 조건·영향:
  - CPU 가 `avx512f`·`avx512bw`·`avx512vbmi`·`bmi2` 를 모두 지원해야 하고, JVM 이 `UseAVX=3` 이어야 한다.
  - **이 호스트(AMD Ryzen 5 PRO 4650G)는 `avx512vbmi` 가 없고 `UseAVX=2` 라 취약 경로가 실행되지 않는다.**
  - **사내망 서버(2.7.10)는 미확인이다.** Intel Ice Lake·AMD Zen 4 이후 CPU 라면 비인증 RCE 후보가 된다. 가상화 환경을 새 CPU 로 옮기면 이 호스트도 즉시 해당된다.
  - 10월 CPU 41건은 CPU 와 무관하게 해당한다. 개별 등급은 확인하지 않았다.
- 점검 도구 지적 가능성: 높음(버전 기준)
- 조치 방향(안):
  - JDK 를 `21.0.13.1+2` 이상으로 교체한다.
  - 즉시 교체가 어려우면 `-XX:-UseBASE64Intrinsics` 를 쓴다(Red Hat 권장 완화책). 이 JDK 가 이 플래그를 받는 것을 확인했다. 적용 확인은 `jcmd <pid> VM.flags -all` 로 한다. `env.sh` 에는 추가 JVM 옵션 변수가 없어 넣을 자리를 만들어야 한다.
- 관련 가설: H16 → **확인**
- 상태: **즉시 조치 권고**(5절)

### S9-0-002 [상] 호스트 OS 보안 업데이트 611건 미적용
- 기준: 2-3 · 금융위 대응요령(취약점·패치 관리, 고위험 일 단위)
- 위치: Rocky Linux 8.10. 실행 커널은 4.18.0-553.100.1 이다.
- 내용: `dnf updateinfo list --security` 기준으로 고유 공지 611건이 대기 중이다(**심각 9 · 중요 385** · 보통 205 · 낮음 12). 가장 오래된 것은 2024년분(glibc RLSA-2024:3269, 중요)이다.
  - **kernel** — RHSA-2026:107608(Critical, 12-03): IPv6 조각 conntrack 방화벽 우회(CVE-2026-139281, 9.1) 외. 수정 커널은 553.193.1 이다. 이 호스트는 IPv6 를 쓴다(sshd 가 `[::]:22` 로 리슨).
  - **openssh** — Important 2건(RHSA-2026:6461, 2026:69266)과 Moderate 2건. sshd 가 `0.0.0.0:22` 에 노출돼 있다. 최신은 8.0p1-35 다.
  - **glibc · openssl · sudo** — 2024~2026 누적분
- 영향: 앱이 root 로 실행되므로(H3) OS 결함은 앱 침해와 이어진다. 또 다른 서버로 들어가는 발판이 된다(H18).
- 조치 방향(안): OS 보안 업데이트를 적용하고 재부팅한다(커널). 운영 영향 일정은 사용자가 정한다.
- 상태: **조치됨**(12-11) — kernel·glibc·openssl·sudo·gdb·openssh 갱신, 재부팅 완료(5.2). 앱과 직접 관련 없는 나머지 공지 582건(심각 9·중요 375)은 S9 상시 관리로 넘긴다

### S9-0-003 [상·잠정] gdb CVE-2026-13732 — 업로드한 ELF 로 root gdb 의 메모리 쓰기 오류 유발
- 기준: 1-6 위험한 형식 파일 업로드 · 1-5 · OSS
- 위치: `gdb-8.2-20.el8.0.1`(수정판 8.2-20.1.el8_10, RHSA-2026:73425, Important), 호출 지점 `CoreDumpAnalyzerService`(코어 덤프 분석)
- 내용: 조작한 ELF 의 STABS 디버그 정보를 파싱할 때 범위 밖 쓰기(OOB write)가 일어난다. 이 앱은 **USER 가 업로드한 실행 파일·코어 파일을 root 권한 gdb 에 넘긴다.**
- 전제 조건·영향: 로그인한 USER 가 조작한 파일을 올리면 root 로 코드가 실행될 가능성이 있다. 실제 악용 가능성(OOB write → 코드 실행)은 확인하지 않았다. 그래서 '잠정'이다.
- 조치 방향(안): gdb 패키지를 업데이트한다. 근본 대책은 S4(gdb 격리·비 root 실행·auto-load 차단, H8)에서 정한다.
- 관련 가설: H3·H8 연계
- 상태: **조치됨**(12-11, gdb 8.2-20.1.el8_10 — 5.2). 근본 대책(gdb 격리·비 root·auto-load 차단)은 S4 에서 확정한다.

### S9-0-004 [중·잠정] Thymeleaf 3.1.5 — JS 인라이닝 XSS 등 공지 6건
- 기준: 1-4 XSS · OSS
- 위치: `thymeleaf`·`thymeleaf-spring6` 3.1.5. 같은 라인의 최신은 3.1.7 이다(Boot 4.1.3 관리값).
- 내용:
  - **GHSA-77qc-v5v5-29hc**(Moderate 4.7) — JS 인라이닝이 `<` 를 이스케이프하지 않는다. 이 앱은 `th:inline="javascript"` 템플릿 16개에서 다음 값을 `[[…]]` 로 넣는다.
    - **업로드 덤프에서 나온 문자열** `threadStacks`(스레드 이름·스택)·`topObjNames`(클래스명)·`result.registers`
    - **파일명** `filename`(7곳)·`targetFile`·`result.filename`
  - 덤프 내용은 공격자가 만들 수 있다. 그래서 **덤프 업로드로 다른 사용자(관리자 포함) 화면에 스크립트를 심는 저장형 XSS 후보**다.
  - GHSA-2wmw-5fmc-m25v / CVE-2026-136410(Critical 9.0)과 같은 계열 High 2건은 restricted mode 우회다. 검증 안 된 입력이 템플릿 '식'에 들어가야 하는데, 전처리 `__${…}__` 는 0건이다. 동적 뷰 이름은 S3 에서 확인한다. 현재는 조건 성립 근거가 없다.
- 조치 방향(안): Thymeleaf 를 3.1.7 로 올린다(Boot 4.1.3). S3 에서 인라인 값의 출처별로 재현한다.
- 관련 가설: H10 확장 → **H22 신규**
- 상태: **버전 조치됨**(12-11 Thymeleaf 3.1.7 — 5.3). 인라인 값 출처별 재현은 S3 에서 한다(라이브러리 수정 확인 + 회귀 방지)

### S9-0-005 [중] Jackson 3.1.5 — 2026-09-28 이후 공지 다수
- 기준: OSS · DoS
- 위치: `tools.jackson.core` 3.1.5. 3.1.8 에서 모두 수정됐다(Boot 4.1.3 관리값).
- 내용과 판정:
  - CVE-2026-89407(High, ReDoS, 3.1.7 수정) — databind 기본 String→숫자 변환 경로에서 닿는다. **인증 사용자의 JSON API 전반에서 해당 가능성이 높다.** 비인증 `POST /api/account-requests` 는 `Map<String,String>` 바인딩이라 조건부다.
  - CVE-2026-68498(High, 3.1.6 수정) — String·Reader 입력 파싱. 조건부다.
  - CVE-2026-110879(Critical 9.8, PTV 우회), 91776·91777·83557 — 다형 타입·`@JsonIdentityInfo` 조건이다. `@JsonTypeInfo`·`activateDefaultTyping` 0건이므로 **해당 없음**.
  - CVE-2026-89425(`DataInput` 파서), 68497(Duration·XMLGregorianCalendar), 19032(Path 필드 0건) — 해당 없음.
- 조치 방향(안): Boot 4.1.3 상향으로 3.1.8 을 받는다.
- 관련 가설: H20 → 확인
- 상태: **조치됨**(12-11 Jackson 3.1.8 — 5.3)

### S9-0-006 [중] MariaDB Connector/J 3.4.2 고정 — 13건, DB 연결 평문
- 기준: 2-5 · OSS
- 위치: `pom.xml` 의 `mariadb-java-client` **3.4.2 직접 고정**. Boot 4.1.1 관리값은 3.5.10 이다.
- 내용:
  - 2026-07~10 공지 13건(Moderate·Low)이 있다. 수정판은 3.4.5 / 3.5.11 이다.
  - 모두 악성 DB 서버나 중간자(MITM) 위치가 필요하다. 그런데 **JDBC URL 에 TLS 설정이 없어 DB 연결이 평문**이다. 그래서 같은 망에서 다음이 가능하다.
    - 초기 핸드셰이크의 비밀번호 노출(CVE-2026-55856·55857)
    - 서버가 보낸 `LOAD DATA LOCAL INFILE` 요청으로 로컬 파일 유출(CVE-2026-119210 — `allowLocalInfile` 기본값 true)
- 조치 방향(안): 3.4.5 이상으로 올린다. `allowLocalInfile=false` 를 명시한다. DB 연결 TLS 는 S5 에서 다룬다(H11).
- 상태: **버전 조치됨**(12-11 3.4.5 — 5.3). `allowLocalInfile=false` 명시와 DB 연결 TLS 는 S5 로 넘긴다

### S9-0-007 [하] Tomcat 11.0.25 — 실영향 조건 미성립, 버전 기준 미달
- 위치: `pom.xml` `tomcat.version=11.0.25`(**직접 고정** — Boot 를 올려도 따라가지 않는다)
- 내용:
  - 11.0.26~11.0.29 에서 Important 9건, Moderate 5건, Low 13건이 고쳐졌다.
  - Important 의 조건은 HTTP/2(미설정)·WebSocket 엔드포인트(0건)·AJP(미사용)·JNDIRealm·RewriteValve 등이다. 모두 이 앱에서 성립하지 않는다(3.6).
- 버전 차이: 보안 페이지 기준 최신은 11.0.29(11-13)다. Maven Central 에는 11.0.30 이 12-09 에 올라왔지만 보안 페이지에는 아직 게시되지 않았다 → 출시 공지를 확인한 뒤 고른다.
- 조치 방향(안): `tomcat.version` 을 11.0.29 이상으로 올린다.
- 상태: **조치됨**(12-11 `tomcat.version` 11.0.30 — 5.3)

### S9-0-008 [하] Spring 11/19 공지 — 조건 미성립, 버전 기준 미달
- 위치: Framework 7.0.9 · Security 7.1.1 · Boot 4.1.1. 8/20 일괄 공지는 이 버전들에서 이미 수정됐다(**해당 없음**).
- 내용: 11/19 공지는 모두 영향 범위 안이다. Framework 13건 → 7.0.11, Security 6건 → 7.1.3, Boot 11건 → 4.1.3 에서 수정됐다. 하지만 조건이 모두 성립하지 않는다(3.6).
  - Boot **CVE-2026-59414(Critical)** 는 `PathRequest`·`EndpointRequest` 를 쓸 때만 해당한다. 사용 0건이다.
  - 그 밖의 조건(`hasIpAddress`, `ELRequestMatcher`, `allowedFields`, SpEL, WebSocket, favor-parameter, Actuator, WebFlux, RSocket, OAuth2, WebAuthn) 도 사용 0건이다.
- 조치 방향(안): Boot 를 4.1.3 으로 상향한다.
- 상태: **조치됨**(12-11 Boot 4.1.3 · Framework 7.0.11 · Security 7.1.3 — 5.3)

### S9-0-009 [하·잠정] OWASP Java HTML Sanitizer 20260313.1
- 위치: `HtmlSanitizer`(MAT HTML 방어선). 최신 수정본은 20261103.2 다.
- 내용:
  - **GHSA-47x2-9gq9-jg3m**(Moderate, 속성 반복 DoS) — 속성을 허용하는 정책이면 해당한다. 이 정책에는 `allowAttributes` 가 5곳 있고, 입력은 업로드 덤프에서 나온 MAT HTML 이다. 해당 가능성이 높다.
  - GHSA-vqwm(High, `allowTextIn` style·script) — `allowTextIn` 0건이라 해당 없음.
  - style·xlink·SVG 관련 공지는 정책 구성에 따라 다르다 → S3 에서 판정한다.
- 상태: **버전 조치됨**(12-11 20261110.1 — 5.3). 정책별 판정은 S3 에서 한다

### S9-0-010 [하] 기타 — 버전 기준만 미달
- 실영향 해당 없음(근거 3.6):
  - Logback 1.6.3 — Sifting·SocketReceiver 미사용(logback 설정 파일 없음). 최신 1.6.8 이고, `logback.version` 은 직접 고정돼 있다.
  - Hibernate 7.4.5 — `json_functions_enabled` 기본값 false. 최신 7.4.18.
  - Commons Codec 1.21.0 — Blake3 미사용.
  - PDFBox 2.0.24 — 공지가 examples 모듈 한정. 최신 2.0.37.
  - MAT 1.16.1 — 번들 ICU CVE 는 실영향이 불확실하다. 1.17.0 은 ICU 를 제거했다.
- 상태: Logback **1.6.8 로 조치됨**(5.3). Hibernate 는 7.4.15 로 올랐다(최신 7.4.18 미달). PDFBox·MAT 는 S9(상시 관리)·S11

### S9-0-011 [정보] OpenSSH CVE-2026-123158 (KEV 11-09) — 해당 없음
- musl + PAM 미사용 빌드만 해당한다. 해당 없음 근거는 두 가지다.
  - Red Hat 이 RHEL 미영향으로 공지했다(1차 공지).
  - Rocky `dnf updateinfo --cve CVE-2026-123158` 결과가 0건이다.
- 점검 도구가 KEV 이름만 보고 지적할 수 있어 소명 근거로 남긴다.

### S9-0-012 [정보] Tomcat CVE-2026-34486 (KEV 08-04, AI 자동화 공격 보고) — 해당 없음
- 11.0.21 에서 수정됐다. 현재 버전은 11.0.25 다. 또 EncryptInterceptor(클러스터)를 쓰지 않는다.

### S9-0-013 [정보] openhtmltopdf 1.0.10 — 2021-09 이후 릴리스 없음
- 공지는 없지만 사실상 유지보수가 끊긴 것으로 보인다. PDFBox 2.0.24 를 끌고 들어온다. AI발 취약점 꼬리(2A절 원칙 2)를 생각하면 PDF 생성기 교체를 장기 과제로 S9 에서 검토한다.

## 3. 대조 근거

### 3.1 수집 방법

| 출처 | 방법 | 결과 |
|---|---|---|
| 배포 JAR | `BOOT-INF/lib` 109개 → `mvn -o dependency:list` 로 좌표 107개 매칭 | `spring-boot-jarmode-tools` 만 좌표 없음(빌드 도구) |
| OSV(GHSA) | `api.osv.dev/v1/querybatch` 107개 | 3개 패키지 적중(Jackson core·databind, MariaDB) |
| Maven Central | `maven-metadata.xml` 17개 | 같은 라인 최신 패치판(3.2) |
| CISA KEV | JSON 피드(2026.12.10, 1,825건)에서 관련 제품 2026 등재분 | OpenSSH 123158, Tomcat 34486 |
| Rocky 보안 공지 | `dnf updateinfo list --security`(조회만) | 611건 |
| 1차 공지 | 독립 에이전트(spring.io, tomcat.apache.org, GHSA, Red Hat RHSA·CVE, Adoptium, logback, pdfbox, eclipse MAT) | 4절 |
| 코드 조건 | grep(3.6), 운영 GET 실측(쿠키·CSRF 토큰 형식) | — |

### 3.2 같은 라인 최신 패치판 (Maven Central, 2026-12-11)

| 구성요소 | 현재 | 같은 라인 최신 | 고정 위치 |
|---|---|---|---|
| Spring Boot | 4.1.1 | 4.1.3 | parent |
| Spring Framework / Security / Session / Data | 7.0.9 / 7.1.1 / 4.1.1 / 4.1.1 | 7.0.11 / 7.1.3 / 4.1.2 / 4.1.3 | Boot 관리 |
| Tomcat embed | 11.0.25 | 11.0.29(보안 페이지) · 11.0.30(Central, 미공지) | **`tomcat.version` 고정** |
| Jackson 3 | 3.1.5 | 3.1.9(Boot 4.1.3 은 3.1.8) | Boot 관리 |
| Thymeleaf | 3.1.5 | 3.1.7 | Boot 관리 |
| Logback | 1.6.3 | 1.6.8 | **`logback.version` 고정** |
| MariaDB Connector/J | 3.4.2 | 3.4.5(3.5.11) | **의존성에 직접 고정** |
| Hibernate ORM | 7.4.5 | 7.4.18(Boot 4.1.3 은 7.4.15) | Boot 관리 |
| PDFBox / openhtmltopdf | 2.0.24 / 1.0.10 | 2.0.37 / 1.0.10 | 전이 의존 |
| OWASP sanitizer | 20260313.1 | 20261103.2 | 직접 선언 |

⚠ `CLAUDE.md` 는 `tomcat.version`·`logback.version` 오버라이드를 "점검 기준 충족용"으로 설명한다. 2026-09-11 에는 맞았지만 **지금은 이 고정 때문에 더 낮은 버전에 머문다.** 상향할 때는 값을 올리거나 고정을 빼고 Boot 관리값을 확인한다.

### 3.3 `java.util.Base64$Decoder` 를 쓰는 클래스 (배포 JAR 전체 스캔)

| 위치 | 클래스 | 도달 |
|---|---|---|
| spring-session-core | `DefaultCookieSerializer` | **비인증** — 모든 요청의 `SESSION` 쿠키 |
| spring-security-web | `XorCsrfTokenRequestAttributeHandler` | **비인증** — CSRF 보호 POST 의 `_csrf` |
| 앱 | `LlmConfigService` | 인증 후 — LLM 첨부 |
| tomcat-embed-core | `MimeUtility`(fileupload) | 업로드 multipart 헤더. 인증 후 엔드포인트 |
| spring-web | `ContentDisposition` | 업로드 파일명(RFC 2047). 인증 후 |
| tomcat-embed-core | `BasicAuthenticator`·`SpnegoAuthenticator`·`Http2UpgradeHandler`·`StructuredField`·`PEMFile` | 미사용(Tomcat 인증·h2c·TLS PEM 미설정) |
| spring-security-web | RememberMe·Basic·Digest·`CookieRequestCache`·reactive | 미설정 |
| 그 외 | mariadb `CachingSha2PasswordPlugin`(서버가 보낸 값), snakeyaml binary, openhtmltopdf `ImageUtil`(data URI), zxing·waffle·spring-security-crypto·spring-boot PEM | 사용자 입력 경로 아님(조건부) |

### 3.4 호스트 런타임

| 항목 | 값 |
|---|---|
| OS / 커널 | Rocky Linux 8.10 / 4.18.0-553.100.1(수정판 553.193.1) |
| CPU | AMD Ryzen 5 PRO 4650G, `avx512vbmi` 0/4, JVM `UseAVX=2`, `UseBASE64Intrinsics=true` |
| JVM | Temurin 21.0.12.1+1(PATH 기본 — MAT 도 같은 JVM). 그 밖에 Java 1.8.0_422 설치(H17, S9) |
| openssh / gdb / glibc / openssl | 8.0p1-25 / 8.2-20.el8.0.1 / 2.28-251.el8_10.4 / 1.1.1k-14 — 모두 보안 업데이트 대기 |
| sshd | `0.0.0.0:22`, `[::]:22` 리슨 |
| MAT | 1.16.1(2025-01). 최신 1.17.0(2026-06) |

### 3.5 CISA KEV (2026 등재분 중 관련 제품)

| 등재일 | CVE | 제품 | 판정 |
|---|---|---|---|
| 2026-11-09 | CVE-2026-123158 | OpenSSH(인증 우회) | 해당 없음(S9-0-011) |
| 2026-08-04 | CVE-2026-34486 | Tomcat(EncryptInterceptor) | 해당 없음(S9-0-012) |

Java4Shell 은 KEV 에 등재되지 않았다(12-10 기준). 커널 CVE-2026-52910(KEV 12-09, BPF 로컬 권한 상승)은 RHEL 8 영향이 아직 확정되지 않았다(Red Hat Bugzilla NEW) → S9 에서 다시 본다.

### 3.6 조건부 공지의 조건 판정 (코드 grep, 2026-12-11)

| 공지 조건 | 이 앱 | 판정 |
|---|---|---|
| Boot 59414 — `PathRequest`·`EndpointRequest` | 0건 | 해당 없음 |
| Security 59333 — `hasIpAddress`·`IpAddressMatcher` / 59273 — `ELRequestMatcher` | 0건 / 0건 | 해당 없음 |
| Framework 59374 — `allowedFields`·`@InitBinder` / 59430·59431 — SpEL 파서 | 0건 / 0건 | 해당 없음 |
| Framework 59419 — HTTP 클라이언트 관측(RestClient 등) | 0건(외부 호출은 `HttpURLConnection`) | 해당 없음 |
| Framework 59398 — content negotiation favor-parameter | 미설정 | 해당 없음 |
| Tomcat — HTTP/2 / WebSocket 엔드포인트 / AJP | 미설정 / 0건 / 0건 | 해당 없음 |
| Jackson — `@JsonTypeInfo`·default typing / Path 필드 | 0건 / 0건 | 해당 없음 |
| Logback — Sifting·SocketReceiver | 설정 파일 없음 | 해당 없음 |
| Hibernate — `json_functions_enabled` | 미설정(기본 false) | 해당 없음 |
| Commons Codec — Blake3 | 0건 | 해당 없음 |
| OWASP sanitizer — `allowTextIn` / `allowAttributes` | 0건 / 5곳 | vqwm 해당 없음 / 47x2 해당 가능성 높음 |
| Thymeleaf — 전처리 `__${…}__` / `th:inline="javascript"` | 0건 / 16 템플릿(덤프 유래 값 포함) | 2wmw 조건 근거 없음 / 77qc 해당 가능성 높음 |

## 4. AI 교차 검토

- 방법: 가설·판정을 주지 않은 독립 에이전트에게 구성요소와 버전만 주고, 2026-08-01 이후 1차 공지를 대조하게 했다.
- **일치**: Jackson·MariaDB 공지, Java4Shell 버전 판정, OpenSSH KEV 해당 없음.
- **에이전트만 찾은 것**: Spring 11/19, Tomcat 11.0.26~29, Thymeleaf, Logback, OWASP sanitizer, Commons Codec, Hibernate, Java 10월 CPU, gdb RHSA. → OSV 에 반영되지 않은 공지가 많다(1절).
- **내가 찾고 에이전트가 못 본 것**:
  - 비인증 Base64 도달 경로 2곳 실측. 에이전트는 이를 추정으로만 적었다.
  - CPU 판정
  - 코드 조건 판정(3.6)
  - Tomcat 11.0.30 의 Central 게시
- **불일치**: Tomcat 11.0.30 — 에이전트는 "미출시"(보안 페이지 기준), Central 에는 12-09 게시. 둘 다 사실로 기록한다.
- **에이전트가 열지 못한 1차 출처**:
  - openjdk.org·Oracle 공지(403) — Java4Shell 의 정확한 디코더 종류와 입력 크기 조건은 1차로 확인하지 못했다.
  - Rocky RLSA 원문 — RHSA 로 대신했다.
  - 일부 Thymeleaf·MariaDB GHSA 의 개별 범위

## 5. 즉시 조치 권고 (S11 을 기다리지 않는 것 — 계획 2A절 원칙 6)

| # | 대상 | 조치 | 확인 방법 |
|---|---|---|---|
| A | **사내망 서버(2.7.10)** | Java4Shell 노출 확인 | 실행 중 JVM 의 `-version` 이 21.0.13.1 미만이고 `grep -c avx512vbmi /proc/cpuinfo` 가 1 이상이면 **비인증 RCE 후보** → B 를 즉시 |
| B | JDK(이 호스트·사내망) | Temurin `21.0.13.1+2` 이상으로 교체. 당장 못 하면 `-XX:-UseBASE64Intrinsics` | `jcmd <pid> VM.flags -all` → `UseBASE64Intrinsics = false` |
| C | 호스트 OS | 보안 업데이트 적용. 최소 kernel(553.193.1, 재부팅)·gdb(8.2-20.1)·openssh(-35)·glibc·openssl·sudo | `dnf updateinfo list --security` 에서 심각·중요 0건 |
| D | 라이브러리 | 상향 릴리스 1회로 묶는다: Boot 4.1.3(→ Framework 7.0.11 · Security 7.1.3 · Jackson 3.1.8 · Thymeleaf 3.1.7) + `tomcat.version` 11.0.29↑ + `logback.version` 1.6.8 + MariaDB 3.4.5↑ + OWASP sanitizer 20261103.2 | `mvn test` 1450건 + 기동·서빙 스모크 + OSV 재대조 |

- A·B·C 는 코드 변경이 아니라 운영 작업이다.
- D 는 코드(`pom.xml`) 변경이다. 조사 단계 원칙(코드 무수정)의 예외이므로 **사용자 승인 후** 진행한다.

### 5.1 결정과 진행 (2026-12-11)

| # | 상태 |
|---|---|
| A | **건너뜀(사용자 결정).** 사내망 서버의 Java4Shell 노출 여부는 미확인으로 남는다. S11 대장에 '미확인 — 사용자 결정'으로 올린다 |
| B | 결정 대기. ⚠ JDK 는 tarball 설치(`/usr/lib/jvm/jdk-21.0.12.1+1`, RPM 아님)라 **C 의 dnf 업데이트로는 바뀌지 않는다** |
| C | **완료(12-11, 사용자).** kernel·gdb·sudo·glibc·openssl(21:08~21:54) + openssh(22:03, sshd 재시작) 갱신, 재부팅 완료(5.2) |
| D | **완료(12-11 22:23 운영 반영).** 사용자 승인 후 `pom.xml` 을 고치고 재기동했다(5.3) |

**C 이후 재개할 때 확인할 것**
1. 앱 기동 여부: 이 호스트에는 자동 기동 수단이 없다(systemd 유닛·`@reboot`·`rc.local` 모두 없음). 재부팅했다면 18080 이 내려가 있다. 기동은 `bash restart.sh`(JAR 이름이 없는 단독 명령, 함정 45)로 하고, `CLAUDE.md` 의 기동 검증 명령으로 확인한다.
2. 커널: `uname -r` 이 4.18.0-553.193.1 이상이어야 한다(Critical RHSA-2026:107608). 재부팅하지 않았다면 새 커널이 적용되지 않은 상태다.
3. 패키지: `rpm -q gdb openssh openssh-clients glibc openssl-libs sudo` 가 각각 8.2-20.1 / 8.0p1-35 이상이고, glibc·openssl·sudo 도 최신이어야 한다.
4. 남은 공지: `dnf updateinfo list --security` 를 다시 세어 '심각·중요' 잔여 건수를 이 절에 적는다. 계획 이전 집계는 611건(심각 9·중요 385)이었다.
5. 판정 갱신: S9-0-002·S9-0-003 의 상태를 '조치됨'으로 바꾼다. S9-0-003 의 근본 대책(gdb 격리·비 root)은 S4 에 그대로 남는다.
6. DB 서버(192.168.56.9)도 함께 재부팅했다면 MariaDB 는 수동 기동이 필요하다. 그 호스트에는 systemd 유닛이 없다.

### 5.2 C 이후 확인 결과 (2026-12-11 재개 시점, 읽기 전용)

`dnf history` 103~107 기준으로 사용자가 `update kernel`·`gdb`·`sudo`·`glibc`·`openssl` 을 패키지별로 실행했다. 21:47 에 재부팅했다.

| # | 항목 | 결과 |
|---|---|---|
| 1 | 앱 | **기동됨.** 21:54 에 18080 으로 떴다(2.7.11, root). `Started HeapAnalyzerApplication` 가 로그에 있고, `GET /login` 이 200 이다 |
| 2 | 커널 | **충족.** `4.18.0-553.193.1` 로 실행 중이다. 구 커널 553.100.1 패키지는 아직 설치돼 있다(실행 중 아님) |
| 3 | 패키지 | gdb `8.2-20.1` **충족** · glibc `2.28-251.el8_10.55` · openssl-libs `1.1.1k-19` · sudo `1.9.5p2-2` — 세 패키지는 남은 공지가 없다. openssh 는 처음 확인 때 `8.0p1-25` 였고, 사용자가 22:03 에 **`8.0p1-35` 로 올렸다**(openssh·clients·server, 남은 공지 0) |
| 4 | 남은 공지 | 고유 공지 **591건(심각 9 · 중요 378 · 보통 192 · 낮음 12)**. 611건에서 20건이 줄었다. 심각 9건은 kernel-tools·perf·python3-perf·bpftool(커널 유저랜드 도구 4건), ca-certificates, edk2-ovmf, unbound, webkit2gtk3 이다. 패키지 줄 수로는 컨테이너 계열(slirp4netns·fuse-overlayfs·criu·containers-common·conmon)이 가장 많다 |
| 5 | 판정 | S9-0-003 은 **조치됨**(gdb 패키지 기준)이다. S9-0-002 는 처음 확인 때 부분 조치였고, openssh 를 갱신한 뒤 **조치됨**으로 바꿨다. 커널 Critical 도 해소됐다 |
| 6 | DB | `192.168.56.9:3306` 에 연결된다. 앱도 정상 기동했다 |

- JDK 는 여전히 `21.0.12.1+1` 이다(B 미결정). 이 호스트는 `avx512vbmi` 가 0 이라 취약 경로가 실행되지 않는다는 판정은 그대로다.
- openssh 갱신 뒤 다시 세면 고유 공지는 **582건(심각 9 · 중요 375 · 보통 186 · 낮음 12)** 이다. 모두 앱이 쓰지 않는 패키지(커널 도구·컨테이너·webkit·unbound 등)다. S9(상시 관리)에서 업데이트하거나 제거하는 방안을 본다.

### 5.3 D 라이브러리 일괄 상향 결과 (2026-12-11)

상세는 `docs/SECURITY_AUDIT_OSS_CVE.md` 8절에 있다.

| 구성요소 | 조치 전 | 조치 후 | 해당 발견 |
|---|---|---|---|
| Spring Boot · Framework · Security · Session | 4.1.1 · 7.0.9 · 7.1.1 · 4.1.1 | **4.1.3 · 7.0.11 · 7.1.3 · 4.1.2** | S9-0-008 |
| Jackson 3 | 3.1.5 | **3.1.8** | S9-0-005 |
| Thymeleaf | 3.1.5 | **3.1.7** | S9-0-004 |
| Tomcat (`tomcat.version`) | 11.0.25 | **11.0.30** — 12-08 출시 공지·보안 페이지 게시 확인 | S9-0-007 |
| Logback (`logback.version`) | 1.6.3 | **1.6.8** | S9-0-010 |
| MariaDB Connector/J | 3.4.2 | **3.4.5** | S9-0-006 |
| OWASP sanitizer | 20260313.1 | **20261110.1** — 권고 20261103.2 이후 최신 | S9-0-009 |
| Hibernate | 7.4.5 | 7.4.15 (Boot 관리) | S9-0-010 |

검증
- `mvn test` 1450건 통과(라이브 4건 skip)로 조치 전 기준선과 같다.
- OSV 재대조: 런타임 좌표 118개에서 **적중 0**(조치 전 3)
- 금지 의존성(guava·log4j-api·Jackson 2 databind)은 없다.
- sanitizer 회귀: MAT HTML 1,363개 중 4개가 다르다. 차이는 `<pre>` 안 CRLF → LF 뿐이라 화면은 같다.
- 세션 호환: Security 직렬화 클래스 `serialVersionUID` 동일 → 재로그인이 필요 없다.
- 운영 기동·서빙 스모크 정상(22:23, 16.8초)

남은 일
- JDBC `allowLocalInfile=false`·DB TLS → S5
- Thymeleaf·sanitizer 실제 동작 재현 → S3
- ~~로그인 후 기능 스모크 → 운영자~~ — **완료(2026-12-13, 사용자 확인).** v2.7.13(Boot 4.1.3 상향 + CSRF 전면 적용) 운영본에서 로그인 후 기능이 정상이다
- 사내망·k8s 재배포 → 사용자 일정

## 6. 가설 판정과 계획 반영

| 가설 | 판정 |
|---|---|
| H16 Java4Shell | **확인** — 버전 미달, 비인증 도달 경로 2곳 실측, 이 호스트는 CPU 미지원, 사내망 미확인(S9-0-001) |
| H20 09-11 이후 공지 미대조 | **확인** — S9-0-004~010 |
| H22(신규) 덤프 유래 문자열의 JS 인라이닝 XSS | S3 로 넘긴다(S9-0-004) |
| H3·H8 | gdb RHSA 로 업로드 → root gdb 경로의 위험이 커졌다 — S4 에서 확정 |
| H17 Java 1.8 사용처 | S9 로 넘긴다 |

## 7. 다음 단계

S1(공격 표면 인벤토리). 즉시 조치 중 남은 것은 B(JDK, 사용자가 나중에 진행)뿐이다.
