/* page-intro.js — 화면 소개 모달 공용 (2026-12-24, 단계 넘김형)
 *
 * 코어 덤프 · GC 로그 · 스레드 덤프 · sosreport 목록 화면이 쓴다. 마크업은 fragments/page-intro.html, 스타일은 /css/page-intro.css.
 * - 계정별 첫 방문에 자동으로 뜬다: 서버가 <body data-page-intro="show|hidden"> 로 알려 준다(users.*_intro_hidden_at).
 * - 화면 키는 모달의 data-intro-page(core · gclog · threaddump · sosreport) — UserService.IntroPage 와 같다.
 * - '더 이상 보지 않기' 는 닫을 때 저장한다(POST /api/account/intro {page, hidden}). 확인뿐 아니라 ×·Esc·바깥 클릭으로
 *   닫아도 체크 상태가 저장값과 다르면 보낸다 — 확인은 마지막 장에만 있어서, 체크하고 바로 닫은 사람에게 다음에 또 뜨지 않게.
 *   체크를 풀고 닫으면 다시 뜨게 되돌린다. 저장에 실패하면 알리고 모달은 닫는다(다음 방문에 다시 뜬다).
 * - 상단바 제목 옆 "화면 소개" 버튼(#pageIntroHelpBtn)으로 언제든 다시 연다.
 * - 휴대폰에서는 좌우로 밀어 장을 넘긴다. 떠 있는 동안 <html class="pi-lock"> 으로 뒤 화면 스크롤을 막는다(좁은 화면만).
 * - 계정 단위라 브라우저 저장소에 두지 않는다.
 */
