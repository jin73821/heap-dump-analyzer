/* sosreport 분석 결과 화면 (2026-12-23).
 *
 * - 폴링은 SessionTimeout.managedInterval 경유(CLAUDE.md 함정 38). 화면 이동은 Common.appPath 경유(함정 92).
 * - 원문 탭은 푼 트리가 아니라 원본 압축본에서 읽는다 — 서버가 요청마다 아카이브를 훑으므로 조각 단위로 받고,
 *   전체 찾기는 한 번에 한 건만 돈다(서버가 409 BUSY 로 거절하면 그 문구를 그대로 보인다).
 * - 인라인 onclick 에 값을 이어 붙이지 않는다 — 경로는 data-path 에 두고 위임 리스너가 읽는다(함정 112). */
(function () {
    'use strict';

    var TAG = '[SosReportAnalyze]';
    function ignored(where, e) { if (window.Common) window.Common.logIgnored(TAG + ' ' + where, e); }
    function failed(where, e)  { if (window.Common) window.Common.logError(TAG + ' ' + where, e); }
    function esc(s) { return window.Common ? Common.escHtml(String(s == null ? '' : s)) : String(s == null ? '' : s); }
    function byId(id) { return document.getElementById(id); }
    function page(path) { return window.Common && Common.appPath ? Common.appPath(path) : path; }
    function api(tail) { return '/api/sosreport/' + encodeURIComponent(SOS_FILENAME) + tail; }
    function fmtNum(n) { return n == null ? '–' : Number(n).toLocaleString('en-US'); }
    function fmtBytes(n) { return n == null ? '–' : Common.formatBytes(n); }
    function fmtKb(kb) { return kb == null ? '–' : Common.formatBytes(kb * 1024); }
    function fmtTs(ms) {
        if (ms == null || isNaN(ms)) return '';
        var d = new Date(ms);
        function p(n) { return (n < 10 ? '0' : '') + n; }
        return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
    }
    function toast(msg, type) { if (window.Common && Common.toast) Common.toast(msg, type || 'info'); else alert(msg); }
    function readJsonSafe(text) {
        try { return JSON.parse(text); } catch (e) { ignored('JSON 아님', e); return null; }
    }
    /** fetchJSON 오류에서 서버가 준 문구({success:false, error})를 꺼낸다. */
    function errMsg(e, fallback) {
        if (e && e.body) {
            var b = readJsonSafe(e.body);
            if (b && b.error) return b.error;
        }
        if (e && (e.sessionExpired || e.dbUnavailable || e.rateLimited)) return e.message;
        return fallback;
    }
    function errCode(e) {
        var b = e && e.body ? readJsonSafe(e.body) : null;
        return b ? (b.code || b.errorCode || null) : null;
    }

    function showModal(ov) {
        if (!ov) return;
        ov._seq = (ov._seq || 0) + 1;
        ov.classList.remove('closing');
        ov.classList.add('open');
    }
    function hideModal(ov) {
        if (!ov || !ov.classList.contains('open')) return;
        var seq = ov._seq = (ov._seq || 0) + 1;
        var fin = function () { if (ov._seq === seq) ov.classList.remove('open', 'closing'); };
        if (!window.Common || !Common.afterMotion || Common.reduceMotion()) { fin(); return; }
        ov.classList.add('closing');
        Common.afterMotion(ov, 'animationend', 260, fin);
    }

    var _status = SOS_STATUS, _result = null;

    // ── 분석 시작·폴링 ────────────────────────────────────────
    var _poll = null;
    var PHASE = { queued: '대기 중(앞선 분석이 끝나면 시작)', extracting: '압축을 푸는 중', analyzing: '규칙을 적용하는 중',
                  xsos: 'xsos 요약을 만드는 중', saving: '저장하는 중', done: '완료', error: '실패' };

    function setBadge(status) {
        var b = byId('sosStatusBadge'); if (!b) return;
        b.className = 'status-badge ' + (status === 'SUCCESS' ? 'status-success' : status === 'ERROR' ? 'status-error'
            : status === 'ANALYZING' ? 'status-analyzing' : 'status-not-analyzed');
        b.textContent = status === 'SUCCESS' ? '완료' : status === 'ERROR' ? '실패' : status === 'ANALYZING' ? '분석 중'
            : status === 'MISSING' ? '파일 없음' : '미분석';
    }
    function showProgress(d) {
        byId('sosProgress').style.display = '';
        byId('sosError').style.display = 'none';
        byId('sosResult').style.display = 'none';
        byId('sosSpinner').style.display = '';
        byId('sosStartBtn').style.display = 'none';
        byId('sosCancelBtn').style.display = '';
        byId('sosProgressTitle').textContent = d && d.phase === 'queued' ? '분석 순서를 기다리는 중입니다' : 'sosreport 를 분석하는 중입니다';
        byId('sosProgressPhase').textContent = d && d.phase ? (PHASE[d.phase] || d.phase) : '';
        byId('sosProgressEntries').textContent = d && d.entries ? '파일 ' + fmtNum(d.entries) + '개' : '';
        byId('sosProgressBytes').textContent = d && d.bytes ? '푼 크기 ' + fmtBytes(d.bytes) : '';
        byId('sosProgressElapsed').textContent = d && d.elapsedMs != null ? Math.round(d.elapsedMs / 1000) + '초 경과' : '';
        var re = byId('sosBtnReanalyze'); if (re) re.disabled = true;
        var ai = byId('sosBtnAi'); if (ai) ai.disabled = true;
    }
    var HINT = {
        NO_SPACE: '서버 디스크 여유가 부족합니다. 오래된 덤프·sosreport 를 지운 뒤 다시 분석하세요.',
        EXTRACT_LIMIT: '푼 크기 또는 파일 수가 상한을 넘었습니다. 관리자에게 sosreport.extract.* 상한을 확인해 달라고 하세요.',
        XZ_MEMORY: '이 압축본은 해제에 메모리가 많이 듭니다. 관리자에게 sosreport.extract.xz-memory-kb 상한을 확인해 달라고 하세요.',
        IO_ERROR: '압축본이 깨졌거나 받다 만 파일일 수 있습니다. 원본을 다시 받아 올리세요.',
        NOT_SOSREPORT: 'sos report 가 만든 아카이브가 아닙니다. 풀었다 다시 묶은 파일이면 원본을 그대로 올리세요.',
        TIMEOUT: '분석 제한 시간을 넘었습니다. 서버가 바쁠 때였다면 잠시 뒤 다시 분석하세요.',
        INTERRUPTED: '분석 도중 서버가 재기동됐습니다. 다시 분석하세요.',
        CANCELLED: '사용자가 분석을 취소했습니다.',
        FILE_MISSING: '원본 파일이 없습니다. 다시 올리세요.'
    };
    function showError(msg, code) {
        byId('sosProgress').style.display = 'none';
        byId('sosResult').style.display = 'none';
        byId('sosError').style.display = '';
        byId('sosErrorMsg').textContent = msg || '';
        byId('sosErrorHint').textContent = HINT[code] || '';
        var re = byId('sosBtnReanalyze'); if (re) re.disabled = !SOS_FILE_EXISTS;
    }
    function stopPolling() { if (_poll && _poll.stop) _poll.stop(); _poll = null; }
    function startPolling() {
        stopPolling();
        var fails = 0, busy = false;
        var tick = function () {
            if (busy) return;
            busy = true;
            Common.fetchJSON(api('/status')).then(function (d) {
                busy = false; fails = 0;
                _status = d.status;
                setBadge(d.status);
                if (d.status === 'ANALYZING') { showProgress(d); return; }
                stopPolling();
                if (d.status === 'SUCCESS') { loadAndRender(); return; }
                if (d.status === 'ERROR') { showError(d.error, d.errorCode); return; }
                // 취소 등으로 미분석 상태로 돌아온 경우 — 화면을 새로 받아 서버 상태와 맞춘다(자동 갱신이 아니라 작업 끝의 1회 이동)
                window.location.href = page('/sosreport/analyze/' + encodeURIComponent(SOS_FILENAME));
            }).catch(function (e) {
                busy = false;
                ignored('status', e);
                if (++fails === 10) toast('분석 상태를 확인하지 못하고 있습니다. 네트워크를 확인하세요.', 'danger');
            });
        };
        if (window.SessionTimeout && SessionTimeout.managedInterval) _poll = SessionTimeout.managedInterval(tick, 1500);
        else { var id = setInterval(tick, 1500); _poll = { stop: function () { clearInterval(id); } }; }
        tick();
    }
    function request(path, okMsg) {
        showProgress({ phase: 'queued' });
        setBadge('ANALYZING');
        return Common.fetchJSON('/api/sosreport/' + path + '/' + encodeURIComponent(SOS_FILENAME), { method: 'POST' })
            .then(function (d) {
                if (okMsg) toast(okMsg, 'info');
                if (d && d.status === 'SUCCESS') { _status = 'SUCCESS'; setBadge('SUCCESS'); loadAndRender(); return; }
                _status = 'ANALYZING';
                startPolling();
            })
            .catch(function (e) {
                failed(path, e);
                setBadge('ERROR');
                showError(errMsg(e, '분석을 시작하지 못했습니다.'), errCode(e));
            });
    }
    window.sosStart = function () { request('analyze'); };
    window.sosCancel = function () {
        var b = byId('sosCancelBtn'); if (b) b.disabled = true;
        Common.fetchJSON('/api/sosreport/cancel/' + encodeURIComponent(SOS_FILENAME), { method: 'POST' })
            .then(function () { toast('취소를 요청했습니다.', 'info'); })
            .catch(function (e) { failed('cancel', e); toast(errMsg(e, '취소하지 못했습니다.'), 'danger'); })
            .then(function () { if (b) b.disabled = false; });
    };
    window.sosOpenReanalyze = function () { showModal(byId('sosReanalyzeModal')); };
    window.sosCloseReanalyze = function () { hideModal(byId('sosReanalyzeModal')); };
    window.sosConfirmReanalyze = function () {
        hideModal(byId('sosReanalyzeModal'));
        _result = null; _tree = null; _aiHtml = null;
        request('reanalyze');
    };

    // ── 결과 ──────────────────────────────────────────────────
    function loadAndRender() {
        var loading = byId('sosLoading');
        byId('sosProgress').style.display = 'none';
        byId('sosError').style.display = 'none';
        var timer = setTimeout(function () { if (loading) loading.hidden = false; }, 150);
        Common.fetchJSON(api('/result')).then(function (r) {
            clearTimeout(timer); if (loading) loading.hidden = true;
            _result = r;
            render(r);
            byId('sosResult').style.display = '';
            var re = byId('sosBtnReanalyze'); if (re) re.disabled = !SOS_FILE_EXISTS;
            syncAiButton();
            loadAi();
        }).catch(function (e) {
            clearTimeout(timer); if (loading) loading.hidden = true;
            failed('result', e);
            showError(errMsg(e, '분석 결과를 불러오지 못했습니다.'), errCode(e));
        });
    }

    function kv(k, v, cls) {
        if (v == null || v === '') return '';
        return '<dt>' + esc(k) + '</dt><dd' + (cls ? ' class="' + cls + '"' : '') + '>' + esc(v) + '</dd>';
    }
    function kpi(label, value, sub, cls) {
        return '<div class="gcl-kpi' + (cls ? ' ' + cls : '') + '"><div class="gcl-kpi-label">' + esc(label) + '</div><div class="gcl-kpi-value">'
            + esc(value) + '</div><div class="gcl-kpi-sub" title="' + esc(sub || '') + '">' + esc(sub || '') + '</div></div>';
    }
    function fmtUptime(min) {
        if (min == null) return '–';
        if (min < 60) return min + '분';
        if (min < 1440) return Math.floor(min / 60) + '시간 ' + (min % 60) + '분';
        return Math.floor(min / 1440) + '일 ' + Math.floor((min % 1440) / 60) + '시간';
    }
    function pct(used, total) { return total > 0 ? Math.round(used * 100 / total) : null; }

    function render(r) {
        var o = r.overview || {}, k = r.kpi || {}, m = r.meta || {};
        var stale = byId('sosStale'); if (stale) stale.hidden = !(SOS_RULESET && m.ruleset && m.ruleset !== SOS_RULESET);

        // 종합 진단
        var v = r.verdict, vb = byId('sosVerdict');
        if (v && v.headline) {
            vb.className = 'sos-verdict sev-' + (k.severity || 'Info');
            vb.innerHTML = '<div class="sos-verdict-head"><span class="thd-sev sev-' + esc(k.severity || 'Info') + '">' + esc(k.severity || 'Info') + '</span>'
                + '<span class="sos-verdict-title">' + esc(v.headline) + '</span></div>'
                + (v.points && v.points.length ? '<ul class="sos-verdict-points">' + v.points.map(function (p) { return '<li>' + esc(p) + '</li>'; }).join('') + '</ul>' : '');
            vb.hidden = false;
        } else vb.hidden = true;

        // KPI
        var memUsed = o.memTotalKb != null && o.memAvailableKb != null ? pct(o.memTotalKb - o.memAvailableKb, o.memTotalKb) : null;
        var swapUsed = o.swapTotalKb ? pct(o.swapTotalKb - (o.swapFreeKb || 0), o.swapTotalKb) : null;
        var fss = r.filesystems || [], worst = null;
        fss.forEach(function (f) { if (f.usePct != null && (!worst || f.usePct > worst.usePct)) worst = f; });
        var loadCls = o.load1 != null && o.cpuCount ? (o.load1 > o.cpuCount * 2 ? 'bad' : o.load1 > o.cpuCount ? 'warn' : '') : '';
        byId('sosKpi').innerHTML =
            kpi('소견', fmtNum(k.findingCount), 'Critical ' + (k.critical || 0) + ' · High ' + (k.high || 0) + ' · Medium ' + (k.medium || 0) + ' · Low ' + (k.low || 0),
                k.critical ? 'bad' : k.high ? 'warn' : '')
            + kpi('부하 (1분)', o.load1 != null ? o.load1.toFixed(2) : '–', o.cpuCount ? 'CPU ' + o.cpuCount + '개 · 5분 ' + (o.load5 != null ? o.load5.toFixed(2) : '–') : '', loadCls)
            + kpi('메모리 사용', memUsed != null ? memUsed + '%' : '–', o.memTotalKb != null ? '전체 ' + fmtKb(o.memTotalKb) + ' · 가용 ' + fmtKb(o.memAvailableKb) : '',
                memUsed != null ? (memUsed >= 95 ? 'bad' : memUsed >= 90 ? 'warn' : '') : '')
            + kpi('스왑 사용', swapUsed != null ? swapUsed + '%' : (o.swapTotalKb === 0 ? '없음' : '–'), o.swapTotalKb ? '전체 ' + fmtKb(o.swapTotalKb) : '',
                swapUsed != null ? (swapUsed >= 50 ? 'warn' : '') : '')
            + kpi('가장 찬 파일시스템', worst ? worst.usePct + '%' : '–', worst ? worst.mount : '', worst ? (worst.usePct >= 95 ? 'bad' : worst.usePct >= 85 ? 'warn' : '') : '')
            + kpi('가동 시간', fmtUptime(o.uptimeMinutes), o.collectedAt ? '수집 ' + o.collectedAt : '',
                o.uptimeMinutes != null && o.uptimeMinutes < 60 ? 'warn' : '');

        // 시스템·자원
        byId('sosSys').innerHTML = kv('호스트', o.hostname) + kv('FQDN', o.fqdn && o.fqdn !== o.hostname ? o.fqdn : null) + kv('OS', o.osRelease)
            + kv('커널', o.kernel, 'mono') + kv('아키텍처', o.arch) + kv('하드웨어', o.hardware) + kv('가상화', o.virtualization)
            + kv('가동(uptime)', o.uptime, 'mono') + kv('수집 시각', o.collectedAt) + kv('시간대', o.timezone) + kv('시각 동기화', o.timeSync) + kv('SELinux', o.selinux)
            + kv('설치 패키지', o.packageCount != null ? fmtNum(o.packageCount) + '개' : null)
            + kv('커널 패키지', o.kernelPackages && o.kernelPackages.length ? o.kernelPackages.join(', ') : null, 'mono')
            + kv('커널 오염(tainted)', o.tainted) + kv('부팅 인자', o.cmdline, 'mono');
        byId('sosRes').innerHTML = kv('CPU', o.cpuCount != null ? o.cpuCount + '개' + (o.cpuModel ? ' · ' + o.cpuModel : '') : null)
            + kv('부하 평균', o.load1 != null ? [o.load1, o.load5, o.load15].map(function (x) { return x == null ? '–' : x.toFixed(2); }).join(' / ') : null)
            + kv('메모리 전체', o.memTotalKb != null ? fmtKb(o.memTotalKb) : null) + kv('메모리 가용', o.memAvailableKb != null ? fmtKb(o.memAvailableKb) : null)
            + kv('메모리 여유(free)', o.memFreeKb != null ? fmtKb(o.memFreeKb) : null) + kv('페이지 캐시', o.cachedKb != null ? fmtKb(o.cachedKb) : null)
            + kv('스왑', o.swapTotalKb != null ? (o.swapTotalKb ? fmtKb(o.swapTotalKb) + ' (여유 ' + fmtKb(o.swapFreeKb) + ')' : '없음') : null)
            + kv('HugePages', o.hugePagesTotal ? fmtNum(o.hugePagesTotal) + '개 (여유 ' + fmtNum(o.hugePagesFree) + ')' : null)
            + kv('Transparent HugePages', o.thp)
            + kv('프로세스', o.processCount != null ? fmtNum(o.processCount) + '개' + (o.zombieCount ? ' · 좀비 ' + o.zombieCount : '') : null)
            + kv('실패한 유닛', r.failedUnits && r.failedUnits.length ? r.failedUnits.join(', ') : null, 'mono');

        // 파일시스템
        byId('sosFsCnt').textContent = fss.length ? fss.length + '개' : '';
        byId('sosFsTable').innerHTML = fss.length
            ? '<thead><tr><th>마운트</th><th>장치</th><th>종류</th><th class="num">크기</th><th class="num">사용</th><th class="num">여유</th><th>사용률</th><th class="num">inode</th></tr></thead><tbody>'
              + fss.map(function (f) {
                  var c = f.usePct == null ? '' : f.usePct >= 95 ? 'bad' : f.usePct >= 85 ? 'warn' : '';
                  var ic = f.inodePct == null ? '' : f.inodePct >= 95 ? 'bad' : f.inodePct >= 85 ? 'warn' : '';
                  return '<tr><td class="mono">' + esc(f.mount) + '</td><td class="mono sos-dim">' + esc(f.device) + '</td><td>' + esc(f.type || '') + '</td>'
                      + '<td class="num">' + fmtKb(f.sizeKb) + '</td><td class="num">' + fmtKb(f.usedKb) + '</td><td class="num">' + fmtKb(f.availKb) + '</td>'
                      + '<td><span class="sos-bar ' + c + '"><i style="width:' + Math.min(100, f.usePct || 0) + '%"></i></span><span class="sos-bar-v ' + c + '">' + (f.usePct == null ? '–' : f.usePct + '%') + '</span></td>'
                      + '<td class="num ' + ic + '">' + (f.inodePct == null ? '–' : f.inodePct + '%') + '</td></tr>';
              }).join('') + '</tbody>'
            : '<tbody><tr><td class="sos-none">df 출력을 찾지 못했습니다.</td></tr></tbody>';

        // 프로세스
        var procs = r.topProcs || [];
        byId('sosProcCnt').textContent = procs.length ? '메모리 상위 ' + procs.length + '개' : '';
        byId('sosProcTable').innerHTML = procs.length
            ? '<thead><tr><th>PID</th><th>사용자</th><th class="num">CPU%</th><th class="num">MEM%</th><th class="num">RSS</th><th>명령</th></tr></thead><tbody>'
              + procs.map(function (p) {
                  return '<tr><td class="num">' + esc(p.pid) + '</td><td>' + esc(p.user) + '</td><td class="num">' + (p.cpu != null ? p.cpu.toFixed(1) : '–') + '</td><td class="num">'
                      + (p.mem != null ? p.mem.toFixed(1) : '–') + '</td><td class="num">' + fmtKb(p.rssKb) + '</td><td class="mono sos-cmd" title="' + esc(p.command) + '">' + esc(p.command) + '</td></tr>';
              }).join('') + '</tbody>'
            : '<tbody><tr><td class="sos-none">ps 출력을 찾지 못했습니다.</td></tr></tbody>';

        // NIC
        var nics = r.nics || [];
        byId('sosNicTable').innerHTML = nics.length
            ? '<thead><tr><th>이름</th><th>상태</th><th>주소</th><th class="num">RX 오류/버림</th><th class="num">TX 오류/버림</th></tr></thead><tbody>'
              + nics.map(function (n) {
                  var bad = (n.rxErrors || 0) + (n.txErrors || 0) > 0;
                  return '<tr><td class="mono">' + esc(n.name) + '</td><td>' + esc(n.state || '') + '</td><td class="mono">' + esc((n.addrs || []).join(', ')) + '</td>'
                      + '<td class="num' + (bad ? ' warn' : '') + '">' + fmtNum(n.rxErrors) + ' / ' + fmtNum(n.rxDropped) + '</td><td class="num' + (bad ? ' warn' : '') + '">' + fmtNum(n.txErrors) + ' / ' + fmtNum(n.txDropped) + '</td></tr>';
              }).join('') + '</tbody>'
            : '<tbody><tr><td class="sos-none">네트워크 인터페이스 정보를 찾지 못했습니다.</td></tr></tbody>';

        // xsos
        var x = r.xsos, xc = byId('sosXsosCard');
        if (x && x.status === 'OK' && x.text) {
            xc.hidden = false;
            byId('sosXsosText').textContent = x.text;
            byId('sosXsosNote').textContent = (x.truncated ? '앞부분만 표시 · ' : '') + (x.elapsedMs != null ? (x.elapsedMs / 1000).toFixed(1) + '초' : '');
        } else xc.hidden = true;

        // 수집·분석 정보
        var d = r.diagnostics || {};
        var skipped = [];
        if (d.skippedLarge) skipped.push('큰 파일 ' + d.skippedLarge + '개');
        if (d.skippedLinks) skipped.push('바깥을 가리키는 링크 ' + d.skippedLinks + '개');
        if (d.skippedSpecial) skipped.push('장치·FIFO ' + d.skippedSpecial + '개');
        if (d.skippedInvalid) skipped.push('잘못된 경로 ' + d.skippedInvalid + '개');
        var xs = !x ? '사용 안 함' : x.status === 'OK' ? '실행함' : x.status === 'MISSING' ? '설치돼 있지 않음 — 개요의 xsos 요약만 빠집니다'
               : x.status === 'NO_SANDBOX' ? '격리 도구(bubblewrap)가 없어 실행하지 않음 — 개요의 xsos 요약만 빠집니다'
            : x.status === 'TIMEOUT' ? '시간 초과' : '실패' + (x.message ? ' (' + x.message + ')' : '');
        byId('sosDiag').innerHTML = kv('sos 버전', m.sosVersion) + kv('분석 규칙', m.ruleset)
            + kv('아카이브 구성', '파일 ' + fmtNum(d.files) + ' · 디렉토리 ' + fmtNum(d.dirs) + ' · 링크 ' + fmtNum(d.links))
            + kv('푼 크기', m.extractedBytes ? fmtBytes(m.extractedBytes) + ' (분석 뒤 삭제)' : null)
            + kv('분석하지 않은 것', skipped.length ? skipped.join(' · ') : null)
            + kv('건너뛴 큰 파일', d.largeNames && d.largeNames.length ? d.largeNames.join(', ') : null, 'mono')
            + kv('훑은 로그', d.logFiles ? d.logFiles + '개 · ' + fmtBytes(d.logBytes) + (d.logTruncated ? ' (상한에서 멈춤)' : '') : null)
            + kv('찾지 못한 자료', d.missing && d.missing.length ? d.missing.join(', ') : null, 'mono')
            + kv('실패한 규칙', d.ruleFailures && d.ruleFailures.length ? d.ruleFailures.join(', ') : null)
            + kv('xsos', xs);

        // 소견
        var fs = r.findings || [];
        byId('sosTabFindingsCnt').textContent = fs.length ? String(fs.length) : '';
        var areaSel = byId('sosFindArea'), areas = [];
        fs.forEach(function (f) { if (f.area && areas.indexOf(f.area) < 0) areas.push(f.area); });
        areaSel.innerHTML = '<option value="all">영역: 전체</option>' + areas.map(function (a) { return '<option value="' + esc(a) + '">' + esc(a) + '</option>'; }).join('');
        window.sosRenderFindings();
    }

    var EV_LABEL = { count: '횟수', first: '처음', last: '마지막', files: '파일', victims: '희생 프로세스', mounts: '마운트', units: '유닛',
                     usePct: '사용률', inodePct: 'inode 사용률', load1: '부하(1분)', cpus: 'CPU', zombies: '좀비', nics: '인터페이스' };
    function evText(v) {
        if (Array.isArray(v)) return v.join(', ');
        if (v && typeof v === 'object') return Object.keys(v).map(function (k) { return k + ' ' + v[k]; }).join(', ');
        return String(v);
    }
    window.sosRenderFindings = function () {
        if (!_result) return;
        var sev = byId('sosFindSev').value, area = byId('sosFindArea').value;
        var all = _result.findings || [], titleOf = {};
        all.forEach(function (f) { titleOf[f.code] = f.title; });
        var list = all.filter(function (f) { return (sev === 'all' || f.severity === sev) && (area === 'all' || f.area === area); });
        var box = byId('sosFindings');
        if (!all.length) { box.innerHTML = '<div class="gcl-ai-empty">규칙에 걸린 소견이 없습니다.</div>'; return; }
        if (!list.length) { box.innerHTML = '<div class="gcl-ai-empty">조건에 맞는 소견이 없습니다.</div>'; return; }
        box.innerHTML = list.map(function (f) {
            var ev = f.evidence || {}, keys = Object.keys(ev);
            var evHtml = keys.length ? '<div class="sos-ev">' + keys.map(function (k) {
                return '<span class="sos-ev-item"><span class="sos-ev-k">' + esc(EV_LABEL[k] || k) + '</span><span class="sos-ev-v">' + esc(evText(ev[k])) + '</span></span>';
            }).join('') + '</div>' : '';
            var basis = f.basis && f.basis.length ? '<pre class="sos-pre sos-basis">' + f.basis.map(esc).join('\n') + '</pre>' : '';
            var rel = f.related && f.related.length ? '<div class="sos-related">함께 볼 소견 · ' + f.related.map(function (c) {
                return '<button type="button" class="sos-link" data-goto-code="' + esc(c) + '">' + esc(titleOf[c] || c) + '</button>';
            }).join(' · ') + '</div>' : '';
            var src = f.source ? '<button type="button" class="sos-link sos-src" data-open-path="' + esc(f.source) + '" title="원문 탭에서 이 파일을 엽니다">근거 원문 · <span class="mono">' + esc(f.source) + '</span></button>' : '';
            return '<article class="gcl-finding sev-' + esc(f.severity) + '" id="sosF-' + esc(f.code) + '">'
                + '<div class="gcl-finding-head"><span class="gcl-finding-sev">' + esc(f.severity) + '</span><span class="sos-area">' + esc(f.area || '') + '</span>'
                + '<span class="gcl-finding-title">' + esc(f.title) + '</span><span class="gcl-finding-code">' + esc(f.code) + '</span></div>'
                + (f.detail ? '<div class="gcl-finding-detail">' + esc(f.detail) + '</div>' : '') + evHtml + basis
                + (f.advice ? '<div class="gcl-finding-advice">' + esc(f.advice) + '</div>' : '')
                + (src || rel ? '<div class="sos-finding-foot">' + src + rel + '</div>' : '') + '</article>';
        }).join('');
    };

    // ── 탭 ────────────────────────────────────────────────────
    window.sosTab = function (name) {
        Array.prototype.forEach.call(document.querySelectorAll('.thd-tab'), function (b) {
            var on = b.dataset.tab === name;
            b.classList.toggle('active', on);
            b.setAttribute('aria-selected', on ? 'true' : 'false');
        });
        ['overview', 'findings', 'raw', 'ai'].forEach(function (n) { var p = byId('sosPanel-' + n); if (p) p.hidden = n !== name; });
        if (name === 'raw') ensureTree();
    };

    // ── 원문: 파일 트리 ───────────────────────────────────────
    // 색인은 [경로, 크기, 종류(f/d/l), 링크 대상?] 행의 배열이다(수만 행). 디렉토리는 펼칠 때 그 자식만 그린다.
    var _tree = null, _treeLoading = false;
    var FILTER_MAX = 300;
    function ensureTree() {
        if (_tree || _treeLoading) return;
        _treeLoading = true;
        var box = byId('sosTree');
        box.innerHTML = '<div class="sos-tree-msg"><span class="gcl-spinner"></span> 파일 목록을 불러오는 중…</div>';
        Common.fetchJSON(api('/entries')).then(function (d) {
            _treeLoading = false;
            var kids = { '': [] }, files = 0;
            (d.entries || []).forEach(function (row) {
                var path = row[0], i = path.lastIndexOf('/'), parent = i < 0 ? '' : path.substring(0, i);
                var node = { path: path, name: i < 0 ? path : path.substring(i + 1), size: row[1], type: row[2], link: row[3] || null };
                // 아카이브에 디렉토리 엔트리가 따로 없는 경로도 있으므로 조상을 채워 넣는다
                var p = parent;
                while (p !== '' && !kids[p]) {
                    kids[p] = [];
                    var j = p.lastIndexOf('/'), pp = j < 0 ? '' : p.substring(0, j);
                    (kids[pp] = kids[pp] || []).push({ path: p, name: j < 0 ? p : p.substring(j + 1), size: 0, type: 'd', link: null, synthetic: true });
                    p = pp;
                }
                if (node.type === 'd') {
                    if (kids[path]) {   // 이미 조상으로 채워 넣은 디렉토리 — 중복해서 넣지 않는다
                        var dup = (kids[parent] || []).some(function (n) { return n.path === path; });
                        if (dup) return;
                    } else kids[path] = [];
                } else files++;
                (kids[parent] = kids[parent] || []).push(node);
            });
            Object.keys(kids).forEach(function (k) {
                kids[k].sort(function (a, b) { return (a.type === 'd' ? 0 : 1) - (b.type === 'd' ? 0 : 1) || (a.name < b.name ? -1 : a.name > b.name ? 1 : 0); });
            });
            _tree = { kids: kids, all: d.entries || [], truncated: !!d.truncated };
            byId('sosTreeFoot').textContent = '파일 ' + fmtNum(files) + '개' + (d.truncated ? ' · 목록이 상한에서 잘렸습니다' : '');
            box.innerHTML = levelHtml('');
            if (_pendingOpen) { var p = _pendingOpen; _pendingOpen = null; openPath(p); }
        }).catch(function (e) {
            _treeLoading = false;
            failed('entries', e);
            box.innerHTML = '<div class="sos-tree-msg">' + esc(errMsg(e, '파일 목록을 불러오지 못했습니다.')) + '</div>';
        });
    }
    function nodeHtml(n) {
        if (n.type === 'd') {
            return '<div class="sos-node dir" role="treeitem" aria-expanded="false"><button type="button" class="sos-node-row" data-dir="' + esc(n.path) + '">'
                + '<span class="sos-caret" aria-hidden="true"></span><span class="sos-node-name">' + esc(n.name) + '</span></button><div class="sos-kids" hidden></div></div>';
        }
        return '<div class="sos-node file" role="treeitem"><button type="button" class="sos-node-row" data-open-path="' + esc(n.path) + '" title="' + esc(n.link ? n.path + ' → ' + n.link : n.path) + '">'
            + '<span class="sos-node-name' + (n.link ? ' link' : '') + '">' + esc(n.name) + '</span>'
            + '<span class="sos-node-size">' + (n.link ? '링크' : fmtBytes(n.size)) + '</span></button></div>';
    }
    function levelHtml(dir) {
        var list = (_tree.kids[dir] || []);
        if (!list.length) return '<div class="sos-tree-msg">비어 있습니다</div>';
        return list.map(nodeHtml).join('');
    }
    function toggleDir(btn) {
        var node = btn.parentNode, kids = node.querySelector('.sos-kids');
        var open = node.getAttribute('aria-expanded') === 'true';
        if (!open && !kids.dataset.filled) { kids.innerHTML = levelHtml(btn.dataset.dir); kids.dataset.filled = '1'; }
        kids.hidden = open;
        node.setAttribute('aria-expanded', open ? 'false' : 'true');
    }
    function applyTreeFilter() {
        if (!_tree) return;
        var q = (byId('sosTreeFilter').value || '').trim().toLowerCase(), box = byId('sosTree');
        if (!q) { box.innerHTML = levelHtml(''); return; }
        var out = [], more = false;
        for (var i = 0; i < _tree.all.length; i++) {
            var row = _tree.all[i];
            if (row[2] === 'd' || row[0].toLowerCase().indexOf(q) < 0) continue;
            if (out.length >= FILTER_MAX) { more = true; break; }
            out.push('<div class="sos-node file flat"><button type="button" class="sos-node-row" data-open-path="' + esc(row[0]) + '" title="' + esc(row[0]) + '">'
                + '<span class="sos-node-name">' + esc(row[0]) + '</span><span class="sos-node-size">' + (row[2] === 'l' ? '링크' : fmtBytes(row[1])) + '</span></button></div>');
        }
        box.innerHTML = out.length ? out.join('') + (more ? '<div class="sos-tree-msg">' + FILTER_MAX + '개까지만 보입니다. 더 좁혀 보세요.</div>' : '')
            : '<div class="sos-tree-msg">맞는 경로가 없습니다</div>';
    }

    // ── 원문: 파일 보기 ───────────────────────────────────────
    var _view = { path: null, next: -1, seq: 0, line: null }, _pendingOpen = null;
    function setViewMsg(msg) { byId('sosView').innerHTML = '<span class="sos-view-empty">' + esc(msg) + '</span>'; }
    function openPath(path, line) {
        window.sosTab('raw');
        if (!_tree && _treeLoading) { _pendingOpen = path; }
        var seq = ++_view.seq;
        _view.path = path; _view.next = -1; _view.line = line || null;
        byId('sosViewHead').hidden = false;
        byId('sosViewPath').textContent = path;
        byId('sosViewSize').textContent = '';
        byId('sosViewMore').hidden = true;
        setViewMsg('압축본에서 읽는 중…');
        fetchChunk(path, 0, seq, true);
    }
    function fetchChunk(path, offset, seq, first) {
        Common.fetchJSON(api('/file?path=' + encodeURIComponent(path) + '&offset=' + offset)).then(function (d) {
            if (seq !== _view.seq) return;   // 그 사이 다른 파일을 열었다
            var pre = byId('sosView');
            if (d.path && d.path !== path) byId('sosViewPath').textContent = path + ' → ' + d.path;
            if (d.binary) { setViewMsg('텍스트가 아닌 파일이라 보여 주지 않습니다. 원본을 내려받아 확인하세요.'); byId('sosViewSize').textContent = fmtBytes(d.size); return; }
            if (first) pre.textContent = '';
            if (first && !d.text) { setViewMsg('빈 파일입니다.'); byId('sosViewSize').textContent = fmtBytes(d.size); return; }
            pre.appendChild(document.createTextNode(d.text || ''));
            _view.next = d.next;
            var shown = d.next > 0 ? d.next : d.size;
            byId('sosViewSize').textContent = d.next > 0 ? fmtBytes(shown) + ' / ' + fmtBytes(d.size) + ' 읽음' : fmtBytes(d.size);
            var more = byId('sosViewMore'); more.hidden = !(d.next > 0); more.disabled = false;
            if (first) { pre.scrollTop = 0; if (_view.line) markLine(pre, _view.line); }
        }).catch(function (e) {
            if (seq !== _view.seq) return;
            failed('file', e);
            if (first) setViewMsg(errMsg(e, '파일을 읽지 못했습니다.'));
            else { toast(errMsg(e, '이어서 읽지 못했습니다.'), 'danger'); byId('sosViewMore').disabled = false; }
        });
    }
    /** 찾기 결과에서 온 줄을 보이게 한다 — 첫 조각 안에 있을 때만(뒤 조각의 줄은 '이어서 읽기'로 내려가야 한다). */
    function markLine(pre, line) {
        var text = pre.textContent, pos = 0;
        for (var i = 1; i < line; i++) {
            pos = text.indexOf('\n', pos);
            if (pos < 0) { toast(line + '번째 줄은 뒤쪽에 있습니다. \'이어서 읽기\' 로 내려가세요.', 'info'); return; }
            pos++;
        }
        var end = text.indexOf('\n', pos); if (end < 0) end = text.length;
        pre.textContent = '';
        pre.appendChild(document.createTextNode(text.substring(0, pos)));
        var mark = document.createElement('mark'); mark.className = 'sos-line-hit'; mark.textContent = text.substring(pos, end);
        pre.appendChild(mark);
        pre.appendChild(document.createTextNode(text.substring(end)));
        pre.scrollTop = Math.max(0, mark.offsetTop - pre.offsetTop - 60);
    }
    window.sosLoadMore = function () {
        if (!_view.path || !(_view.next > 0)) return;
        byId('sosViewMore').disabled = true;
        fetchChunk(_view.path, _view.next, _view.seq, false);
    };

    // ── 원문: 전체 찾기 ───────────────────────────────────────
    var _searching = false;
    window.sosSearch = function (ev) {
        if (ev) ev.preventDefault();
        var q = (byId('sosFindQ').value || '').trim();
        if (_searching) return false;
        if (q.length < 2) { toast('두 글자 이상 입력하세요.', 'info'); return false; }
        _searching = true;
        var btn = byId('sosFindBtn'), box = byId('sosHits');
        btn.disabled = true; btn.textContent = '찾는 중…';
        box.hidden = false;
        box.innerHTML = '<div class="sos-tree-msg"><span class="gcl-spinner"></span> 압축본을 훑는 중입니다…</div>';
        Common.fetchJSON(api('/search?q=' + encodeURIComponent(q) + '&scope=' + encodeURIComponent(byId('sosFindScope').value))).then(function (d) {
            var hits = d.hits || [];
            var note = hits.length + '건 · 파일 ' + fmtNum(d.files) + '개를 ' + (d.elapsedMs / 1000).toFixed(1) + '초에 훑음'
                + (d.truncated ? ' · 상한에서 멈춤(더 있을 수 있음)' : '') + (d.timedOut ? ' · 시간 제한으로 멈춤' : '');
            var h = '<div class="sos-hits-head"><span>' + esc(note) + '</span><button type="button" class="sos-link" data-close-hits="1">닫기</button></div>';
            if (!hits.length) h += '<div class="sos-tree-msg">찾지 못했습니다' + (d.scope === 'logs' ? ' — 범위를 \'모든 파일\' 로 바꿔 보세요' : '') + '</div>';
            else {
                var last = null;
                h += '<div class="sos-hits-list">' + hits.map(function (x) {
                    var head = x.path !== last ? '<div class="sos-hit-file mono">' + esc(x.path) + '</div>' : '';
                    last = x.path;
                    return head + '<button type="button" class="sos-hit" data-open-path="' + esc(x.path) + '" data-line="' + esc(x.line) + '">'
                        + '<span class="sos-hit-no">' + esc(x.line) + '</span><span class="sos-hit-text">' + esc(x.text) + '</span></button>';
                }).join('') + '</div>';
            }
            box.innerHTML = h;
        }).catch(function (e) {
            failed('search', e);
            box.innerHTML = '<div class="sos-tree-msg">' + esc(errMsg(e, '찾지 못했습니다.')) + '</div>';
        }).then(function () { _searching = false; btn.disabled = false; btn.textContent = '찾기'; });
        return false;
    };

    // 위임 리스너 — 경로·코드는 data-* 에서 읽는다
    document.addEventListener('click', function (e) {
        var t = e.target.closest ? e.target.closest('[data-open-path], [data-dir], [data-goto-code], [data-close-hits]') : null;
        if (!t) return;
        if (t.dataset.closeHits) { byId('sosHits').hidden = true; return; }
        if (t.dataset.dir != null && t.hasAttribute('data-dir')) { toggleDir(t); return; }
        if (t.dataset.gotoCode) {
            byId('sosFindSev').value = 'all'; byId('sosFindArea').value = 'all';
            window.sosRenderFindings();
            var el = byId('sosF-' + t.dataset.gotoCode);
            if (el) { el.scrollIntoView({ block: 'center' }); el.classList.add('flash'); setTimeout(function () { el.classList.remove('flash'); }, 1600); }
            return;
        }
        if (t.dataset.openPath) {
            ensureTree();
            openPath(t.dataset.openPath, t.dataset.line ? parseInt(t.dataset.line, 10) : null);
        }
    });

    // ── AI ────────────────────────────────────────────────────
    var _aiHtml = null, _aiRunning = false;
    function aiBlock(title, inner, cls) {
        return '<section class="gcl-ai-block' + (cls ? ' ' + cls : '') + '"><div class="gcl-ai-block-head"><h4 class="gcl-ai-block-title">' + esc(title) + '</h4></div>' + inner + '</section>';
    }
    function aiMeta(k, v) { return '<span class="gcl-ai-meta-item"><span class="gcl-ai-meta-k">' + esc(k) + '</span><span class="gcl-ai-meta-v">' + esc(v) + '</span></span>'; }
    function aiEmpty() {
        return '<div class="gcl-ai-empty">' + (SOS_LLM_ENABLED ? '아직 AI 분석을 하지 않았습니다. 위의 AI 분석 버튼을 누르세요.' : 'AI 분석이 꺼져 있습니다. 설정에서 LLM 을 활성화하세요.') + '</div>';
    }
    function setAiSev(sev) {
        var el = byId('sosTabAiSev'); if (!el) return;
        el.className = 'thd-tab-sev' + (sev ? ' sev-' + sev : '');
        el.textContent = sev || '';
    }
    function syncAiButton() {
        var b = byId('sosBtnAi'); if (!b) return;
        b.disabled = _aiRunning || _status !== 'SUCCESS' || !SOS_LLM_ENABLED;
        b.textContent = _aiRunning ? 'AI 분석 중…' : (_aiHtml ? 'AI 재분석' : 'AI 분석');
        b.title = SOS_LLM_ENABLED ? '' : 'AI 분석이 꺼져 있습니다(Settings → LLM)';
    }
    function renderAi(d) {
        if (!d || d.found === false) return;
        var data = d.data || d, sev = data.severity || 'Unknown';
        var h = '<div class="gcl-ai-sev sev-' + esc(sev) + '"><span class="gcl-ai-sev-badge">' + esc(sev) + '</span></div>';
        if (Array.isArray(data.warnings) && data.warnings.length) h += '<div class="gcl-ai-warn">응답 정규화: ' + esc(data.warnings.join(' · ')) + '</div>';
        h += '<div class="gcl-ai-blocks">';
        if (data.summary) h += aiBlock('요약', '<div class="gcl-ai-block-text">' + esc(data.summary) + '</div>', 'k-summary');
        if (data.rootCause) h += aiBlock('근본 원인', '<div class="gcl-ai-block-text">' + esc(data.rootCause) + '</div>');
        var recs = data.recommendations;
        if (typeof recs === 'string') recs = recs.split(/\n+/).filter(Boolean);
        if (recs && recs.length) {
            h += aiBlock('권장 조치', '<ol class="gcl-ai-recs">' + recs.map(function (r, i) {
                return '<li><span class="gcl-ai-rec-no">' + (i + 1) + '</span><span>' + esc(String(r).replace(/^\s*\d+[.)]\s*/, '')) + '</span></li>';
            }).join('') + '</ol>');
        }
        var cmds = data.checkCommands;
        if (Array.isArray(cmds)) cmds = cmds.join('\n');
        if (cmds) h += aiBlock('추가로 확인할 명령', '<pre class="sos-pre sos-ai-cmds">' + esc(cmds) + '</pre>');
        h += '</div>';
        var at = d.analysedAt || data.analysedAt, model = d.model || data.model;
        var latency = d.latencyMs != null ? d.latencyMs : data.latencyMs;
        h += '<div class="gcl-ai-meta">' + (model ? aiMeta('모델', model) : '') + (at ? aiMeta('분석 시각', fmtTs(typeof at === 'number' ? at : Date.parse(at))) : '')
            + (latency != null && !isNaN(latency) ? aiMeta('소요', (latency / 1000).toFixed(1) + '초') : '')
            + (d.saved === false ? '<span class="gcl-ai-meta-warn">저장 실패: ' + esc(d.saveError || '') + ' — 화면을 벗어나면 이 결과는 사라집니다</span>' : '')
            + '<button type="button" class="btn btn-sm btn-ghost" onclick="sosDeleteAi()">삭제</button></div>';
        _aiHtml = h;
        byId('sosAiBody').innerHTML = h;
        setAiSev(/^(Critical|High|Medium|Low)$/.test(sev) ? sev : '');
        syncAiButton();
    }
    function loadAi() {
        Common.fetchJSON(api('/ai-insight')).then(function (d) { if (d && d.found) renderAi(d); }).catch(function (e) { ignored('AI 해석 조회', e); });
    }
    window.sosRunAi = function () {
        if (_aiRunning || _status !== 'SUCCESS') return;
        _aiRunning = true; syncAiButton();
        window.sosTab('ai');
        var body = byId('sosAiBody'), prev = _aiHtml;
        body.innerHTML = '<div class="gcl-ai-empty"><span class="gcl-spinner"></span> AI 가 개요와 소견을 읽고 있습니다…</div>';
        Common.fetchJSON(api('/ai-analyze'), { method: 'POST' }).then(function (d) {
            if (d && d.success !== false) { renderAi(d); return; }
            body.innerHTML = prev || aiEmpty();
            toast((d && d.error) || 'AI 분석에 실패했습니다.', 'danger');
        }).catch(function (e) {
            failed('ai-analyze', e);
            body.innerHTML = prev || aiEmpty();
            toast(errMsg(e, 'AI 분석에 실패했습니다.'), 'danger');
        }).then(function () { _aiRunning = false; syncAiButton(); });
    };
    window.sosDeleteAi = function () {
        Common.fetchJSON(api('/ai-insight'), { method: 'DELETE' }).then(function () {
            _aiHtml = null;
            byId('sosAiBody').innerHTML = aiEmpty();
            setAiSev('');
            syncAiButton();
        }).catch(function (e) { failed('ai delete', e); toast(errMsg(e, 'AI 분석을 지우지 못했습니다.'), 'danger'); });
    };

    // ── 다운로드·삭제 ─────────────────────────────────────────
    window.sosDownloadOriginal = function () {
        var url = '/api/sosreport/download/' + encodeURIComponent(SOS_FILENAME);
        if (window.Common && Common.downloadFile) Common.downloadFile(url, { fallbackName: SOS_FILENAME });
        else window.location.href = url;
    };
    window.sosOpenDelete = function () { var e = byId('sosDeleteErr'); if (e) e.textContent = ''; showModal(byId('sosDeleteModal')); };
    window.sosCloseDelete = function () { hideModal(byId('sosDeleteModal')); };
    window.sosConfirmDelete = function () {
        var btn = byId('sosDeleteBtn'), chk = byId('sosDeleteFileChk');
        btn.disabled = true;
        Common.fetchJSON('/api/sosreport/' + encodeURIComponent(SOS_FILENAME) + '?deleteFile=' + (!chk || chk.checked ? 'true' : 'false'), { method: 'DELETE' })
            .then(function () { stopPolling(); window.location.href = page('/sosreport'); })
            .catch(function (e) {
                failed('delete', e);
                btn.disabled = false;
                var err = byId('sosDeleteErr'); if (err) err.textContent = errMsg(e, '삭제하지 못했습니다.');
            });
    };
    document.addEventListener('keydown', function (e) {
        if (e.key !== 'Escape') return;
        window.sosCloseDelete(); window.sosCloseReanalyze();
    });

    // ── 시작 ──────────────────────────────────────────────────
    var filter = byId('sosTreeFilter'), filterTimer = null;
    if (filter) filter.addEventListener('input', function () { clearTimeout(filterTimer); filterTimer = setTimeout(applyTreeFilter, 180); });

    var wantStart = /[?&]start=1(?:&|$)/.test(window.location.search);
    if (wantStart && window.history && history.replaceState) {
        // 새로 고침이 분석을 다시 걸지 않게 표시를 지운다
        history.replaceState(null, '', window.location.pathname);
    }
    if (_status === 'SUCCESS') loadAndRender();
    else if (_status === 'ANALYZING') startPolling();
    else if (wantStart && SOS_FILE_EXISTS && (_status === 'NOT_ANALYZED' || _status === 'ERROR')) request(_status === 'ERROR' ? 'reanalyze' : 'analyze');
})();
