/**
 * memo-local.js — 메모장이 브라우저(localStorage)에 남기는 본문 항목의 단일 출처 (window.MemoLocal)
 *
 * 항목 3종 — 모두 사용자명별 키이고 값은 JSON {text, at, ts}:
 *   memoDraft:<user>   본문 카드(/account) → 새창(/account/memo) 인계. 읽으면 지운다       보관 기한 10분
 *   memoBackup:<user>  서버에 넣지 못한 내용(세션 만료 등)의 안전망                         보관 기한 24시간
 *   memoUndo:<user>    백업 복구 직전 스냅샷(복구 되돌리기용)                                보관 기한 24시간
 *   (at = 화면 표시용 로컬 시각 문자열, ts = 기한 판정용 epoch ms)
 *
 * 보안 조사 S5-008: 이 본문들이 로그아웃 뒤에도 기한 없이 남아, 공용 PC 의 다음 사용자가 개발자 도구로 읽을 수 있었다.
 *  - 직접 로그아웃(/login?logout) → 로그인 화면이 모든 사용자의 항목을 지운다 — purge(true).
 *  - 세션 만료·강제 종료(/login?expired·?ended=)는 지우지 않는다. 백업은 바로 그때 쓰려고 남기는 것이다
 *    (session-timeout.js 만료 훅). 대신 보관 기한이 지나면 읽을 때와 로그인 화면을 열 때 지운다 — purge(false).
 *  - 시각을 알 수 없는 항목(손상·옛 형식 초안)은 기한이 지난 것으로 본다.
 *
 * 로그인 화면(login.html)도 싣는다 — 그래서 memo.js(BroadcastChannel 을 여는 78KB 모듈)와 나눴다.
 * 메모 화면(account.html·account-memo.html)은 이 파일을 memo.js 보다 먼저 실어야 한다(MemoLocalStorageTest).
 */
(function () {
    'use strict';

    var ML = {};
    window.MemoLocal = ML;

    var MINUTE = 60 * 1000;
    var HOUR = 60 * MINUTE;

    ML.PREFIX = { draft: 'memoDraft:', backup: 'memoBackup:', undo: 'memoUndo:' };
    ML.KEEP_MS = { draft: 10 * MINUTE, backup: 24 * HOUR, undo: 24 * HOUR };

    /* 삼킨 예외 기록 — 로그인 화면에는 common.js 가 없어 콘솔 debug 로 남긴다 */
    function ignored(where, e) {
        if (window.Common && window.Common.logIgnored) { window.Common.logIgnored('[MemoLocal] ' + where, e); return; }
        if (window.console && console.debug) console.debug('[MemoLocal] ' + where + ':', (e && e.message) || e);
    }

    function storage() { return window.localStorage; }

    function keyOf(kind, username) { return ML.PREFIX[kind] + (username || '_'); }

    function kindOfKey(k) {
        for (var kind in ML.PREFIX) {
            if (Object.prototype.hasOwnProperty.call(ML.PREFIX, kind) && k.indexOf(ML.PREFIX[kind]) === 0) return kind;
        }
        return null;
    }

    /** 보관 시각(epoch ms). ts 가 없으면(2026-12-21 이전 백업·되돌리기) at 을 해석한다. 모르면 NaN. */
    function savedAt(entry) {
        if (!entry) return NaN;
        if (typeof entry.ts === 'number' && isFinite(entry.ts)) return entry.ts;
        if (entry.at) {
            var t = new Date(String(entry.at)).getTime();   // 로컬 'YYYY-MM-DDTHH:MM:SS' · 옛 UTC ISO 둘 다
            if (!isNaN(t)) return t;
        }
        return NaN;
    }

    function parse(raw) {
        if (raw == null) return null;
        try {
            var v = JSON.parse(raw);
            return (v && typeof v === 'object' && typeof v.text === 'string') ? v : null;
        } catch (e) {
            return null;   // 옛 형식 초안(맨 문자열)·손상 값 — 시각을 모르므로 지울 대상
        }
    }

    /** 기한이 지났거나 시각을 알 수 없거나 형식이 다르면 true. */
    ML.isExpired = function (kind, entry, now) {
        var t = savedAt(entry);
        if (isNaN(t)) return true;
        return ((now == null ? Date.now() : now) - t) > ML.KEEP_MS[kind];
    };

    /**
     * 본문을 보관한다. at 은 화면에 보일 시각 문자열(memo.js 의 Memo.localTs()).
     * ⚠ 저장 실패(용량 초과·저장소 차단)는 던진다 — 호출 측마다 실패의 무게가 달라 각자 처리한다.
     */
    ML.write = function (kind, username, text, at) {
        storage().setItem(keyOf(kind, username),
            JSON.stringify({ text: text == null ? '' : String(text), at: at || '', ts: Date.now() }));
    };

    /** {text, at, ts} 또는 null. 기한이 지났거나 손상된 항목은 지우고 null. */
    ML.read = function (kind, username) {
        var k = keyOf(kind, username);
        try {
            var raw = storage().getItem(k);
            if (raw == null) return null;
            var entry = parse(raw);
            if (!entry || ML.isExpired(kind, entry)) {
                storage().removeItem(k);
                return null;
            }
            return entry;
        } catch (e) {
            ignored('읽기 실패(localStorage 차단) — key=' + ML.PREFIX[kind], e);
            return null;
        }
    };

    /** 읽고 바로 지운다(1회성 인계). {text, at, ts} 또는 null. */
    ML.take = function (kind, username) {
        var entry = ML.read(kind, username);
        ML.remove(kind, username);
        return entry;
    };

    ML.remove = function (kind, username) {
        try { storage().removeItem(keyOf(kind, username)); }
        catch (e) { ignored('삭제 실패(localStorage 차단) — key=' + ML.PREFIX[kind], e); }
    };

    /**
     * 모든 사용자의 메모 항목을 정리한다. all=true 면 전부(직접 로그아웃), false 면 기한 지난 것만.
     * 지운 개수를 돌려준다(저장소를 쓸 수 없으면 0).
     */
    ML.purge = function (all) {
        var removed = 0;
        try {
            var s = storage(), keys = [], i;
            for (i = 0; i < s.length; i++) keys.push(s.key(i));   // 지우면서 돌면 인덱스가 밀린다 — 먼저 모은다
            var now = Date.now();
            for (i = 0; i < keys.length; i++) {
                var k = keys[i];
                var kind = k == null ? null : kindOfKey(k);
                if (!kind) continue;
                if (all || ML.isExpired(kind, parse(s.getItem(k)), now)) {
                    s.removeItem(k);
                    removed++;
                }
            }
        } catch (e) {
            ignored('정리 실패(localStorage 차단)', e);
        }
        return removed;
    };
})();
