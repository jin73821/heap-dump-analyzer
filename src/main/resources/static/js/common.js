/*
 * common.js — 페이지간 공통 헬퍼.
 *
 * window.Common 네임스페이스 하나에 모든 헬퍼를 노출.
 * 페이지 인라인 스크립트보다 먼저 로드되어야 한다 (banner.html 에서 로드).
 *
 * 신규 코드는 Common.* 사용 권장. 기존 페이지의 동명 함수(escHtml 등) 는
 * 호환성을 위해 그대로 유지 — 별도 PR 에서 점진적으로 마이그레이션.
 */
(function (global) {
    'use strict';

    var Common = global.Common || {};

    /*
     * 삼킨 예외를 남기는 두 헬퍼 (2026-09-09 정적분석 04.02 조치).
     *
     * 빈 catch 는 "정상 폴백"과 "조용한 실패"를 구분할 수 없게 만든다 —
     * 최소한 무엇을 흡수했는지는 남긴다. 두 함수 모두 **스스로 throw 하지 않도록**
     * typeof 가드만 쓴다(내부에 try 를 두면 그 catch 가 다시 빈 블록이 된다).
     *
     *   logIgnored — 기능적으로 정당한 폴백(스토리지 차단·구형 브라우저 등).
     *                console.debug 라 브라우저 기본 로그 레벨에서는 보이지 않는다.
     *   logError   — 흡수했지만 알려야 하는 오류. console.warn.
     */
    Common.logIgnored = function (tag, e) {
        if (global.console && global.console.debug) {
            global.console.debug(tag + ' 예외를 폴백 처리:', (e && e.message) || e);
        }
    };

    Common.logError = function (tag, e) {
        if (global.console && global.console.warn) {
            global.console.warn(tag + ' 오류:', (e && e.message) || e);
        }
    };

    /* common.js 자신은 Common 이 아직 완성되기 전에도 쓰므로 지역 별칭을 둔다. */
    function ignored(where, e) { Common.logIgnored('[Common] ' + where, e); }

    /**
     * HTML 이스케이프 — `&`, `<`, `>`, `"`, `'` 를 안전한 문자 참조로 변환.
     * null/undefined 는 빈 문자열로 처리.
     */
    Common.escHtml = function (s) {
        if (s == null) return '';
        return String(s)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    };

    /** CSRF 토큰 (meta 태그에서 추출, 없으면 null) */
    Common.csrfToken = function () {
        var m = document.querySelector('meta[name="_csrf"]');
        return m ? m.content : null;
    };

    /** CSRF 헤더 이름 (meta 태그에서 추출, 기본 X-CSRF-TOKEN) */
    Common.csrfHeaderName = function () {
        var m = document.querySelector('meta[name="_csrf_header"]');
        return m ? m.content : 'X-CSRF-TOKEN';
    };

    /**
     * EventSource 처럼 헤더를 못 붙이는 GET 에 CSRF 토큰을 쿼리로 싣는다(보안 조치 S1-003, 2026-12-12).
     * 서버(SecurityConfig.STATE_CHANGING_GET_PATHS)는 열기만 해도 작업이 시작되는 SSE 에 토큰을 요구한다.
     */
    Common.withCsrfParam = function (url) {
        var t = Common.csrfToken();
        if (!t) return url;
        return url + (String(url).indexOf('?') >= 0 ? '&' : '?') + '_csrf=' + encodeURIComponent(t);
    };

    /*
     * 같은 출처로 가는 모든 fetch·XHR 에 CSRF 헤더 자동 부착 (보안 조치 S1-004·S1-008, 2026-12-12 — FRONTEND.md 함정 102).
     *
     * 종전엔 /api/** 대부분이 CSRF 면제라 페이지 코드가 fetch/XHR 를 토큰 없이 불렀다(직접 fetch 80여 곳·업로드 XHR 5곳).
     * 서버가 면제를 없애면서 호출부를 하나씩 고치는 대신 여기서 한 번에 붙인다.
     *  - 이미 같은 이름의 헤더가 있으면 건드리지 않는다(Common.fetchJSON·memo.js 등은 스스로 붙인다).
     *  - 다른 출처로는 절대 붙이지 않는다 — 토큰이 밖으로 새면 안 된다.
     *  - GET 에도 붙인다. 서버는 상태를 바꾸는 GET(분석 시작 SSE 등)에도 토큰을 요구하고, 그 밖의 GET 에는 무해하다.
     * banner.html 이 이 파일을 싣는다. 배너 없는 화면(login.html)은 호출부가 직접 헤더를 붙인다.
     */
    function sameOrigin(url) {
        try {
            return new URL(String(url), global.location.href).origin === global.location.origin;
        } catch (e) {
            ignored('sameOrigin — URL 해석 불가, 토큰을 붙이지 않음', e);
            return false;
        }
    }

    if (typeof global.fetch === 'function' && !global.fetch.__csrfWrapped) {
        var nativeFetch = global.fetch;
        var csrfFetch = function (input, init) {
            try {
                var token = Common.csrfToken();
                var isRequest = typeof global.Request === 'function' && input instanceof global.Request;
                var url = isRequest ? input.url : input;
                if (token && sameOrigin(url)) {
                    var name = Common.csrfHeaderName();
                    var h = new Headers((init && init.headers) || (isRequest ? input.headers : undefined) || {});
                    if (!h.has(name)) {
                        h.set(name, token);
                        init = Object.assign({}, init || {}, { headers: h });
                    }
                }
            } catch (e) {
                ignored('fetch CSRF 헤더 부착', e);
            }
            return nativeFetch.call(global, input, init);
        };
        csrfFetch.__csrfWrapped = true;
        global.fetch = csrfFetch;
    }

    if (typeof global.XMLHttpRequest === 'function' && !global.XMLHttpRequest.prototype.__csrfWrapped) {
        var xp = global.XMLHttpRequest.prototype;
        var nativeOpen = xp.open, nativeSetHeader = xp.setRequestHeader, nativeSend = xp.send;
        xp.open = function (method, url) {
            this.__csrfUrl = url;
            this.__csrfHeaderSet = false;
            return nativeOpen.apply(this, arguments);
        };
        xp.setRequestHeader = function (name) {
            if (String(name).toLowerCase() === String(Common.csrfHeaderName()).toLowerCase()) this.__csrfHeaderSet = true;
            return nativeSetHeader.apply(this, arguments);
        };
        xp.send = function () {
            try {
                var token = Common.csrfToken();
                if (token && !this.__csrfHeaderSet && this.__csrfUrl != null && sameOrigin(this.__csrfUrl)) {
                    nativeSetHeader.call(this, Common.csrfHeaderName(), token);
                    this.__csrfHeaderSet = true;
                }
            } catch (e) {
                ignored('XHR CSRF 헤더 부착', e);
            }
            return nativeSend.apply(this, arguments);
        };
        xp.__csrfWrapped = true;
    }

    /**
     * AI 채팅 전송이 HTTP 오류로 끝났을 때의 Error. 사용자가 고칠 수 있는 원인이면 userMessage 를 단다 —
     * 413(본문 상한 초과)을 '네트워크 오류' 로 보이면 같은 내용을 계속 다시 보내게 된다.
     */
    Common.chatHttpError = function (status) {
        var err = new Error('HTTP ' + status);
        err.status = status;
        if (status === 413) err.userMessage = '대화나 첨부가 너무 큽니다. 새 대화를 시작하거나 첨부를 줄여 주세요.';
        return err;
    };

    /**
     * fetch 옵션에 CSRF 헤더 자동 부착.
     * @example Common.fetchJSON('/api/x', { method: 'POST', body: '...' })
     */
    Common.fetchJSON = function (url, opts) {
        opts = opts || {};
        var headers = opts.headers || {};
        if (!headers['Content-Type'] && opts.body) {
            headers['Content-Type'] = 'application/json';
        }
        var token = Common.csrfToken();
        if (token) {
            headers[Common.csrfHeaderName()] = token;
        }
        opts.headers = headers;
        opts.credentials = opts.credentials || 'same-origin';
        return fetch(url, opts).then(function (r) {
            if (!r.ok) {
                return r.text().then(function (t) {
                    // 세션 만료/로그아웃: 서버가 /api/** 에 401 + code=SESSION_EXPIRED 로 응답한다.
                    // (페이지 라우트는 종전대로 /login 리다이렉트 — 여기 오는 건 AJAX 뿐)
                    var expired = r.status === 401;
                    // 호출량 제한: LLM 계열이 429 + errorCode=LLM_* 로 응답한다.
                    // 본문의 한국어 안내가 원인(초당/일일/동시)을 구분하므로 그대로 노출한다.
                    var limited = r.status === 429;
                    var msg = null;
                    if (limited) {
                        try { msg = (JSON.parse(t) || {}).error; }
                        catch (e) { ignored('429 응답 본문 파싱 — JSON 아님, 기본 문구 사용', e); }
                        if (!msg) msg = '요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.';
                    }
                    // DB 연결 불가: 세션 저장소가 DB 라 요청이 필터에서 죽고 /error 가 503 + code=DB_UNAVAILABLE 로 응답한다.
                    // 재로그인 유도가 아니라 '잠시 후 다시' 안내여야 한다(docs/DB_OUTAGE_DISPLAY_PLAN.md ④)
                    var dbDown = Common.isDbUnavailable(r.status, t);
                    if (dbDown) msg = Common.DB_UNAVAILABLE_MESSAGE;
                    // 계정 변경으로 끊긴 세션이면 서버가 이유 문구(error)와 코드(ended)를 준다 — 그 문구를 그대로 보인다
                    var endedMsg = null, endedCode = null;
                    if (expired) {
                        try {
                            var eb = JSON.parse(t) || {};
                            if (typeof eb.ended === 'string' && eb.error) { endedCode = eb.ended; endedMsg = eb.error; }
                        } catch (e) { ignored('401 응답 본문 파싱 — JSON 아님, 기본 문구 사용', e); }
                    }
                    var err = new Error(expired
                        ? (endedMsg || '로그인 세션이 만료되었습니다. 다시 로그인해 주세요.')
                        : ((limited || dbDown) ? msg : 'HTTP ' + r.status + ': ' + (t || r.statusText)));
                    if (endedCode) err.endedCode = endedCode;
                    err.status = r.status;
                    err.body = t;
                    if (expired) err.sessionExpired = true;
                    if (dbDown) { err.dbUnavailable = true; err.code = 'DB_UNAVAILABLE'; Common.noteDbUnavailable(msg); }
                    if (limited) {
                        err.rateLimited = true;
                        var ra = r.headers.get('Retry-After');
                        if (ra) err.retryAfterSeconds = parseInt(ra, 10);
                    }
                    throw err;
                });
            }
            if (_dbDownSeen) Common.noteDbAvailable();   // 장애 뒤 첫 성공 — 배너 스트립을 바로 내린다
            var ct = r.headers.get('content-type') || '';
            if (ct.indexOf('application/json') < 0) return r.text();
            return r.json().then(function (d) {
                Common.noteOutputGuard(d);
                return d;
            });
        });
    };

    /**
     * AI 응답의 민감정보 출력 가림 안내(LLM Guard, 2026-11-26) — 서버가 응답에 outputGuard 를 실으면
     * 한 번 알린다. gc·thread·core 의 AI 결과가 fetchJSON 을 거치므로 여기 한 곳에 둔다.
     * llm-guard.js 가 실린 화면(analyze·compare·ai-chat — common.css 없는 화면 포함)은 그 자체 토스트를,
     * 아니면 Common.toast 를 쓴다. 표시만 하고 던지지 않는다.
     */
    Common.noteOutputGuard = function (d) {
        try {
            var og = d && typeof d === 'object' ? d.outputGuard : null;
            var ps = d && typeof d === 'object' ? d.promptSecurity : null;   // 사내 Prompt Security 가림(2026-12-21)
            var psModified = !!(ps && (ps.promptModified || ps.responseModified));
            if ((!og || !og.count) && !psModified) return false;
            if (window.LlmGuard && typeof window.LlmGuard.noteOutput === 'function') return window.LlmGuard.noteOutput(d);
            if (!og || !og.count) {
                Common.toast('보안 정책(Prompt Security)에 따라 AI 요청·응답의 일부를 가렸습니다.', 'success');
                return true;
            }
            Common.toast((og.message || ('개인정보로 보이는 ' + og.count + '건을 가렸습니다'))
                + ' — AI 응답에서 개인정보로 보이는 값을 서버가 가렸습니다.', 'success');
            return true;
        } catch (e) {
            ignored('출력 가림 안내 표시 실패 — 응답 처리는 계속', e);
            return false;
        }
    };

    /* ── DB 연결 불가 신호 (2026-09-26) ──
       503 + {code:"DB_UNAVAILABLE"} 판정과 문서 이벤트(db:unavailable / db:available)의 단일 출처.
       배너가 이 이벤트로 Database 행·하단 안내 스트립을 즉시 바꾼다(자기 폴링 주기를 기다리지 않는다).
       수동 fetch 경로(live-refresh.js 등)도 같은 헬퍼를 쓴다. */
    Common.DB_UNAVAILABLE_MESSAGE = '데이터베이스에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.';
    var _dbDownSeen = false;
    Common.isDbUnavailable = function (status, bodyText) {
        if (status !== 503 || !bodyText) return false;
        try { var b = JSON.parse(bodyText); return !!(b && b.code === 'DB_UNAVAILABLE'); }
        catch (e) { ignored('503 응답 본문 파싱 — JSON 아님(DB 장애 아님으로 본다)', e); return false; }
    };
    Common.noteDbUnavailable = function (detail) {
        _dbDownSeen = true;
        try { document.dispatchEvent(new CustomEvent('db:unavailable', { detail: { error: detail || Common.DB_UNAVAILABLE_MESSAGE } })); }
        catch (e) { ignored('db:unavailable 이벤트 발행 실패', e); }
    };
    Common.noteDbAvailable = function () {
        _dbDownSeen = false;
        try { document.dispatchEvent(new CustomEvent('db:available')); }
        catch (e) { ignored('db:available 이벤트 발행 실패', e); }
    };

    /* ── 파일 다운로드 (2026-10-29, 함정 71) ──
       Content-Disposition 파일명 해석과 다운로드 실행의 단일 출처.
       ⚠ 정규식은 DownloadFrontContractTest 가 이름으로 뽑아 서버(HttpHeaderValues) 출력과 대조한다 — 이름을 바꾸지 말 것. */
    var DISPO_EXT_RE = /(?:^|;)\s*filename\*\s*=\s*([^';\s]*)'[^']*'([^;\s]+)/i;
    var DISPO_QUOTED_RE = /(?:^|;)\s*filename\s*=\s*"((?:[^"\\]|\\.)*)"/i;
    var DISPO_TOKEN_RE = /(?:^|;)\s*filename\s*=\s*([^;\s"]+)/i;

    /**
     * Content-Disposition → 파일명 (없으면 null).
     * RFC 6266 대로 filename*(UTF-8)이 filename(ASCII 대체값)보다 우선한다 — 서버는 한글을 filename= 에
     * '_' 로 바꿔 넣으므로 앞쪽 filename= 을 먼저 잡으면 '____.xlsx' 로 저장된다.
     */
    Common.filenameFromDisposition = function (cd) {
        if (!cd) return null;
        var m = DISPO_EXT_RE.exec(cd);
        if (m) {
            try {
                if (/^utf-8$/i.test(m[1])) return decodeURIComponent(m[2]);
                return m[2].replace(/%([0-9A-Fa-f]{2})/g, function (all, hex) {   // ISO-8859-1: 바이트 = 코드포인트
                    return String.fromCharCode(parseInt(hex, 16));
                });
            } catch (e) { ignored('filename* 디코딩 실패 — filename 으로 폴백', e); }
        }
        m = DISPO_QUOTED_RE.exec(cd);
        if (m) return m[1].replace(/\\(.)/g, '$1');
        m = DISPO_TOKEN_RE.exec(cd);
        return m ? m[1] : null;
    };

    function downloadError(msg, status, flags) {
        var err = new Error(msg);
        err.status = status;
        if (flags) for (var k in flags) if (Object.prototype.hasOwnProperty.call(flags, k)) err[k] = flags[k];
        return err;
    }

    /** 실패 응답 본문 → 사람이 읽을 문구. 서버 JSON 의 error/message 를 쓰고, 아니면 상태 코드로. */
    function downloadFailMessage(status, bodyText) {
        if (status === 404) return '파일을 찾을 수 없습니다. 이미 삭제되었거나 이동되었을 수 있습니다.';
        if (status === 403) return '이 파일을 내려받을 권한이 없습니다.';
        var detail = null;
        try {
            var b = JSON.parse(bodyText);
            detail = b && (b.error || b.message);
        } catch (e) { ignored('다운로드 오류 본문 파싱 — JSON 아님', e); }
        if (detail) return detail;
        return status >= 500 ? '서버 오류로 파일을 내려받지 못했습니다 (HTTP ' + status + ').'
                             : '파일을 내려받지 못했습니다 (HTTP ' + status + ').';
    }

    /**
     * 파일 다운로드 — **1바이트 Range 요청으로 먼저 확인**한 뒤 브라우저 기본 다운로드로 받는다.
     *
     * 왜 blob 이 아닌가: 힙 덤프는 수 GB 라 fetch→blob 은 전량을 브라우저 메모리(또는 blob 저장소)에 담은 뒤에야
     * 저장이 시작되고, 그동안 진행률도 안 보인다. 반대로 바로 링크를 열면 세션 만료·삭제된 파일·DB 장애가
     * 로그인 화면·빈 화면·JSON 원문으로 보인다. Range 1바이트는 서버가 206 으로 **1바이트만 읽고**
     * Content-Disposition 을 그대로 돌려주므로(HEAD 는 Tomcat 이 파일을 끝까지 읽는다 — 실측) 판정 비용이 없다.
     *
     * @param url  다운로드 URL (경로의 파일명은 호출자가 encodeURIComponent)
     * @param opts { fallbackName } — 응답에 파일명이 없을 때 저장 이름
     * @return Promise<{filename}> / reject Error(.status, .sessionExpired | .dbUnavailable | .notFound | .network)
     */
    Common.downloadFile = function (url, opts) {
        opts = opts || {};
        var ctrl = (typeof AbortController === 'function') ? new AbortController() : null;
        return fetch(url, {
            credentials: 'same-origin',
            cache: 'no-store',
            // X-Requested-With: 비-API 경로(/download/**)의 검증 오류·DB 장애도 HTML 대신 JSON 으로 받는다
            headers: { 'Range': 'bytes=0-0', 'X-Requested-With': 'XMLHttpRequest' },
            signal: ctrl ? ctrl.signal : undefined
        }).catch(function (e) {
            throw downloadError('서버에 연결할 수 없습니다. 네트워크 상태를 확인해 주세요.', 0, { network: true, cause: e });
        }).then(function (r) {
            var ct = (r.headers.get('content-type') || '').toLowerCase();
            // 비-API 경로의 미인증은 302 → /login HTML 200 (fetch 가 따라간다), /api/** 는 401 JSON
            var toLogin = r.redirected && /\/login(?:[/?#]|$)/.test(r.url || '');
            if (r.status === 401 || toLogin) {
                if (ctrl) ctrl.abort();
                throw downloadError('로그인 세션이 만료되었습니다. 다시 로그인해 주세요.', 401, { sessionExpired: true });
            }
            // 206(Range 처리) · 200(중간 장비가 Range 를 지운 경우) · 416(빈 파일 — 범위를 만족할 수 없음)은 내려받을 수 있다
            if (r.status === 206 || r.status === 200 || r.status === 416) {
                var cd = r.headers.get('Content-Disposition');
                if (!cd && ct.indexOf('text/html') >= 0) {
                    if (ctrl) ctrl.abort();
                    throw downloadError('다운로드 대신 웹 페이지가 응답했습니다. 페이지를 새로고침한 뒤 다시 시도해 주세요.', r.status);
                }
                if (ctrl) ctrl.abort();   // 200 이면 본문 전량이 오고 있다 — 여기서 끊는다(실제 수신은 아래 링크가 한다)
                if (_dbDownSeen) Common.noteDbAvailable();
                // 이름이 헤더에 없으면(옛 서버는 한글 이름 헤더가 Tomcat 에서 지워졌다) download 속성이 대신한다
                var name = Common.filenameFromDisposition(cd) || opts.fallbackName || '';
                var a = document.createElement('a');
                a.href = url;
                a.download = name;
                a.style.display = 'none';
                document.body.appendChild(a);
                a.click();
                document.body.removeChild(a);
                return { filename: name };
            }
            return r.text().then(function (t) {
                if (Common.isDbUnavailable(r.status, t)) {
                    Common.noteDbUnavailable(Common.DB_UNAVAILABLE_MESSAGE);
                    throw downloadError(Common.DB_UNAVAILABLE_MESSAGE, r.status, { dbUnavailable: true, code: 'DB_UNAVAILABLE' });
                }
                throw downloadError(downloadFailMessage(r.status, t), r.status, { notFound: r.status === 404 });
            });
        });
    };

    /**
     * 동적 form 에 `_csrf` hidden input 추가.
     * GET → POST 전환에서 사용 (CLAUDE.md 의 동적 폼 패턴).
     */
    Common.appendCsrfToForm = function (form) {
        var token = Common.csrfToken();
        if (!token) return;
        var input = document.createElement('input');
        input.type = 'hidden';
        input.name = '_csrf';
        input.value = token;
        form.appendChild(input);
    };

    /**
     * 살아 있는 토스트를 세로로 다시 쌓는다.
     *
     * ⚠ common.css 의 `.toast` 는 `position: fixed; top: 70px` **고정 좌표**라, 두 개가 동시에
     *   뜨면 같은 자리에 정확히 포개져 글자가 겹쳐 읽힌다(2026-08-29 제보 — Save All 의
     *   "저장 완료" 와 경고 문구). CSS 대신 여기서 top 을 계산하는 이유는 common.css 를 바꾸면
     *   14개 페이지의 `?v=` 캐시 키를 모두 갱신해야 하기 때문이다.
     *
     * ⚠ `.toast-stack` 마커로 이 계열만 센다 — {@link Common.showToast} 의 `#toast` 고정
     *   엘리먼트(servers/server-detail/admin-users)도 `.toast` 클래스를 쓰므로, 두 계열을 함께
     *   쓰는 페이지가 생기면 좌표 계산이 어긋난다.
     */
    function restackToasts() {
        var live = document.querySelectorAll('.toast-stack');
        var top = 70;
        for (var i = 0; i < live.length; i++) {
            live[i].style.top = top + 'px';
            top += live[i].offsetHeight + 8;
        }
    }

    /**
     * 토스트 (settings/llm-settings/rag-settings 계열) — div.toast.toast-{type} 생성 후 자동 제거.
     * CSS 는 common.css 의 .toast/.toast-success/.toast-error/@keyframes toastIn.
     * 동시에 여러 개가 뜨면 위에서부터 세로로 쌓인다(restackToasts).
     * @param ms 표시 시간(기본 2.5초) — 두 문장 이상인 경고는 길게 준다
     */
    Common.toast = function (msg, type, ms) {
        var t = document.createElement('div');
        t.className = 'toast toast-stack toast-' + (type || 'success');
        t.textContent = msg;
        document.body.appendChild(t);
        restackToasts();
        setTimeout(function () {
            t.style.transition = 'opacity .4s';
            t.style.opacity = '0';
            setTimeout(function () { t.remove(); restackToasts(); }, 400);
        }, ms || 2500);
    };

    /**
     * 설정 저장 결과 토스트 (보안 조치 S6-003, FRONTEND.md 함정 136).
     * 서버가 persisted:false 를 주면 '적용은 됐지만 설정 파일에 저장하지 못했다'는 뜻이다 — 성공 문구 대신 warning 을 보인다.
     * 화면의 값은 되돌리지 않는다(서버에는 이미 적용됐다).
     * @return 저장까지 됐으면 true
     */
    Common.savedToast = function (d, okMsg, okType) {
        if (d && d.persisted === false) {
            Common.toast(d.warning || '적용됐지만 설정 파일에 저장하지 못했습니다. 재기동하면 이전 값으로 돌아갑니다.', 'error', 10000);
            return false;
        }
        Common.toast(okMsg, okType || 'success');
        return true;
    };

    /**
     * 토스트 (#toast 고정 엘리먼트 계열 — servers/server-detail/admin/users).
     * 페이지가 `<div id="toast">` 와 .toast.show CSS 를 제공해야 한다.
     */
    Common.showToast = function (msg, type) {
        var t = document.getElementById('toast');
        if (!t) return;
        t.textContent = msg;
        t.className = 'toast ' + type + ' show';
        setTimeout(function () { t.classList.remove('show'); }, 3000);
    };

    /**
     * reload/redirect 를 넘어 전달되는 1회성 토스트 — sessionStorage 에 저장해두면
     * 다음 페이지 로드 시 아래 showPendingToasts() 가 Common.toast 로 표시 후 제거.
     * bulk 삭제처럼 "성공 → location.reload()" 흐름의 성공 피드백용.
     */
    Common.flashToast = function (msg, type) {
        try {
            sessionStorage.setItem('commonFlashToast', JSON.stringify({ m: msg, t: type || 'success' }));
        } catch (e) {
            /* 프라이빗 모드 등 저장 불가 — 피드백만 유실되고 동작은 계속된다 */
            ignored('flashToast 저장 실패(sessionStorage 차단)', e);
        }
    };

    /* 페이지 로드 시 대기 중인 토스트 표시:
       ① sessionStorage 플래시(Common.flashToast) ② 서버 flash attribute 를 담은
       `.flash-data[data-msg][data-type]` 마커 엘리먼트 (form POST → redirect 흐름용). */
    function showPendingToasts() {
        try {
            var raw = sessionStorage.getItem('commonFlashToast');
            if (raw) {
                sessionStorage.removeItem('commonFlashToast');
                var d = JSON.parse(raw);
                if (d && d.m) Common.toast(d.m, d.t);
            }
        } catch (e) {
            ignored('대기 중 토스트 복원 실패(sessionStorage 차단·손상 값)', e);
        }
        var els = document.querySelectorAll('.flash-data[data-msg]');
        Array.prototype.forEach.call(els, function (el, i) {
            var msg = el.getAttribute('data-msg');
            if (!msg) return;
            // 스택 지원(2026-08-29) 후로는 겹치지 않지만, 다건 플래시는 순차로 읽는 편이
            // 이해하기 쉬워 지연을 유지한다.
            setTimeout(function () { Common.toast(msg, el.getAttribute('data-type') || 'success', Number(el.getAttribute('data-ms')) || 0); }, i * 3100);
        });
    }
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', showPendingToasts);
    } else {
        showPendingToasts();
    }

    /** 바이트 사람-읽기 포맷 (FormatUtils.formatBytes JS 미러) */
    Common.formatBytes = function (bytes) {
        if (bytes == null || bytes < 0) return '-';
        if (bytes === 0) return '0 B';
        var units = ['B', 'KB', 'MB', 'GB', 'TB'];
        var i = 0;
        var n = bytes;
        while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
        return n.toFixed(i === 0 ? 0 : 2) + ' ' + units[i];
    };

    /*
     * ── 모션 헬퍼 (2026-09-20) ────────────────────────────────
     * 모달·목록 항목이 나타나고 사라지는 연출을 붙이는 곳이 여러 군데라(메모 변경 이력 창,
     * 현황판 확인/확인 취소, 알림 말풍선) 판정과 대기를 한 곳에 둔다.
     */

    /** OS '동작 줄이기'. 켜져 있으면 애니메이션 없이 바로 붙이고 떼야 한다(끝 이벤트가 오지 않는다). */
    Common.reduceMotion = function () {
        return !!(global.matchMedia && global.matchMedia('(prefers-reduced-motion: reduce)').matches);
    };

    /**
     * 끝 이벤트를 한 번만 받는다 — 숨은 탭처럼 이벤트가 아예 오지 않아도 timeoutMs 뒤에는 반드시 진행한다.
     * 자식에서 올라온 이벤트는 무시하고(모달 골격은 겹쳐 있다), transitionend 는 속성마다 오므로
     * prop 으로 기다릴 속성(가장 오래 걸리는 것)을 지정한다 — 가장 빠른 속성에서 끝내면 연출이 잘린다.
     */
    Common.afterMotion = function (el, eventName, timeoutMs, done, prop) {
        var called = false;
        function fin(ev) {
            if (called || (ev && (ev.target !== el || (prop && ev.propertyName !== prop)))) return;
            called = true;
            el.removeEventListener(eventName, fin);
            done();
        }
        el.addEventListener(eventName, fin);
        global.setTimeout(fin, timeoutMs);
    };

    /*
     * ── 프록시 접두사 (2026-11-27, CLAUDE.md 함정 92) ─────────────
     * 내부망 프록시는 /dump/* 를 앱으로 넘기며 접두사를 떼므로 서버는 접두사를 모른다.
     * 기존 경로(/gc-log 등)는 프록시가 보정해 주지만 /thread-dump 는 보정 대상이 아니라,
     * 화면 경로는 브라우저가 지금 주소로 접두사를 판별해 붙인다. 직접 접속이면 접두사 없음.
     */
    var PROXY_PREFIXES = ['/dump'];
    Common.APP_PREFIX = (function () {
        var p = (global.location && global.location.pathname) || '';
        for (var i = 0; i < PROXY_PREFIXES.length; i++) {
            var px = PROXY_PREFIXES[i];
            if (p === px || p.indexOf(px + '/') === 0) return px;
        }
        return '';
    })();

    /** 루트 기준 화면 경로에 프록시 접두사를 붙인다. 이미 붙어 있으면(프록시가 본문을 고친 경우) 그대로 둔다. */
    Common.appPath = function (path) {
        var px = Common.APP_PREFIX;
        if (!px || typeof path !== 'string' || path.charAt(0) !== '/') return path;
        if (path === px || path.indexOf(px + '/') === 0) return path;
        return px + path;
    };

    /** 접두사를 뗀 경로 — 메뉴 활성 표시처럼 루트 기준으로 비교할 때 쓴다. */
    Common.stripAppPrefix = function (path) {
        var px = Common.APP_PREFIX;
        if (px && typeof path === 'string' && (path === px || path.indexOf(px + '/') === 0)) {
            return path.substring(px.length) || '/';
        }
        return path;
    };

    /** 접두사를 붙여야 하는 화면 경로(프록시가 보정하지 않는 것). 템플릿의 고정 링크는 아래에서 한 번에 고친다. */
    var PREFIXED_PAGES = ['/thread-dump', '/sosreport'];
    function prefixStaticLinks() {
        if (!Common.APP_PREFIX || !global.document) return;
        PREFIXED_PAGES.forEach(function (base) {
            var nodes = global.document.querySelectorAll('a[href^="' + base + '"], [data-href^="' + base + '"]');
            Array.prototype.forEach.call(nodes, function (el) {
                if (el.hasAttribute('href')) el.setAttribute('href', Common.appPath(el.getAttribute('href')));
                if (el.hasAttribute('data-href')) el.setAttribute('data-href', Common.appPath(el.getAttribute('data-href')));
            });
        });
    }
    if (global.document) {
        if (global.document.readyState === 'loading') global.document.addEventListener('DOMContentLoaded', prefixStaticLinks);
        else prefixStaticLinks();
    }

    global.Common = Common;
})(typeof window !== 'undefined' ? window : this);
