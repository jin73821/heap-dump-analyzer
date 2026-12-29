/* upload-name.js — 업로드 이름 중복 확인·이름 바꾸기 확인 창 (2026-12-23, v2.8.1)
 *
 * 업로드 화면 전부(대시보드·Files 의 upload-queue.js, GC 로그·스레드 덤프·sosreport·코어 덤프 목록)가 이것 하나를 쓴다.
 *   ① 전송 전  UploadName.resolve(items) — 서버에 같은 이름이 있으면 시각을 붙인 이름으로 올릴지 묻는다
 *      힙 덤프는 파일만 지워지고 분석 결과가 남은 이름이면, 그 결과를 지울지 이름을 바꿀지 고르게 한다(askPreserved)
 *   ② 전송 후  UploadName.askAfterConflict(name, body) — 그 사이 같은 이름이 생겨 409 가 오면 한 번 더 묻는다
 * 새 이름은 서버가 정한다(util/UniqueNames). 여기서 이름을 만들지 말 것 — 규칙이 둘로 갈라진다. */
(function (global) {
    'use strict';

    var TAG = '[UploadName]';
    var esc = function (s) { return global.Common.escHtml(s); };

    var CSS = '.upn-ov{position:fixed;inset:0;z-index:10020;display:flex;align-items:center;justify-content:center;padding:16px;'
        + 'background:rgba(0,0,0,.5);animation:upn-fade .16s ease-out both}'
        + '.upn-box{background:#fff;border-radius:10px;padding:22px 24px;width:100%;max-width:560px;max-height:84vh;display:flex;flex-direction:column;'
        + 'animation:upn-in .18s ease-out both;font-family:inherit}'
        + '.upn-box h3{margin:0 0 6px;font-size:16px;font-weight:700;color:#1F2937}'
        + '.upn-lead{margin:0 0 14px;font-size:13px;line-height:1.6;color:#4B5563}'
        + '.upn-list{margin:0 0 18px;padding:0;list-style:none;overflow-y:auto;border:1px solid #E5E7EB;border-radius:8px}'
        + '.upn-list li{padding:10px 12px;font-size:13px;line-height:1.5;overflow-wrap:anywhere}'
        + '.upn-list li+li{border-top:1px solid #F3F4F6}'
        + '.upn-old{color:#6B7280}.upn-new{color:#1D4ED8;font-weight:600}'
        + '.upn-k{display:inline-block;width:44px;font-size:12px;color:#6B7280;font-weight:400}'
        + '.upn-btns{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:8px}'
        + '.upn-btns button{padding:9px 16px;border:none;border-radius:8px;font-size:13px;font-weight:600;font-family:inherit;cursor:pointer}'
        + '.upn-btns button:focus-visible{outline:2px solid #1D4ED8;outline-offset:2px}'
        + '.upn-ov.upn-out{animation:upn-fade-out .14s ease-in both;pointer-events:none}'
        + '@keyframes upn-fade{from{opacity:0}}@keyframes upn-fade-out{to{opacity:0}}'
        + '@keyframes upn-in{from{opacity:0;transform:translateY(10px)}}'
        + '@media (prefers-reduced-motion:reduce){.upn-ov,.upn-box,.upn-ov.upn-out{animation:none}}';

    function ensureCss() {
        if (document.getElementById('upnCss')) return;
        var st = document.createElement('style');
        st.id = 'upnCss';
        st.textContent = CSS;
        document.head.appendChild(st);
    }

    /**
     * 선택 창. buttons = [{value, label, cls}] — 마지막 버튼이 기본 선택(초점)이고 첫 버튼이 Esc 다.
     * leadHtml·listHtml 은 호출하는 쪽이 이스케이프한다.
     * @returns Promise<value>
     */
    function dialog(title, leadHtml, listHtml, buttons) {
        ensureCss();
        return new Promise(function (resolve) {
            var before = document.activeElement;
            var ov = document.createElement('div');
            ov.className = 'upn-ov';
            ov.innerHTML = '<div class="upn-box" role="dialog" aria-modal="true" aria-labelledby="upnTitle" aria-describedby="upnLead">'
                + '<h3 id="upnTitle">' + esc(title) + '</h3><p class="upn-lead" id="upnLead">' + leadHtml + '</p>'
                + '<ul class="upn-list">' + listHtml + '</ul><div class="upn-btns">'
                + buttons.map(function (b) { return '<button type="button" class="' + b.cls + '" data-upn="' + b.value + '">' + esc(b.label) + '</button>'; }).join('')
                + '</div></div>';
            var els = Array.prototype.slice.call(ov.querySelectorAll('[data-upn]'));
            var done = false;
            function close(value) {
                if (done) return;
                done = true;
                document.removeEventListener('keydown', onKey, true);
                var fin = function () { ov.remove(); };
                if (global.Common.reduceMotion()) fin();
                else { ov.classList.add('upn-out'); global.Common.afterMotion(ov, 'animationend', 260, fin); }
                if (before && before.focus && document.contains(before)) before.focus();
                resolve(value);
            }
            function onKey(e) {
                if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(buttons[0].value); return; }
                if (e.key !== 'Tab') return;
                e.preventDefault();                       // 창 밖의 업로드 버튼으로 초점이 새지 않게 창 안의 버튼만 돈다
                els[(els.indexOf(document.activeElement) + (e.shiftKey ? -1 : 1) + els.length) % els.length].focus();
            }
            els.forEach(function (b) { b.onclick = function () { close(b.getAttribute('data-upn')); }; });
            document.addEventListener('keydown', onKey, true);
            document.body.appendChild(ov);
            els[els.length - 1].focus();
        });
    }

    function line(cls, key, value) {
        return '<div class="' + cls + '"><span class="upn-k">' + key + '</span>' + esc(value) + '</div>';
    }

    /** 같은 이름의 파일이 있다. rows = [{name, suggestedName}] → Promise<boolean> true = 이름 바꿔 업로드 */
    function ask(rows, opts) {
        opts = opts || {};
        return dialog('같은 이름의 파일이 이미 있습니다' + (rows.length > 1 ? ' (' + rows.length + '개)' : ''),
            (opts.late ? '올리는 동안 같은 이름의 파일이 생겼습니다. 파일을 다시 전송해야 합니다.<br>' : '')
                + '이름을 바꿔서 업로드할까요? 기존 파일은 그대로 둡니다.',
            rows.map(function (r) { return '<li>' + line('upn-old', '기존', r.name) + line('upn-new', '변경', r.suggestedName) + '</li>'; }).join(''),
            [{ value: 'no', label: opts.cancelLabel || '건너뛰기', cls: 'mbtn-cancel' }, { value: 'yes', label: '이름 바꿔 업로드', cls: 'mbtn-confirm' }]
        ).then(function (v) { return v === 'yes'; });
    }

    /**
     * 파일은 지웠는데 분석 결과가 남은 힙 덤프 — 결과를 지울지, 이름을 바꿀지 고른다. 지우는 선택이라 파일마다 따로 묻는다.
     * row = {name, suggestedName, canDelete, analyzing, analyzedAt}. 삭제는 ADMIN 만(서버도 막는다).
     * @returns Promise<{name, skip, replaceAnalysis}>
     */
    function askPreserved(row) {
        var lead = '파일은 지워졌지만 분석 결과가 남아 있습니다. 이름을 그대로 쓰면 이전 결과가 새 파일의 결과처럼 보입니다.<br>'
            + (row.canDelete ? '<b>기존 분석을 지우면</b> 분석 결과와 AI 해석이 영구 삭제됩니다. AI 채팅 기록은 남습니다.'
                : row.analyzing ? '이전 파일의 분석이 진행 중이라 기존 분석을 지울 수 없습니다.'
                : '기존 분석 결과의 삭제는 관리자만 할 수 있습니다. 이름을 바꿔 업로드하세요.');
        var buttons = [{ value: 'no', label: '건너뛰기', cls: 'mbtn-cancel' }];
        if (row.canDelete) buttons.push({ value: 'purge', label: '기존 분석 지우고 업로드', cls: 'mbtn-danger' });
        buttons.push({ value: 'yes', label: '이름 바꿔 업로드', cls: 'mbtn-confirm' });
        return dialog('같은 이름의 분석 결과가 남아 있습니다', lead,
            '<li>' + line('upn-old', '파일', row.name) + (row.analyzedAt ? line('upn-old', '분석', row.analyzedAt) : '')
                + line('upn-new', '변경', row.suggestedName) + '</li>', buttons
        ).then(function (v) {
            return { name: v === 'yes' ? row.suggestedName : row.name, skip: v === 'no', replaceAnalysis: v === 'purge' };
        });
    }

    /**
     * 전송 전 확인. items = [{type, name, size, core}] — type 은 upload-queue 의 분류 이름과 같다(heapdump·coredump·exec·gclog·threaddump·sosreport).
     * 겹친 파일이 없으면 창 없이 바로 끝난다. 확인 자체가 실패하면 원래 이름으로 진행한다 — 덮어쓰기는 업로드 API 가 막는다.
     * @returns Promise<[{name, skip, replaceAnalysis}]> items 와 같은 순서
     */
    function resolve(items, opts) {
        var out = items.map(function (it) { return { name: it.name, skip: false, replaceAnalysis: false }; });
        if (!items.length) return Promise.resolve(out);
        return global.Common.fetchJSON('/api/upload/check-names', {
            method: 'POST',
            body: JSON.stringify({ items: items.map(function (it) {
                return { type: it.type, filename: it.name, size: it.size, core: it.core || null };
            }) })
        }).then(function (d) {
            var dup = [], left = [];
            ((d && d.results) || []).forEach(function (r, i) {
                if (!r.suggestedName || !out[i]) return;
                var row = Object.assign({}, r, { i: i, name: items[i].name });
                if (r.preserved) left.push(row);
                else if (r.exists) dup.push(row);
            });
            var first = !dup.length ? Promise.resolve() : ask(dup, opts).then(function (ok) {
                dup.forEach(function (r) {
                    if (ok) out[r.i].name = r.suggestedName;
                    else out[r.i].skip = true;
                });
            });
            return left.reduce(function (chain, r) {
                return chain.then(function () { return askPreserved(r); }).then(function (c) { out[r.i] = c; });
            }, first).then(function () { return out; });
        }, function (e) {
            global.Common.logError(TAG + ' 이름 확인 실패 — 원래 이름으로 진행', e);
            return out;
        });
    }

    /**
     * 업로드 응답이 이름 중복(409)이면 바꿔 올릴지 묻는다.
     * @param body 파싱한 응답 본문
     * @returns Promise<string|null> 새 이름. 중복이 아니거나 사용자가 거절하면 null
     */
    function askAfterConflict(name, body, opts) {
        if (!body || body.code !== 'DUPLICATE_NAME' || !body.suggestedName) return Promise.resolve(null);
        return ask([{ name: name, suggestedName: body.suggestedName }], Object.assign({ late: true }, opts || {}))
            .then(function (ok) { return ok ? body.suggestedName : null; });
    }

    global.UploadName = { resolve: resolve, askAfterConflict: askAfterConflict, askPreserved: askPreserved };
})(window);
