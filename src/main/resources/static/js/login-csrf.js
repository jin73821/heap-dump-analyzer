/*
 * login-csrf.js — 로그인 화면의 CSRF 토큰을 제출 직전에 새로 받는다 (2026-12-23, AUTH_SECURITY.md 함정 132)
 *
 * 토큰은 세션에 묶여 있는데, 로그인 화면이 뜬 뒤에도 세션 쿠키가 바뀔 수 있다. 끊긴 세션의 쿠키로 온 요청
 * (다른 탭의 자동 로그아웃·상태 폴링, 늦게 끝난 /logout)마다 서버가 새 세션 쿠키를 내려주기 때문이다.
 * 그러면 화면에 박힌 토큰은 옛 세션의 것이라 로그인이 거부된다. 오래 열어 둬 세션이 끝난 경우도 같다.
 *
 * 별도 API 를 열지 않고 로그인 화면 자신을 다시 받아 토큰만 꺼낸다 — 폼을 제출할 주소와 같은 주소라
 * 프록시(/dump) 경유에서도 함께 동작한다. 실패하면 갖고 있던 토큰으로 그대로 제출한다(서버가 만료 안내로 돌려보낸다).
 */
(function (global) {
    'use strict';

    var TIMEOUT_MS = 4000;   // 응답이 없어도 로그인을 붙잡지 않는다

    function note(what, e) {
        if (global.console && console.debug) console.debug('[LoginCsrf] ' + what, (e && e.message) || e || '');
    }

    /** 지금 쿠키의 세션에 맞는 토큰을 받아 폼과 meta 에 넣는다. 성공 여부로 이행하며 거부되지 않는다. */
    function refresh(form) {
        return new Promise(function (resolve) {
            var done = false;
            function finish(ok) {
                if (done) return;
                done = true;
                global.clearTimeout(timer);
                resolve(ok);
            }
            var timer = global.setTimeout(function () { note('토큰 갱신 시간 초과'); finish(false); }, TIMEOUT_MS);
            try {
                global.fetch(form.action, { credentials: 'same-origin', cache: 'no-store' })
                    .then(function (r) { return r.ok ? r.text() : null; })
                    .then(function (html) {
                        if (done) return;
                        var doc = html ? new global.DOMParser().parseFromString(html, 'text/html') : null;
                        var fresh = doc && doc.querySelector('#loginForm input[name="_csrf"]');
                        var field = form.querySelector('input[name="_csrf"]');
                        if (!fresh || !fresh.value || !field) { finish(false); return; }
                        field.value = fresh.value;
                        var meta = global.document.querySelector('meta[name="_csrf"]');
                        if (meta) meta.setAttribute('content', fresh.value);
                        finish(true);
                    })
                    .catch(function (e) { note('토큰 갱신 실패', e); finish(false); });
            } catch (e) { note('토큰 갱신 실패', e); finish(false); }
        });
    }

    /** 제출을 잠깐 멈추고 토큰을 갱신한 뒤 보낸다. */
    function attach(form) {
        var sending = false;
        form.addEventListener('submit', function (ev) {
            ev.preventDefault();
            if (sending) return;
            sending = true;
            refresh(form).then(function () { form.submit(); });   // submit() 은 submit 이벤트를 다시 내지 않는다
        });
        // 뒤로가기로 되살아난 화면에서 다시 제출할 수 있게
        global.addEventListener('pageshow', function (ev) { if (ev.persisted) sending = false; });
    }

    global.LoginCsrf = { refresh: refresh, attach: attach };

    var form = global.document.getElementById('loginForm');
    if (form) attach(form);
})(window);
