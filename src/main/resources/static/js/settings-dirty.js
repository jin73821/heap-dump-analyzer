/* ──────────────────────────────────────────────────────────────
 * 설정 화면 공통 — 저장하지 않은 변경 추적 · 이탈 경고 · 하단 저장 바 (2026-12-25)
 * /settings/llm · /settings/rag 가 쓴다. 모양은 /css/save-bar.css.
 *
 *   SettingsDirty.watch({ id, label, button, read })   저장 단위 등록. read() = 저장될 값(JSON 으로 비교)
 *   SettingsDirty.mark(id[, snap])   지금 값(또는 snap)을 '저장된 값' 으로 삼는다 — 불러온 직후 · 저장 성공 뒤
 *   SettingsDirty.snapshot(id)       저장 요청을 보내기 직전의 값. 응답을 기다리는 동안 고친 것을 저장된 것으로 치지 않는다
 *   SettingsDirty.ensure(id)         불러오기에 실패했을 때 — 기준이 아직 없으면 지금 값을 기준으로 삼는다
 *   SettingsDirty.refresh()          코드로 값을 바꾼 뒤 표시를 맞춘다
 *
 * 기준(mark)이 없는 단위는 변경 없음으로 본다(불러오기 전). 값을 원래대로 되돌리면 변경 없음이다.
 * 관리자가 아니면 아무것도 등록하지 않는다 — 읽기 전용 화면이라 경고할 것이 없다.
 *
 * 경고는 두 겹이다.
 *   ① 화면 안의 링크(배너·상단바·로그아웃) — 무엇이 저장되지 않았는지 적은 확인 창
 *   ② 새로고침·탭 닫기·주소 입력·코드 이동 — 브라우저 기본 경고(문구는 바꿀 수 없다)
 * 세션 만료로 옮겨 갈 때는 경고하지 않는다. 배너 로딩 스피너 가드에 같은 조건을 등록한다(함정 36).
 * ────────────────────────────────────────────────────────────── */
