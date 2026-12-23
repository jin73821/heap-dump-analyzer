/* ──────────────────────────────────────────────────────────────
 * /settings/llm > Prompt Security 탭 — 사내 PS 연동 설정·연결 시험 (관리자 전용, 2026-12-21)
 *
 * 이 파일은 관리자에게만 링크된다(th:if isAdmin). 탭 전환은 llm-guard-admin.js 가 하고, 이 탭이 처음 열릴 때
 * window.PromptSecurityAdmin.load() 를 부른다. API 는 /api/admin/prompt-security/** (SecurityConfig ADMIN + CSRF).
 *
 * APP-ID 칸 규약(RAG 시크릿 칸과 같다): 빈 칸 = 저장값 유지, '지우기' 체크 = 삭제, 그 밖 = 새 값.
 * 서버는 마스킹 문자열만 돌려주며, 그 값은 placeholder 로만 쓴다(칸에 채우지 않는다).
 *
 * 사용 토글(2026-12-22): 누르는 즉시 반영하고 결과를 모달로 알린다.
 *   ON  — 필수값이 다 있으면 폼 전체를 바로 저장. 빠진 값이 있으면 저장하지 않고 하위 항목만 풀어 입력을 받는다(저장 전 상태).
 *   OFF — {enabled:false} 만 보낸다. 저장하지 않은 입력은 버리고 저장값으로 되돌린 뒤 하위 항목을 잠근다.
 *   잠겨도 '저장된 APP-ID 지우기' 는 쓸 수 있다 — 서버가 사용 중 삭제를 거부해 OFF 에서만 지울 수 있기 때문이다.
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
    var busy = false;       // 저장 요청 진행 중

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
        syncControls();
    }

    /** 하위 항목 잠금·저장 버튼 상태를 정하는 곳은 여기 하나다. */
    function syncControls() {
        var on = $('psEnabled').checked;
        var clear = $('psClearAppId').checked;
        var open = !!current && on && !busy;
        $('psEnabled').disabled = !current || busy;
        $('psFields').classList.toggle('ps-locked', !on);
        $('psFields').querySelectorAll('input').forEach(function (el) { el.disabled = !open; });
        $('psAppId').disabled = !open || clear;
        $('psClearAppId').disabled = !current || busy;
        $('psSave').disabled = !(open || (current && !busy && clear));
    }

    function setBusy(v) { busy = v; syncControls(); }

    // ── 알림 모달 ─────────────────────────────────────────────
    var noticeReturn = null;

    /** @param html 호출부가 esc 를 거쳐 만든 본문  @param focusEl 닫은 뒤 포커스를 둘 요소 */
    function notice(title, html, focusEl) {
        noticeReturn = focusEl || $('psEnabled');
        $('psNoticeTitle').textContent = title;
        $('psNoticeBody').innerHTML = html;
        $('psNoticeModal').classList.add('open');
        $('psNoticeOk').focus();
    }

    function closeNotice() {
        if (!$('psNoticeModal').classList.contains('open')) return;
        $('psNoticeModal').classList.remove('open');
        if (noticeReturn) noticeReturn.focus();
        noticeReturn = null;
    }

    /** 사용에 필요한데 비어 있는 항목 — [{label, el}]. 형식·범위 검사는 서버가 한다. */
    function missingFields() {
        var out = [];
        function need(id, label) { if (!$(id).value.trim()) out.push({ label: label, el: $(id) }); }
        need('psProtectUrl', '검사 API URL');
        need('psFileUrl', '파일 검사 API URL');
        if (!(current && current.appIdSet && current.appIdHealthy)) need('psAppId', 'APP-ID');
        need('psConnectTimeout', '연결 시간 초과(초)');
        need('psReadTimeout', '응답 시간 초과(초)');
        need('psFileMaxWait', '파일 검사 최대 대기(초)');
        return out;
    }

    function noticeMissing(miss) {
        notice('필수 입력값이 필요합니다',
            '<p>아직 적용되지 않았습니다. 아래 항목을 입력한 뒤 <b>설정 저장</b>을 누르세요.</p><ul>'
            + miss.map(function (m) { return '<li>' + esc(m.label) + '</li>'; }).join('') + '</ul>', miss[0].el);
    }

    function persistWarning(d) {
        return d.persisted ? '' : '<div class="ps-warn">' + esc(d.warning || '적용됐지만 저장에 실패했습니다.') + '</div>';
    }

    /** 켜기 알림의 탐지 안내 — 검사 대상에서 뺀 항목까지 탐지한다고 말하지 않는다. */
    function detectText(d) {
        var t = [];
        if (d.checkPrompt) t.push('입력(프롬프트)');
        if (d.checkResponse) t.push('출력(응답)');
        if (d.checkFile) t.push('채팅 첨부 파일');
        return t.length ? '이제 Prompt Security 로 LLM ' + t.join('·') + '을 탐지합니다.'
            : '검사 대상이 선택되지 않아 LLM 입출력을 탐지할 수 없습니다. 검사 대상을 선택한 뒤 설정 저장을 누르세요.';
    }

    function noticeOn(d) {
        notice('Prompt Security 사용을 켰습니다',
            '<p>설정이 저장되어 바로 적용됩니다. <b>' + esc(detectText(d)) + '</b></p><p>동작 모드: <b>' + (d.mode === 'PROTECT' ? 'Protect' : 'Detect') + '</b> — '
            + (d.mode === 'PROTECT' ? '검사 결과에 따라 차단·가림을 적용합니다.' : '검사하고 기록만 합니다.') + '</p>'
            + '<p>민감정보 탐지의 입력 점검·출력 가림은 Prompt Security 가 대신합니다.</p>' + persistWarning(d));
    }

    function toggleEnabled() {
        if ($('psEnabled').checked) turnOn(); else turnOff();
    }

    function turnOn() {
        $('psClearAppId').checked = false;   // OFF 에서 표시해 둔 '지우기' 는 사용과 함께 쓸 수 없다
        syncControls();
        var miss = missingFields();
        if (miss.length) {
            $('psSaveState').textContent = '저장 전 — 아직 적용되지 않았습니다.';
            noticeMissing(miss);
            return;
        }
        if (!confirmProtect(payload(false))) { fill(current); return; }
        post(payload(false), noticeOn, function (e) {
            if (e && e.status === 400) {   // 값 형식 오류 — 고칠 수 있게 풀어 둔다
                $('psSaveState').textContent = '저장 전 — 아직 적용되지 않았습니다.';
                notice('사용을 켜지 못했습니다',
                    '<p>' + esc(errMsg(e)) + '</p><p>값을 고친 뒤 <b>설정 저장</b>을 누르세요.</p>');
                return;
            }
            fill(current);
            notice('사용을 켜지 못했습니다', '<p>' + esc(errMsg(e)) + '</p>');
        });
    }

    /** 끄기 모달 두 경로(저장된 사용 끄기 · 저장 전 켜기 취소)가 같이 쓴다. */
    var OFF_TEXT = '<b>이제 Prompt Security 로 LLM 입출력을 탐지할 수 없습니다.</b>';

    function turnOff() {
        if (!current.enabled) {   // 저장 전 ON 을 되돌림 — 서버에 보낼 것이 없다
            fill(current);
            $('psSaveState').textContent = '';
            notice('Prompt Security 를 사용하지 않습니다',
                '<p>' + OFF_TEXT + '</p><p>저장하지 않은 입력값은 되돌렸습니다.</p>');
            return;
        }
        post({ enabled: false }, function (d) {
            notice('Prompt Security 사용을 껐습니다',
                '<p>바로 적용됩니다. ' + OFF_TEXT + '</p>'
                + '<p>민감정보 탐지(자체 규칙)의 설정에 따라 입력 점검·출력 가림이 다시 동작합니다.</p>'
                + '<p>입력해 둔 설정값과 APP-ID 는 그대로 보관됩니다.</p>' + persistWarning(d));
        }, function (e) {
            fill(current);
            notice('사용을 끄지 못했습니다', '<p>' + esc(errMsg(e)) + '</p>');
        });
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

    /** Protect 로 바꿀 때 한 번 더 묻는다. */
    function confirmProtect(p) {
        if (!current || p.mode !== 'PROTECT' || current.mode === 'PROTECT' || !p.enabled) return true;
        return window.confirm('Protect 모드로 바꾸면 Prompt Security 판정에 따라 AI 요청·응답이 차단되거나 가려집니다. 바꿀까요?');
    }

    /** 설정 저장 공통 — 성공하면 폼을 응답으로 채운 뒤 onOk(응답), 실패하면 onFail(오류). 알림 전에 잠금을 푼다. */
    function post(p, onOk, onFail) {
        setBusy(true);
        $('psSaveState').textContent = '적용 중…';
        Common.fetchJSON(API + '/settings', { method: 'POST', body: JSON.stringify(p) }).then(function (d) {
            if (d.success !== true) throw new Error(d.error || '저장 실패');
            busy = false;
            fill(d);
            $('psSaveState').textContent = '';
            onOk(d);
            if (window.LlmGuardAdmin) window.LlmGuardAdmin.reloadSettings();
        }).catch(function (e) {
            failed('설정 저장', e);
            setBusy(false);
            $('psSaveState').textContent = '';
            onFail(e);
        });
    }

    function save() {
        // OFF 에서 저장할 수 있는 것은 APP-ID 지우기뿐이다
        var p = $('psEnabled').checked ? payload(false) : { enabled: false, clearAppId: $('psClearAppId').checked };
        if (p.clearAppId && p.enabled) {
            toast('사용 중에는 APP-ID 를 지울 수 없습니다. 먼저 사용을 끄세요.', 'error');
            return;
        }
        if (p.enabled) {
            var miss = missingFields();
            if (miss.length) { noticeMissing(miss); return; }
        }
        if (!confirmProtect(p)) return;
        var turningOn = p.enabled && !current.enabled;
        post(p, function (d) {
            if (turningOn) { noticeOn(d); return; }
            toast(d.persisted ? 'Prompt Security 설정을 저장했습니다.' : (d.warning || '적용됐지만 저장에 실패했습니다.'),
                d.persisted ? 'success' : 'error');
        }, function (e) {
            if (turningOn) $('psSaveState').textContent = '저장 전 — 아직 적용되지 않았습니다.';
            toast('저장 실패: ' + errMsg(e), 'error');
        });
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
        syncControls();   // 설정을 읽기 전에는 전부 잠근다
        $('psEnabled').addEventListener('change', toggleEnabled);
        $('psSave').addEventListener('click', save);
        $('psNoticeOk').addEventListener('click', closeNotice);
        $('psNoticeModal').addEventListener('mousedown', function (ev) { if (ev.target === this) closeNotice(); });
        document.addEventListener('keydown', function (ev) {
            if (!$('psNoticeModal').classList.contains('open')) return;
            if (ev.key === 'Escape') closeNotice();
            else if (ev.key === 'Tab') { ev.preventDefault(); $('psNoticeOk').focus(); }   // 버튼이 하나뿐이다
        });
        $('psRunTest').addEventListener('click', function () { runTest(this); });
        $('psClearAppId').addEventListener('change', function () {
            if (this.checked) $('psAppId').value = '';
            syncControls();
        });
    }

    window.PromptSecurityAdmin = { load: load };
})();