(function () {
    'use strict';

    var ov = document.getElementById('pageIntroModal');
    var helpBtn = document.getElementById('pageIntroHelpBtn');
    if (!ov || !helpBtn) return;

    var slides = Array.prototype.slice.call(ov.querySelectorAll('.pi-slide'));
    var dots = Array.prototype.slice.call(ov.querySelectorAll('.pi-dot'));
    var count = document.getElementById('piCount');
    var prevBtn = document.getElementById('piPrev');
    var nextBtn = document.getElementById('piNext');
    var okBtn = document.getElementById('piOk');
    var hideChk = document.getElementById('piHide');
    var body = document.getElementById('piBody');
    var box = document.getElementById('piBox');

    var pageKey = ov.getAttribute('data-intro-page');
    var last = slides.length - 1;
    var step = 0;
    var seq = 0;
    var returnFocus = null;
    // 서버에 저장된 값 — 닫을 때 체크 상태와 다를 때만 보낸다
    var savedHidden = document.body.getAttribute('data-page-intro') !== 'show';

    function reduceMotion() {
        return !!(window.Common && Common.reduceMotion && Common.reduceMotion());
    }

    function go(n, focusNav) {
        n = Math.max(0, Math.min(last, n));
        var dir = n < step ? 'from-l' : 'from-r';
        var changed = n !== step;
        step = n;
        slides.forEach(function (s, i) {
            s.classList.remove('from-l', 'from-r');
            s.classList.toggle('is-on', i === n);
        });
        if (changed) {
            void slides[n].offsetWidth;          // 같은 방향으로 연달아 넘겨도 연출이 다시 돌게
            slides[n].classList.add(dir);
        }
        dots.forEach(function (d, i) {
            d.classList.toggle('is-on', i === n);
            if (i === n) d.setAttribute('aria-current', 'step'); else d.removeAttribute('aria-current');
        });
        count.textContent = (n + 1) + ' / ' + slides.length;
        prevBtn.hidden = n === 0;
        nextBtn.hidden = n === last;
        okBtn.hidden = n !== last;
        body.scrollTop = 0;
        // 누른 버튼이 사라지면(다음 → 확인, 첫 장의 이전) 포커스를 남은 주 버튼으로 옮긴다
        if (focusNav) (n === last ? okBtn : nextBtn).focus();
    }

    function open() {
        if (ov.classList.contains('open') && !ov.classList.contains('closing')) return;
        returnFocus = document.activeElement;
        seq++;
        hideChk.checked = savedHidden;
        go(0, false);
        slides[0].classList.remove('from-l', 'from-r');
        ov.classList.remove('closing');
        ov.classList.add('open');
        document.documentElement.classList.add('pi-lock');
        // 터치 기기에서 버튼에 바로 포커스를 주면 누르지도 않은 버튼에 굵은 테두리가 뜬다 — 상자에 준다
        (window.matchMedia && window.matchMedia('(pointer: coarse)').matches ? box : nextBtn).focus();
    }

    function close() {
        if (!ov.classList.contains('open') || ov.classList.contains('closing')) return;
        persist(hideChk.checked);
        var mine = ++seq;
        var fin = function () {
            if (seq !== mine) return;
            ov.classList.remove('open', 'closing');
            document.documentElement.classList.remove('pi-lock');
            // 첫 방문 자동 표시는 돌아갈 곳이 없다 — 다시 여는 버튼으로 보낸다
            var back = (returnFocus && returnFocus !== document.body && document.contains(returnFocus)) ? returnFocus : helpBtn;
            back.focus();
        };
        if (reduceMotion() || !(window.Common && Common.afterMotion)) { fin(); return; }
        ov.classList.add('closing');
        Common.afterMotion(ov, 'animationend', 260, fin);
    }

    function persist(hidden) {
        if (hidden === savedHidden) return;
        Common.fetchJSON('/api/account/intro', { method: 'POST', body: JSON.stringify({ page: pageKey, hidden: hidden }) })
            .then(function () { savedHidden = hidden; })
            .catch(function (e) {
                Common.logError('page-intro.save', e);
                if (Common.toast) {
                    Common.toast('"더 이상 보지 않기" 설정을 저장하지 못했습니다' + (e && e.message ? ' — ' + e.message : ''), 'error');
                }
            });
    }

    helpBtn.addEventListener('click', open);
    document.getElementById('piClose').addEventListener('click', close);
    okBtn.addEventListener('click', close);
    prevBtn.addEventListener('click', function () { go(step - 1, step - 1 === 0); });
    nextBtn.addEventListener('click', function () { go(step + 1, step + 1 === last); });
    dots.forEach(function (d, i) { d.addEventListener('click', function () { go(i, false); }); });
    ov.addEventListener('click', function (e) { if (e.target === ov) close(); });

    // 좌우로 밀어 넘기기 — 세로 스크롤·두 손가락 확대와 헷갈리지 않게 가로로 뚜렷이 민 한 손가락만 본다
    var swipe = null;
    body.addEventListener('touchstart', function (e) {
        swipe = e.touches.length === 1 ? { x: e.touches[0].clientX, y: e.touches[0].clientY } : null;
    }, { passive: true });
    body.addEventListener('touchcancel', function () { swipe = null; }, { passive: true });
    body.addEventListener('touchend', function (e) {
        if (!swipe || !e.changedTouches.length) return;
        var dx = e.changedTouches[0].clientX - swipe.x, dy = e.changedTouches[0].clientY - swipe.y;
        swipe = null;
        if (Math.abs(dx) < 48 || Math.abs(dx) < Math.abs(dy) * 1.5) return;
        go(step + (dx < 0 ? 1 : -1), false);
    }, { passive: true });

    ov.addEventListener('keydown', function (e) {
        if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(); return; }
        var inField = e.target && e.target.tagName === 'INPUT';
        if (e.key === 'ArrowRight' && !inField) { e.preventDefault(); go(step + 1, false); return; }
        if (e.key === 'ArrowLeft' && !inField) { e.preventDefault(); go(step - 1, false); return; }
        if (e.key !== 'Tab') return;
        // 포커스를 모달 안에 가둔다
        var items = Array.prototype.filter.call(ov.querySelectorAll('button, input'), function (el) {
            return !el.hidden && !el.disabled && el.offsetParent !== null;
        });
        if (!items.length) return;
        var first = items[0], end = items[items.length - 1];
        if (e.shiftKey && (document.activeElement === first || document.activeElement === box)) { e.preventDefault(); end.focus(); }
        else if (!e.shiftKey && document.activeElement === end) { e.preventDefault(); first.focus(); }
    });

    if (!savedHidden) open();
})();