(function (global) {
    'use strict';

    var units = [];
    var leaving = false;        // 확인 창에서 '이동' 을 골랐다 — 뒤따르는 기본 경고를 건너뛴다
    var LEAVE_RESET_MS = 3000;  // 골랐는데도 페이지가 남아 있으면 경고를 되살린다

    function editable() {
        var c = document.querySelector('.container[data-is-admin]');
        return !!c && c.getAttribute('data-is-admin') === 'true';
    }
    function find(id) {
        for (var i = 0; i < units.length; i++) if (units[i].id === id) return units[i];
        return null;
    }
    function read(u) { return JSON.stringify(u.read()); }
    function dirtyUnits() {
        return units.filter(function (u) { return u.base !== undefined && read(u) !== u.base; });
    }

    /** 이탈하면 경고할 상태인가 — beforeunload · 배너 스피너 가드 · 링크 가로채기가 모두 이 판정을 쓴다. */
    function willWarn() { return !leaving && dirtyUnits().length > 0; }

    // ── 저장 바 ───────────────────────────────────────────────
    var stateEl = null;
    function refresh() {
        if (!stateEl) return;
        var d = dirtyUnits();
        var text = d.length
            ? '저장하지 않은 변경: ' + d.map(function (u) { return u.label + ' (' + u.button + ')'; }).join(', ')
            : '';
        if (stateEl.textContent !== text) stateEl.textContent = text;
    }

    function initBar() {
        var bar = document.querySelector('.save-bar');
        if (!bar) return;
        stateEl = bar.querySelector('.save-bar-state');
        var root = document.documentElement;

        // 바 높이 → 본문 아래 여백. 다른 탭으로 가면 바가 숨어 0 이 된다.
        var measure = function () {
            var h = bar.offsetHeight;
            root.style.setProperty('--save-bar-h', h + 'px');
            root.style.scrollPaddingBottom = h ? (h + 12) + 'px' : '';   // Tab 으로 옮긴 입력칸이 바 뒤에 숨지 않게
        };
        if (global.ResizeObserver) new ResizeObserver(measure).observe(bar);
        else global.addEventListener('resize', measure);
        measure();

        // 연결 시험 결과 칸 — 페이지가 내용을 쓰면 보이고, 닫기를 누르면 비운다
        var wrap = bar.querySelector('.save-bar-result');
        if (wrap) {
            var out = wrap.firstElementChild;
            var sync = function () { wrap.hidden = !out.textContent.trim(); };
            new MutationObserver(sync).observe(out, { childList: true, characterData: true, subtree: true });
            wrap.querySelector('.save-bar-x').addEventListener('click', function () { out.textContent = ''; });
            sync();
        }
    }

    // ── 확인 창 ───────────────────────────────────────────────
    var openBox = null;
    function ask(onLeave) {
        if (openBox) return;
        var back = document.activeElement;
        var esc = global.Common.escHtml;
        var ov = document.createElement('div');
        ov.className = 'sd-ov';
        ov.innerHTML = '<div class="sd-box" role="alertdialog" aria-modal="true" aria-labelledby="sdTitle" aria-describedby="sdBody">'
            + '<h2 class="sd-title" id="sdTitle">저장하지 않은 변경이 있습니다</h2>'
            + '<div id="sdBody"><p>이 페이지를 벗어나면 아래 변경이 사라집니다.</p><ul class="sd-list">'
            + dirtyUnits().map(function (u) {
                return '<li><b>' + esc(u.label) + '</b> — ' + esc(u.button) + ' 버튼으로 저장</li>';
            }).join('')
            + '</ul></div><div class="sd-btns">'
            + '<button type="button" class="sd-leave">저장하지 않고 이동</button>'
            + '<button type="button" class="sd-stay">이 페이지에 남기</button></div></div>';
        var stay = ov.querySelector('.sd-stay');
        var leave = ov.querySelector('.sd-leave');
        function close() {
            document.removeEventListener('keydown', onKey, true);
            ov.remove();
            openBox = null;
            if (back && back.focus) back.focus();
        }
        function onKey(e) {
            if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(); }
            else if (e.key === 'Tab') {   // 버튼 둘 사이에서만 돈다
                e.preventDefault();
                (document.activeElement === stay ? leave : stay).focus();
            }
        }
        stay.addEventListener('click', close);
        leave.addEventListener('click', function () { close(); onLeave(); });
        ov.addEventListener('mousedown', function (e) { if (e.target === ov) { e.preventDefault(); close(); } });
        document.addEventListener('keydown', onKey, true);
        document.body.appendChild(ov);
        openBox = ov;
        stay.focus();
    }

    function onLinkClick(e) {
        var a = e.target.closest ? e.target.closest('a') : null;
        // 새 탭·다운로드·#이동·Ctrl+클릭 제외 규칙은 배너와 같은 함수를 쓴다
        if (!a || typeof global._isNavigatingClick !== 'function' || !global._isNavigatingClick(e, a)) return;
        if (!willWarn()) return;
        e.preventDefault();
        e.stopImmediatePropagation();
        ask(function () {
            leaving = true;
            setTimeout(function () { leaving = false; }, LEAVE_RESET_MS);
            a.click();   // 같은 링크를 다시 눌러 원래 동작(로그아웃 폼 전송·모바일 메뉴 닫힘)을 그대로 태운다
        });
    }

    function install() {
        document.addEventListener('click', onLinkClick, true);
        global.addEventListener('beforeunload', function (e) {
            // 세션 만료로 자동 이동 중이면 경고하지 않는다 — '취소' 하면 자동 로그아웃이 무산된다
            if (global.SessionTimeout && global.SessionTimeout.isExpiring()) return;
            if (!willWarn()) return;
            e.preventDefault();
            e.returnValue = '';
        });
        if (typeof global.registerUnloadGuard === 'function') global.registerUnloadGuard(willWarn);
        // 뒤로 가기로 되살아난 화면에서도 다시 경고한다
        global.addEventListener('pageshow', function () { leaving = false; });

        // 버튼으로 값을 채우는 기능(사이드카 기본값 등)이 있어 click 도 본다 — 페이지 핸들러가 끝난 뒤 판정한다
        ['input', 'change', 'click'].forEach(function (t) {
            document.addEventListener(t, function () { setTimeout(refresh, 0); }, true);
        });
    }

    var installed = false;
    global.SettingsDirty = {
        watch: function (u) {
            if (!editable() || find(u.id)) return;
            units.push({ id: u.id, label: u.label, button: u.button, read: u.read, base: undefined });
            if (!installed) { installed = true; install(); }
        },
        snapshot: function (id) { var u = find(id); return u ? read(u) : undefined; },
        mark: function (id, snap) {
            var u = find(id);
            if (!u) return;
            u.base = snap === undefined ? read(u) : snap;
            refresh();
        },
        ensure: function (id) {
            var u = find(id);
            if (u && u.base === undefined) u.base = read(u);
        },
        refresh: refresh,
        willWarn: willWarn
    };

    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', initBar);
    else initBar();
})(window);
