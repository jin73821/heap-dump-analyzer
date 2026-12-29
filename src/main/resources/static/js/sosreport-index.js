/* sosreport 목록·업로드 (2026-12-23).
 * 화면 이동은 전부 Common.appPath 를 거친다 — 내부망 프록시는 /sosreport 를 보정하지 않는다(CLAUDE.md 함정 92).
 * 인라인 onclick 에 값을 이어 붙이지 않는다 — 값은 data-* 에 두고 this.dataset 으로 읽는다(함정 112). */
(function () {
    'use strict';

    var TAG = '[SosReportIndex]';
    function ignored(where, e) { if (window.Common) window.Common.logIgnored(TAG + ' ' + where, e); }
    function failed(where, e)  { if (window.Common) window.Common.logError(TAG + ' ' + where, e); }
    function esc(s) { return window.Common ? Common.escHtml(String(s == null ? '' : s)) : String(s == null ? '' : s); }
    function byId(id) { return document.getElementById(id); }
    function page(path) { return window.Common && Common.appPath ? Common.appPath(path) : path; }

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

    function toast(msg, type) {
        if (window.Common && Common.toast) { Common.toast(msg, type || 'info'); return; }
        alert(msg);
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

    // ── 업로드 ────────────────────────────────────────────────
    var _files = [], _uploading = false;
    var NAME_RE = /\.(tar|tar\.xz|tar\.gz|tar\.bz2|txz|tgz)$/i;

    function readJsonSafe(text) {
        try { return JSON.parse(text); } catch (e) { ignored('upload response', e); return null; }
    }
    function httpMsg(status, body) {
        if (body && (body.error || body.message)) return body.error || body.message;
        if (status === 401 || status === 403) return '세션이 만료되었습니다. 다시 로그인하세요.';
        if (status === 413) return '업로드 크기 상한을 넘는 파일입니다.';
        if (status === 503) return '서버를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도하세요.';
        return '업로드 실패 (HTTP ' + status + ')';
    }

    function showUploadErr(lines) {
        var err = byId('sosUploadErr');
        if (!err) return;
        if (!lines || !lines.length) { err.classList.remove('visible'); err.innerHTML = ''; return; }
        err.innerHTML = lines.map(function (l) { return '<div>' + esc(l) + '</div>'; }).join('');
        err.classList.add('visible');
    }

    function setFiles(list) {
        var picked = [], problems = [];
        Array.prototype.forEach.call(list || [], function (f) {
            if (!NAME_RE.test(f.name)) { problems.push(f.name + ' — tar.xz / tar.gz / tar.bz2 아카이브가 아닙니다.'); return; }
            if (SOS_MAX_BYTES && f.size > SOS_MAX_BYTES) {
                problems.push(f.name + ' — 상한(' + Common.formatBytes(SOS_MAX_BYTES) + ')을 넘습니다.');
                return;
            }
            picked.push(f);
        });
        _files = picked;
        showUploadErr(problems);
        var nameEl = byId('sosFileName'), zone = byId('sosDropZone'), btn = byId('sosUploadBtn'), label = byId('sosUploadLabel');
        if (nameEl) {
            nameEl.textContent = !_files.length ? ''
                : (_files.length === 1 ? _files[0].name + ' (' + Common.formatBytes(_files[0].size) + ')' : _files.length + '개 파일 선택됨');
        }
        if (zone) zone.classList.toggle('has-file', _files.length > 0);
        if (btn) btn.disabled = !_files.length || _uploading;
        if (label) label.textContent = _files.length ? '업로드 (' + _files.length + '개)' : 'sosreport 파일을 선택하세요';
    }

    /** name = 저장할 이름(중복이면 시각을 붙인 이름). */
    function uploadOne(file, name, onProgress) {
        return new Promise(function (resolve) {
            var xhr = new XMLHttpRequest();
            xhr.open('POST', '/api/sosreport/upload');
            var hn = Common.csrfHeaderName && Common.csrfHeaderName(), tk = Common.csrfToken && Common.csrfToken();
            if (hn && tk) xhr.setRequestHeader(hn, tk);
            xhr.upload.addEventListener('progress', function (ev) { if (ev.lengthComputable) onProgress(ev.loaded / ev.total); });
            xhr.addEventListener('load', function () {
                var body = readJsonSafe(xhr.responseText);
                if (xhr.status >= 200 && xhr.status < 300 && body && body.success) resolve({ ok: true, name: body.filename || name });
                else if (xhr.status === 409) {
                    // 확인과 저장 사이에 같은 이름이 생겼다 — 새 이름을 고르면 이 파일만 다시 보낸다
                    UploadName.askAfterConflict(name, body).then(function (newName) {
                        resolve(newName ? uploadOne(file, newName, onProgress) : { ok: false, name: name, msg: httpMsg(xhr.status, body) });
                    });
                }
                else resolve({ ok: false, name: name, msg: httpMsg(xhr.status, body) });
            });
            xhr.addEventListener('error', function () { resolve({ ok: false, name: name, msg: '네트워크 오류' }); });
            xhr.addEventListener('abort', function () { resolve({ ok: false, name: name, msg: '취소됨' }); });
            var fd = new FormData();
            fd.append('sosReportFile', file, name);
            xhr.send(fd);
        });
    }

    function startUpload() {
        if (_uploading || !_files.length) return;
        _uploading = true;
        var btn = byId('sosUploadBtn'), label = byId('sosUploadLabel'), fill = byId('sosUploadFill');
        var picked = _files.slice(), files = [], results = [];
        btn.disabled = true;
        showUploadErr(null);
        var step = function (i) {
            if (i >= files.length) { finishUpload(results); return; }
            label.textContent = '업로드 중 ' + (i + 1) + '/' + files.length + ' …';
            uploadOne(files[i].file, files[i].name, function (ratio) {
                if (fill) fill.style.width = Math.round(((i + ratio) / files.length) * 100) + '%';
                // 올린 뒤 서버가 형식을 확인하느라 잠깐 걸린다 — 100% 에서 멈춘 것처럼 보이지 않게 알려 준다
                if (ratio >= 1) label.textContent = '형식 확인 중 ' + (i + 1) + '/' + files.length + ' …';
            }).then(function (r) { results.push(r); step(i + 1); });
        };
        // 같은 이름이 있으면 전송 전에 묻는다 — 건너뛴 파일은 빼고 올린다
        UploadName.resolve(picked.map(function (f) { return { type: 'sosreport', name: f.name, size: f.size }; })).then(function (names) {
            picked.forEach(function (f, i) { if (!names[i].skip) files.push({ file: f, name: names[i].name }); });
            if (!files.length) { _uploading = false; setFiles(_files); return; }
            step(0);
        });
    }

    function finishUpload(results) {
        _uploading = false;
        var fill = byId('sosUploadFill'); if (fill) fill.style.width = '0';
        var ok = results.filter(function (r) { return r.ok; }), bad = results.filter(function (r) { return !r.ok; });
        if (bad.length) {
            showUploadErr(bad.map(function (r) { return r.name + ' — ' + r.msg; }));
            var input = byId('sosFileInput'); if (input) input.value = '';
            setFiles([]);
            if (ok.length) toast(ok.length + '개는 올렸습니다. 목록을 새로 고치면 보입니다.', 'info');
            return;
        }
        if (ok.length === 1) {
            window.location.href = page('/sosreport/analyze/' + encodeURIComponent(ok[0].name) + '?start=1');
        } else {
            window.location.href = page('/sosreport');
        }
    }

    function bindUpload() {
        var input = byId('sosFileInput'), zone = byId('sosDropZone'), btn = byId('sosUploadBtn'), clear = byId('sosClearBtn');
        if (!input || !zone) return;
        input.addEventListener('change', function () { setFiles(input.files); });
        ['dragenter', 'dragover'].forEach(function (ev) {
            zone.addEventListener(ev, function (e) { e.preventDefault(); zone.classList.add('dragover'); });
        });
        ['dragleave', 'drop'].forEach(function (ev) {
            zone.addEventListener(ev, function (e) { e.preventDefault(); zone.classList.remove('dragover'); });
        });
        zone.addEventListener('drop', function (e) { if (e.dataTransfer && e.dataTransfer.files) setFiles(e.dataTransfer.files); });
        if (clear) clear.addEventListener('click', function (e) { e.preventDefault(); e.stopPropagation(); input.value = ''; setFiles([]); });
        if (btn) btn.addEventListener('click', startUpload);
    }

    // ── 목록 필터 ─────────────────────────────────────────────
    function applyFilter() {
        var q = ((byId('sosFilter') || {}).value || '').trim().toLowerCase();
        var st = (byId('sosStatusFilter') || {}).value || 'all';
        var rows = document.querySelectorAll('#sosTable tbody tr.sos-row'), shown = 0;
        Array.prototype.forEach.call(rows, function (tr) {
            var hay = ((tr.dataset.name || '') + ' ' + (tr.dataset.host || '')).toLowerCase();
            var ok = (!q || hay.indexOf(q) >= 0) && (st === 'all' || tr.dataset.status === st);
            tr.style.display = ok ? '' : 'none';
            if (ok) shown++;
        });
        var none = byId('sosNoMatch'); if (none) none.style.display = rows.length && !shown ? '' : 'none';
        var cnt = byId('sosCount'); if (cnt) cnt.textContent = (shown === rows.length ? rows.length : shown + ' / ' + rows.length) + '건';
    }

    function bindRows() {
        var f = byId('sosFilter'), s = byId('sosStatusFilter');
        if (f) f.addEventListener('input', applyFilter);
        if (s) s.addEventListener('change', applyFilter);
        // 행 아무 데나 누르면 결과 화면으로 — 링크·버튼을 누른 것은 그대로 둔다
        Array.prototype.forEach.call(document.querySelectorAll('#sosTable tbody tr.sos-row'), function (tr) {
            tr.addEventListener('click', function (e) {
                if (e.target.closest('a, button, input, select')) return;
                window.location.href = page('/sosreport/analyze/' + encodeURIComponent(tr.dataset.filename));
            });
        });
    }

    // ── 다운로드·삭제 ─────────────────────────────────────────
    window.sosDownload = function (filename) {
        var url = '/api/sosreport/download/' + encodeURIComponent(filename);
        if (window.Common && Common.downloadFile) Common.downloadFile(url, { fallbackName: filename });
        else window.location.href = url;
    };

    var _deleteTarget = null;
    window.sosOpenDelete = function (filename, deleted) {
        _deleteTarget = filename;
        byId('sosDeleteFilename').textContent = filename;
        var row = byId('sosDeleteFileRow'), chk = byId('sosDeleteFileChk');
        var gone = String(deleted) === 'true';
        if (row) row.style.display = gone ? 'none' : '';
        if (chk) chk.checked = true;
        var err = byId('sosDeleteErr'); if (err) err.textContent = '';
        showModal(byId('sosDeleteModal'));
    };
    window.sosCloseDelete = function () { hideModal(byId('sosDeleteModal')); };
    window.sosConfirmDelete = function () {
        if (!_deleteTarget) return;
        var btn = byId('sosDeleteBtn'), chk = byId('sosDeleteFileChk');
        btn.disabled = true;
        Common.fetchJSON('/api/sosreport/' + encodeURIComponent(_deleteTarget) + '?deleteFile=' + (chk && chk.checked ? 'true' : 'false'), { method: 'DELETE' })
            .then(function () { window.location.href = page('/sosreport'); })
            .catch(function (e) {
                failed('delete', e);
                btn.disabled = false;
                var err = byId('sosDeleteErr'); if (err) err.textContent = errMsg(e, '삭제하지 못했습니다.');
            });
    };

    document.addEventListener('keydown', function (e) {
        if (e.key === 'Escape') window.sosCloseDelete();
    });

    bindUpload();
    bindRows();
})();
