/* ──────────────────────────────────────────────────────────────
 * /settings/llm > Prompt Security 탭 — 사내 PS 연동 설정·연결 시험 (관리자 전용, 2026-12-21)
 *
 * 이 파일은 관리자에게만 링크된다(th:if isAdmin). 탭 전환은 llm-guard-admin.js 가 하고, 이 탭이 처음 열릴 때
 * window.PromptSecurityAdmin.load() 를 부른다. API 는 /api/admin/prompt-security/** (SecurityConfig ADMIN + CSRF).
 *
 * APP-ID 칸 규약(RAG 시크릿 칸과 같다): 빈 칸 = 저장값 유지, '지우기' 체크 = 삭제, 그 밖 = 새 값.
 * 서버는 마스킹 문자열만 돌려주며, 그 값은 placeholder 로만 쓴다(칸에 채우지 않는다).
 * ────────────────────────────────────────────────────────────── */
(function () {
    'use strict';

    var API = '/api/admin/prompt-security';
    var esc = function (s) { return Common.escHtml(s == null ? '' : String(s)); };
    var toast = function (m, t) { Common.toast(m, t); };
    function $(id) { return document.getElementById(id); }
    function ignored(tag, e) { Common.logIgnored('[PromptSecurityAdmin] ' + tag, e); }
    function failed(tag, e) { Common.logError('[PromptSecurityAdmin] ' + tag, e); }

    /** fetchJSON 오류에서 서버 한국어 문구를 꺼낸다(함정 14). */
    function errMsg(e) {
        if (!e) return '요청에 실패했습니다.';
        if (e.sessionExpired || e.rateLimited || e.dbUnavailable) return e.message;
        if (e.body) {
            try {
                var d = JSON.parse(e.body);
                if (d && d.error) return d.error;
            } catch (pe) { ignored('오류 본문 파싱 — JSON 아님', pe); }
        }
        if (e.status) return '요청에 실패했습니다 (HTTP ' + e.status + ')';
        return e.message || '요청에 실패했습니다.';
    }

    var current = null;
    var bound = false;

    function radioValue(name) {
        var r = document.querySelector('input[name="' + name + '"]:checked');
        return r ? r.value : null;
    }
    function setRadio(name, value) {
        document.querySelectorAll('input[name="' + name + '"]').forEach(function (r) { r.checked = r.value === value; });
    }
    function num(id) {
        var v = $(id).value.trim();
        return /^\d{1,6}$/.test(v) ? parseInt(v, 10) : v;   // 형식 오류는 서버가 한국어로 알려 준다
    }

    function fill(d) {
        current = d;
        $('psEnabled').checked = !!d.enabled;
        setRadio('psMode', d.mode);
        $('psProtectUrl').value = d.protectUrl || '';
        $('psFileUrl').value = d.fileUrl || '';
        $('psAppId').value = '';
        $('psAppId').disabled = false;
        $('psAppId').placeholder = d.appIdSet ? (d.appIdMasked || '****') + ' (바꿀 때만 입력)' : 'APP-ID 입력';
        $('psClearAppId').checked = false;
        $('psClearAppId').parentNode.hidden = !d.appIdSet;
        var st = !d.appIdSet ? '저장된 APP-ID 없음'
            : !d.appIdHealthy ? '저장된 APP-ID 를 읽을 수 없습니다(' + (d.appIdIssue || '손상') + ') — 다시 입력하세요'
            : '저장됨';
        $('psAppIdState').textContent = st;
        $('psCheckPrompt').checked = !!d.checkPrompt;
        $('psCheckResponse').checked = !!d.checkResponse;
        $('psCheckFile').checked = !!d.checkFile;
        setRadio('psFailOpen', d.failOpen ? 'true' : 'false');
        $('psConnectTimeout').value = d.connectTimeoutSeconds;
        $('psReadTimeout').value = d.readTimeoutSeconds;
        $('psFileMaxWait').value = d.fileMaxWaitSeconds;
        $('psFileMaxWait').max = d.fileMaxWaitCapSeconds || 180;
        $('psFilePolicy').value = d.filePolicyName || '';
        $('psSslVerify').checked = !!d.sslVerify;
        renderState(d);
    }

    function renderState(d) {
        var note = $('psStateNote');
        if (d.active) {
            note.innerHTML = '<b>사용 중</b> — 모드 <b>' + esc(d.mode === 'PROTECT' ? 'Protect' : 'Detect') + '</b>. '
                + (d.mode === 'PROTECT'
                    ? '검사 결과에 따라 차단·가림을 적용합니다.'
                    : '검사하고 기록만 합니다(차단·가림 없음). 결과는 \'탐지 이력\' 탭에서 봅니다.')
                + ' 민감정보 탐지의 입력 점검·출력 가림은 Prompt Security 가 대신합니다.';
        } else if (d.enabled) {
            note.innerHTML = '<b>켜져 있지만 동작하지 않습니다</b> — APP-ID 또는 검사 API URL 이 없습니다. 민감정보 탐지가 계속 동작합니다.';
        } else {
            note.textContent = '사용하지 않음 — 민감정보 탐지(자체 규칙)가 입력 점검·출력 가림을 합니다.';
        }
    }

    /** 폼 → 요청 본문. 시험(forTest)은 지우기 체크를 보내지 않는다. */
    function payload(forTest) {
        var p = {
            enabled: $('psEnabled').checked,
            mode: radioValue('psMode') || 'DETECT',
            protectUrl: $('psProtectUrl').value.trim(),
            fileUrl: $('psFileUrl').value.trim(),
            checkPrompt: $('psCheckPrompt').checked,
            checkResponse: $('psCheckResponse').checked,
            checkFile: $('psCheckFile').checked,
            failOpen: radioValue('psFailOpen') !== 'false',
            connectTimeoutSeconds: num('psConnectTimeout'),
            readTimeoutSeconds: num('psReadTimeout'),
            fileMaxWaitSeconds: num('psFileMaxWait'),
            filePolicyName: $('psFilePolicy').value.trim(),
            sslVerify: $('psSslVerify').checked
        };
        var id = $('psAppId').value.trim();
        if (id) p.appId = id;
        if (!forTest && $('psClearAppId').checked) p.clearAppId = true;
        return p;
    }

    function load() {
        bindOnce();
        Common.fetchJSON(API + '/settings').then(function (d) {
            if (d.success !== true) throw new Error(d.error || '조회 실패');
            fill(d);
        }).catch(function (e) {
            failed('설정 조회', e);
            $('psStateNote').textContent = '설정을 불러오지 못했습니다: ' + errMsg(e);
        });
    }

    function save(btn) {
        var p = payload(false);
        if (p.clearAppId && p.enabled) {
            toast('사용 중에는 APP-ID 를 지울 수 없습니다. 먼저 사용을 끄세요.', 'error');
            return;
        }
        if (current && p.mode === 'PROTECT' && current.mode !== 'PROTECT' && p.enabled) {
            if (!window.confirm('Protect 모드로 바꾸면 Prompt Security 판정에 따라 AI 요청·응답이 차단되거나 가려집니다. 바꿀까요?')) return;
        }
        btn.disabled = true;
        $('psSaveState').textContent = '저장 중…';
        Common.fetchJSON(API + '/settings', { method: 'POST', body: JSON.stringify(p) }).then(function (d) {
            if (d.success !== true) throw new Error(d.error || '저장 실패');
            fill(d);
            $('psSaveState').textContent = '';
            toast(d.persisted ? 'Prompt Security 설정을 저장했습니다.' : (d.warning || '적용됐지만 저장에 실패했습니다.'),
                d.persisted ? 'success' : 'error');
            if (window.LlmGuardAdmin) window.LlmGuardAdmin.reloadSettings();
        }).catch(function (e) {
            failed('설정 저장', e);
            $('psSaveState').textContent = '';
            toast('저장 실패: ' + errMsg(e), 'error');
        }).then(function () { btn.disabled = false; });
    }

    function runTest(btn) {
        var p = payload(true);
        p.text = $('psTestText').value;
        var box = $('psTestResult');
        btn.disabled = true;
        box.hidden = false;
        box.textContent = '시험 중…';
        Common.fetchJSON(API + '/test', { method: 'POST', body: JSON.stringify(p) }).then(function (d) {
            renderTest(d);
        }).catch(function (e) {
            failed('연결 시험', e);
            box.innerHTML = '<span class="lg-badge lg-b-block">실패</span> ' + esc(errMsg(e));
        }).then(function () { btn.disabled = false; });
    }

    var ACTION_TEXT = { log: '통과(log)', modify: '가림(modify)', block: '차단(block)' };

    function renderTest(d) {
        var box = $('psTestResult');
        var rows = [];
        function row(k, v) { rows.push('<dt>' + esc(k) + '</dt><dd>' + v + '</dd>'); }
        var head;
        if (d.success) {
            var cls = d.action === 'block' ? 'lg-b-block' : d.action === 'modify' ? 'lg-b-mask' : 'lg-b-ok';
            head = '<span class="lg-badge lg-b-ok">연결 성공</span> 판정 <span class="lg-badge ' + cls + '">'
                + esc(ACTION_TEXT[d.action] || d.action) + '</span>';
        } else {
            head = '<span class="lg-badge lg-b-block">실패</span> ' + esc(d.error || '');
        }
        if (d.httpStatus) row('HTTP 상태', esc(d.httpStatus));
        if (d.errorCode) row('오류 코드', esc(d.errorCode));
        if (d.success) {
            row('monitor_only', d.monitorOnly ? 'true (PS 정책이 Detect)' : 'false');
            row('위반 정책', d.violations && d.violations.length ? esc(d.violations.join(', ')) : '없음');
            if (d.modifiedText != null) row('가린 문구', esc(d.modifiedText));
            if (d.promptResponseId) row('추적 ID', esc(d.promptResponseId));
            if (d.psLatencyMs != null) row('PS 처리 시간', esc(d.psLatencyMs) + 'ms');
        }
        if (d.elapsedMs != null) row('왕복 시간', esc(d.elapsedMs) + 'ms');
        box.innerHTML = head
            + (rows.length ? '<dl class="ps-kv" style="margin:8px 0 0">' + rows.join('') + '</dl>' : '')
            + (d.warning ? '<div class="ps-warn">' + esc(d.warning) + '</div>' : '');
    }

    function bindOnce() {
        if (bound) return;
        bound = true;
        $('psSave').addEventListener('click', function () { save(this); });
        $('psRunTest').addEventListener('click', function () { runTest(this); });
        $('psClearAppId').addEventListener('change', function () {
            $('psAppId').disabled = this.checked;
            if (this.checked) $('psAppId').value = '';
        });
    }

    window.PromptSecurityAdmin = { load: load };
})();
