/* ───────────────────────────────────────────────────────────────
 *  Heap Dump Analyzer — 공유 Multi-file Upload Queue
 *
 *  사용 페이지: index.html(/) · files.html(/files)
 *
 *  사전 정의 글로벌 (페이지 Thymeleaf 인라인 스크립트):
 *      MAX_UPLOAD_BYTES   number   업로드 최대 바이트
 *      MAX_UPLOAD_GB      number   업로드 최대 GB (표시용)
 *      ALLOW_ALL_EXT      boolean  확장자 whitelist 우회 여부
 *
 *  사전 정의 DOM (페이지 마크업):
 *      #uploadForm  #uploadZone  #fileInput  #uploadQueueUI  #uploadQueueList
 *
 *  외부 콜백 (선택):
 *      window.onUploadQueueDone  업로드 모달의 [확인] 클릭 시 호출. 기본은 page reload.
 *  ─────────────────────────────────────────────────────────────── */

(function(global) {
    'use strict';

    // 회전 GC 로그 한 세트는 gc.log.0~.4 + gc.log = 6개가 표준이다. 5 로 두면 6번째가 조용히 잘리고,
    // 잘리는 기준이 파일명 순(= 시간 순이 아니다, 함정 60)이라 자동 묶기가 엉뚱한 구성을 만든다.
    // 업로드는 processNextInQueue 로 엄격히 순차라 이 값은 동시성이 아니라 스테이징 크기일 뿐이다.
    var _MAX_QUEUE = 10;
    var _uploadQueue = [];
    var _uploading = false;
    var _uploadCancelled = false;
    var _currentXhr = null;
    var _uploadMode = 'auto'; // 'auto' | 'heapdump' | 'coredump' | 'gclog' | 'threaddump'

    /* ── 작은 유틸 ── */
    function fmtB(b) {
        if (b < 1024) return b + ' B';
        if (b < 1048576) return (b / 1024).toFixed(1) + ' KB';
        if (b < 1073741824) return (b / 1048576).toFixed(1) + ' MB';
        return (b / 1073741824).toFixed(2) + ' GB';
    }
    function fmtSpeed(bps) {
        if (!bps || bps <= 0) return '';
        if (bps < 1024) return bps.toFixed(0) + ' B/s';
        if (bps < 1048576) return (bps / 1024).toFixed(1) + ' KB/s';
        if (bps < 1073741824) return (bps / 1048576).toFixed(1) + ' MB/s';
        return (bps / 1073741824).toFixed(2) + ' GB/s';
    }
    function toast(msg, type) {
        var old = document.querySelector('.toast-msg');
        if (old) old.remove();
        var t = document.createElement('div');
        t.className = 'toast-msg'; t.textContent = msg;
        t.style.cssText = 'position:fixed;top:20px;left:50%;transform:translateX(-50%);z-index:9999;padding:12px 18px;'
            + 'border-radius:8px;font-size:13px;font-weight:500;transition:opacity .4s;box-shadow:0 4px 12px rgba(0,0,0,.15);'
            + (type === 'error'
                ? 'background:#FEE2E2;color:#7F1D1D;border-left:4px solid #EF4444'
                : 'background:#D1FAE5;color:#065F46;border-left:4px solid #10B981');
        document.body.appendChild(t);
        setTimeout(function() { t.style.opacity = '0'; }, 3500);
        setTimeout(function() { t.remove(); }, 4000);
    }
    var escapeHtml = global.Common.escHtml;   // banner.html 이 common.js 선로드

    /* ── 부분 해시 (서버 중복 검사용) ── */
    function computePartialHash(file) {
        return new Promise(function(resolve, reject) {
            try {
                var slice = file.slice(0, 65536);
                var reader = new FileReader();
                reader.onload = function() {
                    try {
                        if (global.crypto && crypto.subtle) {
                            crypto.subtle.digest('SHA-256', reader.result).then(function(buf) {
                                var arr = Array.from(new Uint8Array(buf));
                                resolve(arr.map(function(b) { return b.toString(16).padStart(2, '0'); }).join(''));
                            }).catch(function() { resolve(simpleHash(reader.result)); });
                        } else { resolve(simpleHash(reader.result)); }
                    } catch (e) { resolve(simpleHash(reader.result)); }
                };
                reader.onerror = function() { reject(reader.error); };
                reader.readAsArrayBuffer(slice);
            } catch (e) { reject(e); }
        });
    }
    function simpleHash(buffer) {
        var bytes = new Uint8Array(buffer);
        var h1 = 0x811c9dc5, h2 = 0x01000193;
        for (var i = 0; i < bytes.length; i++) {
            h1 = Math.imul(h1 ^ bytes[i], h2);
            h2 = Math.imul(h2 ^ bytes[i], 0x01000193);
        }
        return (h1 >>> 0).toString(16).padStart(8, '0') + (h2 >>> 0).toString(16).padStart(8, '0');
    }

    /* ── 코어 덤프 파일 판별 ── */
    function isCoreDumpFilename(name) {
        var lower = name.toLowerCase();
        // core.* (core.1234 등) 또는 *.core (vmcore.core 등) 또는 정확히 "core"
        return lower === 'core' || lower.startsWith('core.') || lower.endsWith('.core');
    }
    var _HEAP_EXTS = ['.hprof', '.bin', '.dump', '.hprof.gz', '.bin.gz', '.dump.gz'];
    function isRecognizedHeapExt(name) {
        var l = name.toLowerCase();
        return _HEAP_EXTS.some(function(e) { return l.endsWith(e); });
    }
    /* ── sosreport 판별 (2026-12-23) — sos report 가 붙이는 이름(sosreport-<host>-<날짜>-<난수>.tar.xz). 서버가 내용으로 다시 확인한다.
     *    전용 저장소(/sosreport)로 보낸다 — 판별하지 않으면 힙 확장자 검사에 걸려 거부된다. */
    var _SOS_NAME_RE = /^sosreport-.+\.(tar|tar\.xz|tar\.gz|tar\.bz2|txz|tgz)$/i;
    function isSosReportFilename(name) {
        return _SOS_NAME_RE.test((name || '').split('/').pop());
    }
    function hasNoExtension(name) {
        var base = name.split('/').pop();
        return base.indexOf('.') === -1;
    }
    /* ── GC 로그 파일 판별 (2026-09-14) — gc.log / gc.log.3 / gc.log.1.current / gc-2026-09-14_00-52-33.log / app_gc.log.gz / x.gclog */
    var _GC_LOG_RE = /(^|[-_.])gc(log)?([-_.][^\/]*)?\.log(\.\d+)?(\.current)?(\.gz)?$|\.gclog(\.gz)?$/i;
    function isGcLogFilename(name) {
        var base = (name || '').split('/').pop();
        return _GC_LOG_RE.test(base);
    }
    /* ── GC 로그 내용 판별 (2026-09-14) — 서버 GcLogFormatDetector 와 같은 규칙.
     *    파일명 규칙에 안 맞는 GC 로그(verbosegc.txt, jvm_20260914.out …)도 대시보드에서 GC 로그로 분류하려고
     *    앞부분 64KB 만 읽는다(힙 덤프 확장자·코어 이름은 읽지 않는다 — 수 GB 파일도 slice 라 비용 없음). */
    var _SNIFF_BYTES = 64 * 1024;
    var _UNIFIED_LINE = /^(\[[^\]]*\]){2,}/;
    var _UNIFIED_GC_TAG = /\[(gc|gc,[a-z,]+)\s*\]/;
    var _JDK8_LINE = /^(?:\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{4}: )?(?:\d+\.\d+: )?\[(GC|Full GC|CMS-concurrent)/;
    var _JDK8_HEADER = /^(Java HotSpot\(TM\)|OpenJDK) .*VM \(.*\) for /;
    function looksLikeGcLogText(text) {
        var lines = String(text || '').split(/\r?\n/, 200);
        for (var i = 0; i < lines.length; i++) {
            var l = lines[i];
            if (!l) continue;
            if (_UNIFIED_LINE.test(l) && _UNIFIED_GC_TAG.test(l)) return true;
            if (_JDK8_LINE.test(l) || _JDK8_HEADER.test(l)) return true;
        }
        return false;
    }
    /* ── 스레드 덤프 판별 (2026-11-26) — 서버 ThreadDumpFormatDetector 와 같은 규칙.
     *    ⚠ 아래 정규식 4개는 Java 쪽 NAME_RE·HEADER_RE·THREAD_RE·STATE_RE 와 글자 그대로 같아야 한다(ThreadDumpUploadContractTest 가 대조).
     *    브라우저가 스레드 덤프로 보낸 파일을 서버가 거부하면 업로드가 실패로 끝난다.
     *    이름: threaddump.txt / thread_dump_20261126.log.gz / jstack.12345 / was1-jstack-3.out / x.tdump
     *          / thread.txt / was1_thread_20261127.log / thread1.out / threads.log (2026-11-27 — 구분자로 떨어진 낱말 thread)
     *    mythread.log · threadpool.xml 처럼 낱말 안에 든 thread 는 맞지 않는다. */
    var _TD_NAME_RE = /(^|[-_.])(thread[-_.]?dumps?|threads?\d*|tdump|jstack|stack[-_.]?dump)([-_.][^\/]*)?(\.(txt|log|out|dump|tdump))?(\.\d+)?(\.gz)?$|\.(tdump|threaddump|jstack)(\.gz)?$/i;
    var _TD_HEADER = /Full thread dump .*VM \(.*\):/;
    var _TD_THREAD = /^".+" .*\btid=0x[0-9a-f]+ nid=(?:0x[0-9a-f]+|\d+)\b/;
    var _TD_STATE = /^\s+java\.lang\.Thread\.State: [A-Z_]+/;
    function isThreadDumpFilename(name) {
        var base = (name || '').split('/').pop();
        return _TD_NAME_RE.test(base);
    }
    /** (헤더 그리고 스레드 줄 ≥1) 또는 (스레드 줄 ≥3 그리고 상태 줄 ≥1 — 머리가 잘린 덤프). */
    function looksLikeThreadDumpText(text) {
        var lines = String(text || '').split(/\r?\n/);
        var header = false, threads = 0, states = 0;
        for (var i = 0; i < lines.length; i++) {
            var l = lines[i];
            if (!l) continue;
            if (l.length > 1000) l = l.substring(0, 1000);
            if (!header && _TD_HEADER.test(l)) header = true;
            else if (_TD_THREAD.test(l)) threads++;
            else if (states === 0 && _TD_STATE.test(l)) states++;
            if ((header && threads >= 1) || (threads >= 3 && states >= 1)) return true;
        }
        return false;
    }
    var _tdByContent = (typeof WeakSet !== 'undefined') ? new WeakSet() : null;
    /** 스레드 덤프 내용 판별 대상 — 코어 이름·GC 로그 이름·압축본은 읽지 않는다. 힙 확장자는 이름이 스레드 덤프 규칙에 맞을 때만(thread_dump.dump). */
    function needsThreadDumpSniff(file) {
        var n = file.name || '';
        if (!file.slice || !file.size) return false;
        if (isCoreDumpFilename(n) || isGcLogFilename(n)) return false;
        if (/\.gz$/i.test(n)) return false;
        if (isRecognizedHeapExt(n) && !isThreadDumpFilename(n)) return false;
        return true;
    }
    function readSlice(blob) {
        return blob.text ? blob.text() : new Promise(function (res, rej) {
            var fr = new FileReader(); fr.onload = function () { res(fr.result); }; fr.onerror = function () { rej(fr.error); }; fr.readAsText(blob);
        });
    }
    var _gcByContent = (typeof WeakSet !== 'undefined') ? new WeakSet() : null;
    function needsSniff(file) {
        var n = file.name || '';
        if (!file.slice || !file.size) return false;
        if (isCoreDumpFilename(n) || isRecognizedHeapExt(n) || isGcLogFilename(n)) return false;
        if (/\.gz$/i.test(n)) return false;          // 압축본은 내용을 볼 수 없다 — 이름 규칙(.log.gz)으로만
        return true;
    }
    /** 내용 판별이 필요한 파일만 앞부분을 읽어 GC 로그면 표시해 둔다. 실패해도 업로드는 막지 않는다. */
    function sniffGcLogs(files) {
        if (!_gcByContent || _uploadMode !== 'auto') return Promise.resolve();
        var jobs = [];
        for (var i = 0; i < files.length; i++) {
            (function (f) {
                var gc = needsSniff(f), td = !!_tdByContent && needsThreadDumpSniff(f);
                if (!gc && !td) return;
                var blob = f.slice(0, _SNIFF_BYTES);
                jobs.push(readSlice(blob).then(function (t) {
                    // 스레드 덤프 마커가 더 특정적이다 — GC 줄과 덤프가 함께 든 서버 stdout 은 스레드 덤프로 본다
                    if (td && looksLikeThreadDumpText(t)) { _tdByContent.add(f); return null; }
                    if (gc && looksLikeGcLogText(t)) _gcByContent.add(f);
                    // kill -3 덤프는 로그 끝에 붙는 경우가 많다 — 앞에서 못 찾았으면 뒤 64KB 도 본다
                    if (td && f.size > _SNIFF_BYTES) {
                        return readSlice(f.slice(Math.max(0, f.size - _SNIFF_BYTES))).then(function (tail) {
                            if (looksLikeThreadDumpText(tail)) _tdByContent.add(f);
                        });
                    }
                    return null;
                }).catch(function (e) { if (global.Common) global.Common.logIgnored('[UploadQueue] 내용 판별 실패 — 이름 규칙만 사용: ' + f.name, e); }));
            })(files[i]);
        }
        return Promise.all(jobs);
    }
    function resolveFileType(file) {
        var name = typeof file === 'string' ? file : file.name;
        if (_uploadMode === 'heapdump') return 'heapdump';
        if (_uploadMode === 'coredump') return 'coredump';
        if (_uploadMode === 'gclog') return 'gclog';
        if (_uploadMode === 'threaddump') return 'threaddump';
        // auto: 코어 이름 → 스레드 덤프(내용) → 힙 확장자 → GC 로그(이름) → 스레드 덤프(이름) → GC 로그(내용) → 기타
        if (isSosReportFilename(name)) return 'sosreport';
        if (isCoreDumpFilename(name)) return 'coredump';
        if (_tdByContent && typeof file !== 'string' && _tdByContent.has(file)) return 'threaddump';
        if (isRecognizedHeapExt(name)) return 'heapdump';
        if (isGcLogFilename(name)) return 'gclog';
        if (isThreadDumpFilename(name)) return 'threaddump';
        if (_gcByContent && typeof file !== 'string' && _gcByContent.has(file)) return 'gclog';
        if (hasNoExtension(name)) return 'others';
        return 'heapdump';
    }

    /* ── 업로드 목록의 유형 배지 — 진행 목록과 준비 목록이 같은 것을 쓴다(2026-11-26, 종전엔 두 곳에 복붙) ── */
    var _TYPE_BADGE = {
        coredump:   { label: 'CORE',   bg: '#FEF3C7', fg: '#92400E' },
        gclog:      { label: 'GC LOG', bg: '#DCFCE7', fg: '#166534' },
        threaddump: { label: 'THREAD', bg: '#E0F2FE', fg: '#075985' },
        sosreport:  { label: 'SOS',    bg: '#FCE7F3', fg: '#9D174D' },
        exec:       { label: 'EXEC',   bg: '#EDE9FE', fg: '#5B21B6' },
        others:     { label: '?',      bg: '#F3F4F6', fg: '#6B7280' }
    };
    function typeBadgeHtml(type) {
        var b = _TYPE_BADGE[type];
        if (!b) return '';
        return '<span style="display:inline-block;font-size:10px;padding:1px 5px;border-radius:3px;background:' + b.bg + ';color:' + b.fg
            + ';font-weight:700;margin-left:4px;vertical-align:middle">' + b.label + '</span>';
    }

    /* ── 확장자 경고 모달 ── */
    function showExtWarning(filename, ext) {
        var overlay = document.getElementById('extWarningOverlay');
        if (overlay) overlay.remove();
        overlay = document.createElement('div');
        overlay.id = 'extWarningOverlay';
        overlay.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        overlay.innerHTML =
            '<div style="background:#fff;border-radius:12px;padding:28px 32px;max-width:440px;width:90%;box-shadow:0 8px 32px rgba(0,0,0,.2)">'
            + '<div style="display:flex;align-items:center;gap:12px;margin-bottom:16px">'
            + '<div style="width:40px;height:40px;border-radius:50%;background:#FEE2E2;display:flex;align-items:center;justify-content:center;font-size:20px;flex-shrink:0">&#9888;</div>'
            + '<h3 style="font-size:16px;font-weight:700;color:#1F2937;margin:0">Unsupported File Type</h3>'
            + '</div>'
            + '<p style="font-size:13px;color:#374151;margin-bottom:12px">Selected file: <strong>' + escapeHtml(filename) + '</strong></p>'
            + '<p style="font-size:13px;color:#DC2626;margin-bottom:16px">Extension <strong>.' + escapeHtml(ext) + '</strong> is not supported for heap dump analysis.</p>'
            + '<div style="background:#F9FAFB;border-radius:8px;padding:12px 16px;margin-bottom:20px">'
            + '<div style="font-size:11px;font-weight:700;color:#6B7280;text-transform:uppercase;margin-bottom:6px">Supported Formats</div>'
            + '<div style="display:flex;gap:8px">'
            + '<span style="padding:4px 10px;background:#DBEAFE;color:#1D4ED8;border-radius:4px;font-size:12px;font-weight:600">.hprof</span>'
            + '<span style="padding:4px 10px;background:#DBEAFE;color:#1D4ED8;border-radius:4px;font-size:12px;font-weight:600">.bin</span>'
            + '<span style="padding:4px 10px;background:#DBEAFE;color:#1D4ED8;border-radius:4px;font-size:12px;font-weight:600">.dump</span>'
            + '<span style="padding:4px 10px;background:#D1FAE5;color:#065F46;border-radius:4px;font-size:12px;font-weight:600">.gz</span>'
            + '</div></div>'
            + '<button onclick="this.closest(\'#extWarningOverlay\').remove()" style="width:100%;padding:10px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">OK</button>'
            + '</div>';
        document.body.appendChild(overlay);
        overlay.addEventListener('click', function(e) { if (e.target === overlay) overlay.remove(); });
    }

    /* ── 큐 진입 ── */
    function enqueueFiles(files) {
        if (_uploading) { toast('업로드가 진행 중입니다. 완료 후 다시 시도해주세요.', 'error'); return; }
        var list = Array.prototype.slice.call(files || []);
        sniffGcLogs(list).then(function () { enqueueResolved(list); });
    }

    function enqueueResolved(files) {
        var valid = [], rejected = [], oversized = [];
        var heapExts = ['.hprof', '.bin', '.dump', '.hprof.gz', '.bin.gz', '.dump.gz'];
        for (var i = 0; i < files.length; i++) {
            var ftype = resolveFileType(files[i]);
            var lower = files[i].name.toLowerCase();
            var extOk;
            if (ftype === 'sosreport') {
                extOk = true; // 서버가 아카이브 안을 보고 sosreport 인지 판정한다
            } else if (ftype === 'coredump' || ftype === 'gclog' || ftype === 'threaddump') {
                extOk = true; // 코어 덤프·GC 로그·스레드 덤프는 확장자가 제각각(core.1234, gc.log.3, jstack.out) — 서버가 형식을 다시 검사한다
            } else {
                extOk = global.ALLOW_ALL_EXT || heapExts.some(function(ext) { return lower.endsWith(ext); });
            }
            if (!extOk) rejected.push(files[i].name);
            else if (files[i].size > global.MAX_UPLOAD_BYTES) oversized.push(files[i].name);
            else valid.push(files[i]);
        }
        if (rejected.length > 0 || oversized.length > 0) {
            showFileFilterModal(rejected, oversized, valid, function(proceed) {
                if (proceed && valid.length > 0) continueEnqueue(valid);
            });
            return;
        }
        if (valid.length === 0) return;
        continueEnqueue(valid);
    }

    function showFileFilterModal(rejected, oversized, valid, callback) {
        var ov = document.createElement('div'); ov.id = 'fileFilterOv';
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        var html = '<div style="background:#fff;border-radius:12px;padding:24px;max-width:460px;width:90%;max-height:80vh;overflow-y:auto">'
            + '<div style="display:flex;align-items:center;gap:12px;margin-bottom:16px">'
            + '<div style="width:40px;height:40px;border-radius:50%;background:#FEF3C7;display:flex;align-items:center;justify-content:center;flex-shrink:0">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#F59E0B" stroke-width="2" style="width:22px;height:22px"><path d="M10.29 3.86L1.82 18a2 2 0 001.71 3h16.94a2 2 0 001.71-3L13.71 3.86a2 2 0 00-3.42 0z"/><line x1="12" y1="9" x2="12" y2="13"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg></div>'
            + '<h3 style="font-size:16px;font-weight:700;color:#1F2937;margin:0">파일 검증 결과</h3></div>';
        if (rejected.length > 0) {
            html += '<div style="margin-bottom:12px"><div style="font-size:12px;font-weight:700;color:#DC2626;margin-bottom:6px">지원되지 않는 형식 (' + rejected.length + '개)</div>';
            rejected.forEach(function(n) {
                html += '<div style="font-size:12px;color:#6B7280;padding:3px 0;display:flex;align-items:center;gap:6px">'
                    + '<span style="color:#DC2626">✕</span> ' + escapeHtml(n) + '</div>';
            });
            html += '</div>';
        }
        if (oversized.length > 0) {
            html += '<div style="margin-bottom:12px"><div style="font-size:12px;font-weight:700;color:#F59E0B;margin-bottom:6px">용량 초과 — ' + global.MAX_UPLOAD_GB + ' GB 제한 (' + oversized.length + '개)</div>';
            oversized.forEach(function(n) {
                html += '<div style="font-size:12px;color:#6B7280;padding:3px 0;display:flex;align-items:center;gap:6px">'
                    + '<span style="color:#F59E0B">✕</span> ' + escapeHtml(n) + '</div>';
            });
            html += '</div>';
        }
        if (valid.length > 0) {
            html += '<div style="margin-bottom:16px"><div style="font-size:12px;font-weight:700;color:#059669;margin-bottom:6px">업로드 가능 (' + valid.length + '개)</div>';
            valid.forEach(function(f) {
                html += '<div style="font-size:12px;color:#6B7280;padding:3px 0;display:flex;align-items:center;gap:6px">'
                    + '<span style="color:#059669">✓</span> ' + escapeHtml(f.name) + ' <span style="color:#9CA3AF">(' + fmtB(f.size) + ')</span></div>';
            });
            html += '</div>';
            html += '<div style="display:flex;gap:8px">'
                + '<button id="ffCancel" style="flex:1;padding:10px;background:#F3F4F6;color:#374151;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">취소</button>'
                + '<button id="ffProceed" style="flex:1;padding:10px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">' + valid.length + '개 파일 업로드</button>'
                + '</div>';
        } else {
            html += '<div style="font-size:13px;color:#6B7280;margin-bottom:16px">업로드 가능한 파일이 없습니다.</div>'
                + '<button id="ffCancel" style="width:100%;padding:10px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">확인</button>';
        }
        html += '</div>';
        ov.innerHTML = html;
        document.body.appendChild(ov);
        ov.querySelector('#ffCancel').onclick = function() { ov.remove(); callback(false); };
        var proceed = ov.querySelector('#ffProceed');
        if (proceed) proceed.onclick = function() { ov.remove(); callback(true); };
    }

    function continueEnqueue(valid) {
        // ⚠ 잘라내기를 토스트로 알리고 넘어가지 말 것 — 어떤 파일이 빠졌는지 모른 채 진행된다.
        if (valid.length > _MAX_QUEUE) {
            showQueueOverflowModal(valid, function(proceed) {
                if (!proceed) { _uploadQueue = []; setUploadZoneDisabled(false); return; }
                continueEnqueue(valid.slice(0, _MAX_QUEUE));
            });
            return;
        }
        _uploadQueue = valid.map(function(f) { return { file: f, uploadName: f.name, status: 'pending', fileType: resolveFileType(f) }; });
        fetch('/api/disk/check').then(function(r) { return r.json(); }).then(function(d) {
            var totalSize = valid.reduce(function(s, f) { return s + f.size; }, 0);
            if (d.usableSpaceBytes != null && totalSize > d.usableSpaceBytes) {
                showDiskFullModal(d, { name: valid.length + '개 파일', size: totalSize }); return;
            }
            startDuplicateChecks(0);
        }).catch(function() { startDuplicateChecks(0); });
    }

    function startDuplicateChecks(idx) {
        if (idx >= _uploadQueue.length) { showStagedModal(); return; }
        var item = _uploadQueue[idx];
        // 힙 중복 검사는 힙덤프 저장소 기준 — 코어·GC 로그·스레드 덤프는 저장소가 달라 검사하지 않는다(서버가 같은 이름을 409 로 거부)
        if (item.fileType === 'sosreport') { startDuplicateChecks(idx + 1); return; }   // 저장소가 다르다 — 같은 이름은 서버가 409 로 거부
        if (item.status === 'skipped' || item.fileType === 'coredump' || item.fileType === 'gclog' || item.fileType === 'threaddump') { startDuplicateChecks(idx + 1); return; }
        computePartialHash(item.file).then(function(hash) {
            item._hash = hash;
            fetch('/api/upload/check', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ filename: item.uploadName, fileSize: item.file.size, partialHash: hash })
            }).then(function(r) { return r.json(); }).then(function(res) {
                if (res.status === 'DUPLICATE_CONTENT') {
                    showQueueDupContentModal(idx, res.existingFilename, function() { startDuplicateChecks(idx + 1); });
                } else if (res.status === 'DUPLICATE_NAME') {
                    showQueueDupNameBlockedModal(idx, res.existingFilename, function() { startDuplicateChecks(idx + 1); });
                } else {
                    startDuplicateChecks(idx + 1);
                }
            }).catch(function() { startDuplicateChecks(idx + 1); });
        }).catch(function() { startDuplicateChecks(idx + 1); });
    }

    function showQueueDupContentModal(idx, existingName, onDone) {
        var item = _uploadQueue[idx];
        var ov = document.createElement('div'); ov.id = 'dupOv';
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:24px;max-width:420px;width:90%">'
            + '<div style="display:flex;align-items:center;gap:12px;margin-bottom:16px">'
            + '<div style="width:40px;height:40px;border-radius:50%;background:#DBEAFE;display:flex;align-items:center;justify-content:center;flex-shrink:0">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#2563EB" stroke-width="2" style="width:22px;height:22px"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg></div>'
            + '<h3 style="font-size:16px;font-weight:700;color:#1F2937;margin:0">중복 파일 감지 (' + (idx + 1) + '/' + _uploadQueue.length + ')</h3></div>'
            + '<p style="font-size:13px;color:#374151;margin-bottom:8px">업로드 파일: <strong>' + escapeHtml(item.file.name) + '</strong></p>'
            + '<p style="font-size:13px;color:#374151;margin-bottom:16px">이미 존재하는 <strong>\'' + escapeHtml(existingName) + '\'</strong>과 동일한 내용입니다.</p>'
            + '<div style="display:flex;gap:8px">'
            + '<button id="dupSkip" style="flex:1;padding:10px;background:#F3F4F6;color:#374151;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">건너뛰기</button>'
            + '<button id="dupProceed" style="flex:1;padding:10px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">업로드</button>'
            + '</div></div>';
        document.body.appendChild(ov);
        ov.querySelector('#dupSkip').onclick = function() { ov.remove(); item.status = 'skipped'; onDone(); };
        // 서버 로그에 '경고를 보고도 업로드' 흔적을 남기도록 기존 파일명을 함께 보낸다(/api/upload dupContentOf)
        ov.querySelector('#dupProceed').onclick = function() { ov.remove(); item._dupContentOf = existingName; onDone(); };
    }

    function showQueueDupNameBlockedModal(idx, existingName, onDone) {
        var item = _uploadQueue[idx];
        item.status = 'skipped';
        var ov = document.createElement('div'); ov.id = 'dupOv';
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:24px;max-width:520px;width:90%">'
            + '<div style="display:flex;align-items:center;gap:12px;margin-bottom:16px">'
            + '<div style="width:40px;height:40px;border-radius:50%;background:#FEE2E2;display:flex;align-items:center;justify-content:center;flex-shrink:0">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#DC2626" stroke-width="2" style="width:22px;height:22px"><circle cx="12" cy="12" r="10"/><line x1="15" y1="9" x2="9" y2="15"/><line x1="9" y1="9" x2="15" y2="15"/></svg></div>'
            + '<h3 style="font-size:16px;font-weight:700;color:#1F2937;margin:0">동일 파일명 — 업로드 차단 (' + (idx + 1) + '/' + _uploadQueue.length + ')</h3></div>'
            + '<p style="font-size:13px;color:#374151;margin-bottom:8px">업로드 파일: <strong>' + escapeHtml(item.file.name) + '</strong></p>'
            + '<p style="font-size:13px;color:#374151;margin-bottom:16px">이미 같은 이름의 파일 <strong>\'' + escapeHtml(existingName) + '\'</strong>이(가) 존재합니다. 업로드 버튼으로는 동일 이름의 파일을 덮어쓰거나 추가할 수 없습니다. 파일명을 변경한 뒤 다시 시도해 주세요.</p>'
            + '<div style="display:flex;justify-content:flex-end">'
            + '<button id="dupBlockedOk" style="padding:10px 20px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">확인</button>'
            + '</div></div>';
        document.body.appendChild(ov);
        ov.querySelector('#dupBlockedOk').onclick = function() { ov.remove(); onDone(); };
    }

    /* ── 진행률 모달 ── */
    function showUploadProgressModal() {
        var existing = document.getElementById('uploadProgressOv');
        if (existing) existing.remove();
        var ov = document.createElement('div'); ov.id = 'uploadProgressOv';
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        var total = _uploadQueue.filter(function(q) { return q.status !== 'skipped'; }).length;
        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:28px;max-width:600px;width:92%;max-height:84vh;overflow-y:auto">'
            + '<div style="display:flex;align-items:center;gap:14px;margin-bottom:20px">'
            + '<div style="width:46px;height:46px;border-radius:50%;background:#DBEAFE;display:flex;align-items:center;justify-content:center;flex-shrink:0">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#2563EB" stroke-width="2" style="width:24px;height:24px"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg></div>'
            + '<div><h3 style="font-size:19px;font-weight:700;color:#1F2937;margin:0">파일 업로드</h3>'
            + '<div id="upModalSub" style="font-size:14px;color:#9CA3AF;margin-top:3px">0 / ' + total + ' 완료</div></div></div>'
            + '<div id="upModalList" style="margin-bottom:20px"></div>'
            + '<div id="upModalCancelWrap" style="text-align:center">'
            + '<button id="upModalCancelBtn" style="padding:10px 24px;background:#F3F4F6;color:#DC2626;border:1px solid #FECACA;border-radius:8px;font-size:15px;font-weight:600;cursor:pointer">업로드 취소</button>'
            + '</div>'
            + '<div id="upModalFooter" style="display:none;text-align:center">'
            + '<button id="upModalDoneBtn" style="padding:12px 28px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:15px;font-weight:600;cursor:pointer">확인</button>'
            + '</div></div>';
        document.body.appendChild(ov);
        ov.querySelector('#upModalCancelBtn').onclick = cancelUploadQueue;
        ov.querySelector('#upModalDoneBtn').onclick = function() {
            ov.remove();
            if (typeof global.onUploadQueueDone === 'function') global.onUploadQueueDone();
            else global.location.reload();
        };
        renderUploadModalList();
    }

    function renderUploadModalList() {
        var list = document.getElementById('upModalList');
        if (!list) return;
        var html = '';
        var _UQ_ICON = {
            uploading: '<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="#2563EB" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="8" y1="13" x2="8" y2="3"/><polyline points="3,8 8,3 13,8"/></svg>',
            done:      '<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16" viewBox="0 0 16 16"><circle cx="8" cy="8" r="7" fill="#10B981"/><polyline points="4.5,8.2 7,10.7 11.5,5.8" fill="none" stroke="#fff" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
            error:     '<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16" viewBox="0 0 16 16"><circle cx="8" cy="8" r="7" fill="#EF4444"/><line x1="5.2" y1="5.2" x2="10.8" y2="10.8" stroke="#fff" stroke-width="1.8" stroke-linecap="round"/><line x1="10.8" y1="5.2" x2="5.2" y2="10.8" stroke="#fff" stroke-width="1.8" stroke-linecap="round"/></svg>',
            cancelled: '<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16" viewBox="0 0 16 16"><circle cx="8" cy="8" r="6.5" fill="none" stroke="#9CA3AF" stroke-width="1.5"/><line x1="4.5" y1="11.5" x2="11.5" y2="4.5" stroke="#9CA3AF" stroke-width="1.5"/></svg>',
            pending:   '<svg xmlns="http://www.w3.org/2000/svg" width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="#F59E0B" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="8" cy="8" r="6.5"/><polyline points="8,4.5 8,8 10.5,9.5"/></svg>'
        };
        _uploadQueue.forEach(function(q, i) {
            if (q.status === 'skipped') return;
            var icon, cls, label;
            if (q.status === 'uploading') {
                icon = _UQ_ICON.uploading; cls = 'uploading';
                if (q._pct) {
                    label = q._pct + '%';
                    if (q._speed > 0) label += ' · ' + fmtSpeed(q._speed);
                } else label = '업로드 중';
            }
            else if (q.status === 'done') { icon = _UQ_ICON.done; cls = 'done'; label = '완료'; }
            else if (q.status === 'error') { icon = _UQ_ICON.error; cls = 'error'; label = q._error ? q._error : '실패'; }
            else if (q.status === 'cancelled') { icon = _UQ_ICON.cancelled; cls = 'skipped'; label = '취소됨'; }
            else { icon = _UQ_ICON.pending; cls = 'pending'; label = '대기'; }
            var typeBadge = typeBadgeHtml(q.fileType);
            html += '<div class="uq-item" id="uqi' + i + '">'
                + '<span class="uq-icon">' + icon + '</span>'
                + '<span class="uq-name" title="' + escapeHtml(q.uploadName) + '">' + escapeHtml(q.uploadName) + typeBadge + ' <span style="color:#9CA3AF;font-size:13px">' + fmtB(q.file.size) + '</span></span>'
                + '<span class="uq-status ' + cls + '">' + escapeHtml(label) + '</span></div>';   // S3-007: 오류 문구에 서버가 되돌린 파일명이 들어 있다
            if (q.status === 'uploading') {
                html += '<div class="uq-bar-bg"><div class="uq-bar" id="uqbar' + i + '" style="width:' + (q._pct || 0) + '%"></div></div>';
            }
        });
        list.innerHTML = html;
        var done = _uploadQueue.filter(function(q) { return q.status === 'done'; }).length;
        var total = _uploadQueue.filter(function(q) { return q.status !== 'skipped'; }).length;
        var sub = document.getElementById('upModalSub');
        if (sub) sub.textContent = done + ' / ' + total + ' 완료';
    }

    function cancelUploadQueue() {
        var pending = _uploadQueue.filter(function(q) { return q.status === 'pending' || q.status === 'uploading'; }).length;
        var ov = document.createElement('div'); ov.id = 'cancelConfirmOv';
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10001;background:rgba(0,0,0,.3);display:flex;align-items:center;justify-content:center';
        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:24px;max-width:380px;width:90%;text-align:center">'
            + '<div style="width:44px;height:44px;background:#FEE2E2;border-radius:50%;display:flex;align-items:center;justify-content:center;margin:0 auto 12px">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#DC2626" stroke-width="2" style="width:22px;height:22px"><circle cx="12" cy="12" r="10"/><line x1="15" y1="9" x2="9" y2="15"/><line x1="9" y1="9" x2="15" y2="15"/></svg></div>'
            + '<div style="font-size:16px;font-weight:700;color:#1F2937;margin-bottom:8px">업로드를 취소하시겠습니까?</div>'
            + '<div style="font-size:13px;color:#6B7280;margin-bottom:16px">현재 진행 중이거나 대기 중인 <b>' + pending + '개</b> 파일의 업로드가 중단됩니다.<br>이미 완료된 파일은 유지됩니다.</div>'
            + '<div style="display:flex;gap:8px">'
            + '<button id="cancelNo" style="flex:1;padding:10px;background:#F3F4F6;color:#374151;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">계속 업로드</button>'
            + '<button id="cancelYes" style="flex:1;padding:10px;background:#DC2626;color:#fff;border:none;border-radius:8px;font-size:13px;font-weight:600;cursor:pointer">취소</button>'
            + '</div></div>';
        document.body.appendChild(ov);
        ov.querySelector('#cancelNo').onclick = function() { ov.remove(); };
        ov.querySelector('#cancelYes').onclick = function() { ov.remove(); doCancelUpload(); };
    }

    function doCancelUpload() {
        _uploadCancelled = true;
        if (_currentXhr) { _currentXhr.abort(); _currentXhr = null; }
        _uploadQueue.forEach(function(q) {
            if (q.status === 'pending') q.status = 'cancelled';
            if (q.status === 'uploading') q.status = 'cancelled';
        });
        _uploading = false;
        global.onbeforeunload = null;
        setUploadZoneDisabled(false);
        renderUploadModalList();
        var cancelWrap = document.getElementById('upModalCancelWrap');
        if (cancelWrap) cancelWrap.style.display = 'none';
        var footer = document.getElementById('upModalFooter');
        if (footer) footer.style.display = 'block';
        var sub = document.getElementById('upModalSub');
        var done = _uploadQueue.filter(function(q) { return q.status === 'done'; }).length;
        var total = _uploadQueue.filter(function(q) { return q.status !== 'skipped'; }).length;
        if (sub) sub.textContent = done + ' / ' + total + ' 완료 — 취소됨';
    }

    /* ── 전송 시작 전 확인 모달 ── */
    function showStagedModal() {
        var pending = _uploadQueue.filter(function(q) { return q.status === 'pending'; });
        if (pending.length === 0) { toast('업로드할 파일이 없습니다.'); return; }

        var totalSize = pending.reduce(function(s, q) { return s + q.file.size; }, 0);

        var existing = document.getElementById('stagedUploadOv');
        if (existing) existing.remove();
        var ov = document.createElement('div'); ov.id = 'stagedUploadOv';
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';

        var listHtml = '';
        pending.forEach(function(q) {
            var typeBadge = typeBadgeHtml(q.fileType);
            listHtml += '<div style="display:flex;align-items:center;gap:8px;padding:7px 0;border-bottom:1px solid #F3F4F6">'
                + '<svg viewBox="0 0 24 24" fill="none" stroke="#9CA3AF" stroke-width="1.5" style="width:16px;height:16px;flex-shrink:0"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>'
                + '<span style="flex:1;font-size:13px;color:#1F2937;overflow:hidden;text-overflow:ellipsis;white-space:nowrap" title="' + escapeHtml(q.uploadName) + '">' + escapeHtml(q.uploadName) + typeBadge + '</span>'
                + '<span style="font-size:12px;color:#9CA3AF;flex-shrink:0">' + fmtB(q.file.size) + '</span>'
                + '</div>';
        });

        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:28px;max-width:520px;width:92%;max-height:84vh;overflow-y:auto">'
            + '<div style="display:flex;align-items:center;gap:14px;margin-bottom:20px">'
            + '<div style="width:46px;height:46px;border-radius:50%;background:#DBEAFE;display:flex;align-items:center;justify-content:center;flex-shrink:0">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#2563EB" stroke-width="2" style="width:24px;height:24px"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg></div>'
            + '<div><h3 style="font-size:18px;font-weight:700;color:#1F2937;margin:0">업로드 준비 완료</h3>'
            + '<div style="font-size:13px;color:#6B7280;margin-top:3px">' + pending.length + '개 파일 · 총 ' + fmtB(totalSize) + '</div></div></div>'
            + '<div style="max-height:280px;overflow-y:auto;margin-bottom:20px">' + listHtml + '</div>'
            + '<div style="display:flex;gap:10px">'
            + '<button id="stagedCancelBtn" style="flex:1;padding:11px;background:#F3F4F6;color:#374151;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">취소</button>'
            + '<button id="stagedStartBtn" style="flex:2;padding:11px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">전송 시작</button>'
            + '</div></div>';

        document.body.appendChild(ov);
        ov.querySelector('#stagedCancelBtn').onclick = function() {
            ov.remove();
            _uploadQueue = [];
            setUploadZoneDisabled(false);
        };
        ov.querySelector('#stagedStartBtn').onclick = function() {
            ov.remove();
            askGcOriginThenStart();
        };
    }

    /** 잘려 나갈 파일을 보여 주고 고르게 한다 — 조용히 버리지 않는다. */
    function showQueueOverflowModal(valid, callback) {
        var keep = valid.slice(0, _MAX_QUEUE), drop = valid.slice(_MAX_QUEUE);
        var ov = document.createElement('div');
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10001;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:26px;max-width:520px;width:92%;max-height:84vh;overflow-y:auto">'
            + '<h3 style="font-size:17px;font-weight:700;color:#1F2937;margin:0 0 10px">한 번에 ' + _MAX_QUEUE + '개까지 올릴 수 있습니다</h3>'
            + '<p style="font-size:13px;color:#6B7280;line-height:1.6;margin:0 0 12px">'
            + valid.length + '개를 골랐습니다. 계속하면 <b>' + drop.length + '개가 빠집니다</b>. '
            + '회전 로그를 이어 붙여 분석하려면 빠진 파일도 함께 올려야 합니다.</p>'
            + '<div style="font-size:12px;color:#B91C1C;background:#FEF2F2;border-radius:8px;padding:10px 12px;margin-bottom:16px;word-break:break-all">'
            + '빠지는 파일: ' + drop.map(function(f) { return escapeHtml(f.name); }).join(', ') + '</div>'
            + '<div style="display:flex;gap:10px">'
            + '<button id="qofCancel" style="flex:1;padding:11px;background:#F3F4F6;color:#374151;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">취소</button>'
            + '<button id="qofGo" style="flex:2;padding:11px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">앞 ' + keep.length + '개만 업로드</button>'
            + '</div></div>';
        document.body.appendChild(ov);
        ov.querySelector('#qofCancel').onclick = function() { ov.remove(); callback(false); };
        ov.querySelector('#qofGo').onclick = function() { ov.remove(); callback(true); };
    }

    // ── GC 로그 출처 입력 (2026-09-21) ────────────────────────
    // ⚠ 묻지 않으면 serverName 이 비어 업로드는 성공하고 분석만 400 NO_HOSTNAME 으로 막힌다(종전 증상).
    // 모달은 이 모듈이 직접 만든다 — .gcl-modal CSS 는 /gc-log 에만 있어 템플릿에 두면 민짜가 된다(함정 17).
    var _gcOrigin = { serverName: '', instanceName: '' };
    var HOST_KEY = 'gcUploadHost';

    function askGcOriginThenStart() {
        var gc = _uploadQueue.filter(function(q) { return q.status === 'pending' && q.fileType === 'gclog'; });
        if (!gc.length) { startQueueUploads(); return; }
        showGcOriginModal(gc, function(origin) {
            if (!origin) { _uploadQueue = []; setUploadZoneDisabled(false); return; }   // 취소 = 업로드 안 함
            _gcOrigin = origin;
            try { localStorage.setItem(HOST_KEY, origin.serverName); }
            catch (e) { if (global.Common) global.Common.logIgnored('[UploadQueue] 호스트네임 기억', e); }
            startQueueUploads();
        });
    }

    function showGcOriginModal(gcItems, callback) {
        var prev = '';
        try { prev = localStorage.getItem(HOST_KEY) || ''; }
        catch (e) { if (global.Common) global.Common.logIgnored('[UploadQueue] 호스트네임 복원', e); }

        var ov = document.createElement('div');
        ov.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10001;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        var inputCss = 'width:100%;box-sizing:border-box;padding:9px 11px;border:1px solid #D1D5DB;border-radius:7px;font-size:13px;font-family:inherit';
        ov.innerHTML = '<div style="background:#fff;border-radius:12px;padding:26px;max-width:480px;width:92%;max-height:84vh;overflow-y:auto">'
            + '<h3 style="font-size:17px;font-weight:700;color:#1F2937;margin:0 0 4px">GC 로그 출처 입력</h3>'
            + '<div style="font-size:13px;color:#6B7280;margin-bottom:14px">이번에 올리는 GC 로그 ' + gcItems.length + '개에 함께 적용됩니다.</div>'
            + '<div style="font-size:12px;color:#4B5563;background:#F9FAFB;border-radius:8px;padding:9px 11px;margin-bottom:16px;word-break:break-all">'
            + gcItems.map(function(q) { return escapeHtml(q.uploadName); }).join(', ') + '</div>'
            + '<label style="display:block;font-size:12px;font-weight:600;color:#374151;margin-bottom:5px">호스트네임 <span style="color:#DC2626">*</span></label>'
            + '<input id="gcoHost" type="text" maxlength="100" autocomplete="off" placeholder="was01" value="' + escapeHtml(prev) + '" style="' + inputCss + '">'
            + '<label style="display:block;font-size:12px;font-weight:600;color:#374151;margin:14px 0 5px">인스턴스명 <span style="color:#9CA3AF;font-weight:400">(선택)</span></label>'
            + '<input id="gcoInst" type="text" maxlength="100" autocomplete="off" placeholder="container1" style="' + inputCss + '">'
            + '<p style="font-size:11.5px;color:#6B7280;line-height:1.6;margin:14px 0 18px">'
            + '분석명은 <b>호스트네임_인스턴스명_일자</b> 가 되고, 호스트네임은 덤프 자동 매칭과 연속 로그 판정의 근거로 쓰입니다.</p>'
            + '<div style="display:flex;gap:10px">'
            + '<button id="gcoCancel" style="flex:1;padding:11px;background:#F3F4F6;color:#374151;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">취소</button>'
            + '<button id="gcoGo" style="flex:2;padding:11px;background:#2563EB;color:#fff;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">업로드 시작</button>'
            + '</div></div>';
        document.body.appendChild(ov);

        var host = ov.querySelector('#gcoHost'), inst = ov.querySelector('#gcoInst'), go = ov.querySelector('#gcoGo');
        function sync() {
            var ok = host.value.trim().length > 0;
            go.disabled = !ok;
            go.style.opacity = ok ? '1' : '.5';
            go.style.cursor = ok ? 'pointer' : 'not-allowed';
        }
        function close(result) {
            document.removeEventListener('keydown', onKey, true);
            ov.remove();
            callback(result);
        }
        function onKey(e) {
            if (e.key === 'Escape') { e.preventDefault(); close(null); return; }
            if (e.key === 'Enter' && !go.disabled) { e.preventDefault(); submit(); }
        }
        function submit() {
            close({ serverName: host.value.trim(), instanceName: inst.value.trim() });
        }
        host.addEventListener('input', sync);
        ov.querySelector('#gcoCancel').onclick = function() { close(null); };
        go.onclick = submit;
        ov.onclick = function(e) { if (e.target === ov) close(null); };
        document.addEventListener('keydown', onKey, true);
        sync();
        host.focus();
        host.select();
    }

    function startQueueUploads() {
        var pending = _uploadQueue.filter(function(q) { return q.status === 'pending'; });
        if (pending.length === 0) { toast('업로드할 파일이 없습니다.'); return; }
        _uploading = true;
        _uploadCancelled = false;
        _currentXhr = null;
        global.onbeforeunload = function(e) { e.preventDefault(); e.returnValue = ''; return ''; };
        setUploadZoneDisabled(true);
        showUploadProgressModal();
        processNextInQueue(0);
    }

    function processNextInQueue(idx) {
        if (_uploadCancelled) return;
        while (idx < _uploadQueue.length && _uploadQueue[idx].status !== 'pending') idx++;
        if (idx >= _uploadQueue.length) {
            _uploading = false;
            global.onbeforeunload = null;
            _currentXhr = null;
            renderUploadModalList();
            var cancelWrap = document.getElementById('upModalCancelWrap');
            if (cancelWrap) cancelWrap.style.display = 'none';
            var footer = document.getElementById('upModalFooter');
            if (footer) footer.style.display = 'block';
            var sub = document.getElementById('upModalSub');
            var done = _uploadQueue.filter(function(q) { return q.status === 'done'; }).length;
            var total = _uploadQueue.filter(function(q) { return q.status !== 'skipped'; }).length;
            if (sub) sub.textContent = done + ' / ' + total + ' 완료 — 업로드 종료';
            setUploadZoneDisabled(false);
            maybeAutoGroupGcLogs(sub);
            return;
        }
        var item = _uploadQueue[idx];
        item.status = 'uploading'; item._pct = 0;
        item._lastTs = Date.now(); item._lastLoaded = 0; item._speed = 0;
        renderUploadModalList();

        var xhr = new XMLHttpRequest();
        _currentXhr = xhr;
        xhr.upload.addEventListener('progress', function(e) {
            if (e.lengthComputable) {
                item._pct = Math.round(e.loaded / e.total * 100);
                var now = Date.now();
                var dt = (now - item._lastTs) / 1000;
                if (dt >= 0.25) {
                    var instSpeed = (e.loaded - item._lastLoaded) / dt;
                    item._speed = item._speed > 0 ? (item._speed * 0.7 + instSpeed * 0.3) : instSpeed;
                    item._lastTs = now;
                    item._lastLoaded = e.loaded;
                }
                var bar = document.getElementById('uqbar' + idx);
                var statusEl = document.getElementById('uqi' + idx);
                if (bar) bar.style.width = item._pct + '%';
                if (statusEl) {
                    var st = statusEl.querySelector('.uq-status');
                    if (st) {
                        var speedStr = item._speed > 0 ? ' · ' + fmtSpeed(item._speed) : '';
                        st.textContent = item._pct + '% (' + fmtB(e.loaded) + '/' + fmtB(e.total) + speedStr + ')';
                    }
                }
            }
        });
        xhr.addEventListener('load', function() {
            var ok = xhr.status >= 200 && xhr.status < 300;
            if (ok) {
                item.status = 'done';
            } else {
                item.status = 'error';
                try {
                    var j = JSON.parse(xhr.responseText);
                    // 힙·코어 업로드는 {message}, GC 로그 업로드는 {error} 로 사유를 준다
                    if (j && (j.message || j.error)) item._error = j.message || j.error;
                } catch (e) { item._error = '서버 오류 (HTTP ' + xhr.status + ')'; }
            }
            renderUploadModalList();
            processNextInQueue(idx + 1);
        });
        xhr.addEventListener('error', function() {
            item.status = 'error';
            item._error = '네트워크 오류';
            renderUploadModalList();
            processNextInQueue(idx + 1);
        });
        if (item.fileType === 'coredump') {
            xhr.open('POST', '/api/core-dump/upload');
            var fd = new FormData();
            fd.append('coreFile', item.file, item.uploadName);
            xhr.send(fd);
        } else if (item.fileType === 'gclog') {
            xhr.open('POST', '/api/gc-log/upload');
            var fdg = new FormData();
            fdg.append('gcLogFile', item.file, item.uploadName);
            // 호스트네임이 없으면 나중에 분석을 누를 때 400 NO_HOSTNAME 으로 막힌다 — 업로드 전에 받아 둔다.
            if (_gcOrigin.serverName) fdg.append('serverName', _gcOrigin.serverName);
            if (_gcOrigin.instanceName) fdg.append('instanceName', _gcOrigin.instanceName);
            xhr.send(fdg);
        } else if (item.fileType === 'threaddump') {
            // 서버가 파일 전체를 훑어 스레드 덤프인지 다시 확인한다 — 아니면 400 NOT_THREAD_DUMP
            xhr.open('POST', '/api/thread-dump/upload');
            var fdt = new FormData();
            fdt.append('threadDumpFile', item.file, item.uploadName);
            xhr.send(fdt);
        } else if (item.fileType === 'sosreport') {
            xhr.open('POST', '/api/sosreport/upload');
            var fds = new FormData();
            fds.append('sosReportFile', item.file, item.uploadName);
            xhr.send(fds);
        } else {
            xhr.open('POST', '/api/upload');
            var fd = new FormData();
            fd.append('file', item.file, item.uploadName);
            if (item._dupContentOf) fd.append('dupContentOf', item._dupContentOf);
            xhr.send(fd);
        }
    }

    /**
     * 큐가 끝난 뒤 — GC 로그를 2개 이상 올렸으면 <b>연속 회전본인지 서버가 판정해 묶는다</b>(2026-09-21).
     *
     * <p>⚠ 분석은 시작하지 않는다. 사용자가 /gc-log 목록에서 묶음을 확인한 뒤 '분석'을 누른다.
     * 이 호출을 모듈에 두면 대시보드와 Files 가 코드 중복 없이 같은 동작을 얻는다.
     */
    function maybeAutoGroupGcLogs(sub) {
        var names = _uploadQueue.filter(function(q) { return q.status === 'done' && q.fileType === 'gclog'; })
                                .map(function(q) { return q.uploadName; });
        _gcOrigin = { serverName: '', instanceName: '' };   // 다음 업로드로 새지 않게 비운다
        if (names.length < 2 || !global.Common || !global.Common.fetchJSON) return;
        var base = sub ? sub.textContent : '';
        if (sub) sub.textContent = '연속 로그 확인 중…';
        global.Common.fetchJSON('/api/gc-log/group/auto', {
            method: 'POST', body: JSON.stringify({ filenames: names })
        }).then(function(d) {
            var n = (d && d.groups) ? d.groups.length : 0;
            if (sub) sub.textContent = base + (n ? ' · ' + n + '개 묶음으로 이어 붙임' : '');
            toast(n ? 'GC 로그 ' + names.length + '개를 ' + n + '개 묶음으로 이어 붙였습니다. 목록에서 분석을 시작하세요.'
                    : 'GC 로그 ' + names.length + '개를 올렸습니다. 연속 로그로 보이지 않아 따로 두었습니다.',
                  n ? 'success' : 'info');
        }).catch(function(e) {
            if (global.Common.logError) global.Common.logError('[UploadQueue] 연속 로그 자동 판정', e);
            if (sub) sub.textContent = base;
            toast('연속 로그 자동 묶기에 실패했습니다 — GC 로그 목록에서 직접 묶을 수 있습니다.', 'error');
        });
    }

    function setUploadZoneDisabled(disabled, filename) {
        var zone = document.getElementById('uploadZone');
        var btn = zone ? zone.querySelector('.upload-zone-btn') : null;
        var icon = zone ? zone.querySelector('.upload-icon') : null;
        var title = zone ? zone.querySelector('.upload-zone-title') : null;
        var sub = zone ? zone.querySelector('.upload-zone-sub') : null;
        if (disabled) {
            if (icon) icon.style.display = 'none';
            if (title) { title.textContent = filename || 'Uploading…'; title.style.display = ''; title.style.fontSize = '12px'; title.style.color = '#2563EB'; title.style.wordBreak = 'break-all'; }
            if (sub) sub.style.display = 'none';
            if (zone) zone.style.borderColor = '#D1D5DB';
            if (btn) { btn.classList.add('uploading'); btn.disabled = true; }
        } else {
            if (icon) icon.style.display = '';
            if (title) { title.textContent = 'Drop file here'; title.style.fontSize = ''; title.style.color = ''; title.style.wordBreak = ''; }
            if (sub) sub.style.display = '';
            if (zone) zone.style.borderColor = '';
            if (btn) { btn.classList.remove('uploading'); btn.disabled = false; }
            var ui = document.getElementById('uploadQueueUI'); if (ui) ui.style.display = 'none';
        }
    }

    function showDiskFullModal(diskInfo, file) {
        var overlay = document.createElement('div');
        overlay.id = 'diskFullOverlay';
        overlay.style.cssText = 'position:fixed;top:0;left:0;right:0;bottom:0;z-index:10000;background:rgba(0,0,0,.5);display:flex;align-items:center;justify-content:center';
        overlay.innerHTML = '<div style="background:#fff;border-radius:12px;padding:24px;max-width:380px;width:90%;text-align:center">'
            + '<div style="width:48px;height:48px;background:#FEE2E2;border-radius:50%;display:flex;align-items:center;justify-content:center;margin:0 auto 12px">'
            + '<svg viewBox="0 0 24 24" fill="none" stroke="#DC2626" stroke-width="2" style="width:24px;height:24px"><circle cx="12" cy="12" r="10"/><line x1="15" y1="9" x2="9" y2="15"/><line x1="9" y1="9" x2="15" y2="15"/></svg>'
            + '</div>'
            + '<div style="font-size:16px;font-weight:700;color:#DC2626;margin-bottom:8px">디스크 용량 부족</div>'
            + '<div style="font-size:13px;color:#78716C;margin-bottom:6px">'
            + '파일 크기: <b style="color:#1D4ED8">' + fmtB(file.size) + '</b>'
            + ' &nbsp;/ 디스크 여유: <b style="color:#DC2626">' + diskInfo.usableSpace + '</b>'
            + '</div>'
            + '<div style="font-size:13px;color:#92400E;margin-bottom:16px">'
            + '업로드할 파일의 용량이 디스크 여유 공간보다 큽니다.<br>불필요한 파일을 삭제한 후 다시 시도해 주세요.'
            + '</div>'
            + '<button onclick="document.getElementById(\'diskFullOverlay\').remove()" style="width:100%;padding:10px;background:#DC2626;color:#fff;border:none;border-radius:8px;font-size:14px;font-weight:600;cursor:pointer">확인</button>'
            + '</div>';
        document.body.appendChild(overlay);
        overlay.addEventListener('click', function(e) { if (e.target === overlay) overlay.remove(); });
    }

    /* ── 기본 UploadZone DOM 바인딩 ── */
    function bindZone(zoneId, fileInputId) {
        var zone = document.getElementById(zoneId);
        var input = document.getElementById(fileInputId);
        if (input) {
            input.addEventListener('change', function(e) {
                var files = Array.from(e.target.files);
                if (files.length > 0) enqueueFiles(files);
                input.value = '';
            });
        }
        if (zone) {
            zone.addEventListener('dragover', function(e) { e.preventDefault(); zone.style.borderColor = '#2563EB'; });
            zone.addEventListener('dragleave', function() { zone.style.borderColor = '#93C5FD'; });
            zone.addEventListener('drop', function(e) {
                e.preventDefault(); zone.style.borderColor = '#93C5FD';
                var files = Array.from(e.dataTransfer.files);
                if (files.length > 0) enqueueFiles(files);
            });
        }
    }

    function init() {
        bindZone('uploadZone', 'fileInput');
        // 업로드 중 이탈 경고(onbeforeunload)를 배너에 알린다 — 경고 팝업을 '취소'로 닫았을 때
        // 페이지 로딩 스피너가 무한 회전하지 않도록 (banner.html registerUnloadGuard 참조).
        if (typeof global.registerUnloadGuard === 'function') {
            global.registerUnloadGuard(function() { return _uploading; });
        }
        // 세션 유휴 타이머에 "작업 진행 중"을 알린다. ⚠ 업로드 XHR 은 요청 진입 시 1회만
        // LAST_ACCESS_TIME 을 갱신하므로, 이걸 등록하지 않으면 1시간 넘는 업로드가 도중에 401 로 죽는다
        // (SessionTimeout 이 5분 주기로 /api/session/keepalive 를 대신 쳐준다).
        if (global.SessionTimeout) {
            global.SessionTimeout.registerActivityGuard(function() { return _uploading; });
        }
    }

    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
    else init();

    /* ── 외부에 공개되는 API ── */
    global.UploadQueue = {
        enqueueFiles: enqueueFiles,
        bindZone: bindZone,
        /** 전송 진행 중 여부 — 대시보드 부분 갱신(live-refresh.js)이 업로드 중엔 틱을 건너뛰는 데 쓴다. */
        isUploading: function() { return !!_uploading; },
        /** 테스트·진단용 — 파일 하나의 업로드 분류를 돌려준다(내용 판별 포함). */
        detectFileType: function(file) { return sniffGcLogs([file]).then(function () { return resolveFileType(file); }); },
        looksLikeGcLogText: looksLikeGcLogText,
        looksLikeThreadDumpText: looksLikeThreadDumpText,
        isThreadDumpFilename: isThreadDumpFilename,
        isSosReportFilename: isSosReportFilename,
        setUploadMode: function(mode) { _uploadMode = mode; },
        getLastQueueTypes: function() {
            return _uploadQueue.map(function(item) {
                return { fileType: item.fileType, status: item.status, filename: item.uploadName };
            });
        },
        toast: toast,
        fmtB: fmtB,
        fmtSpeed: fmtSpeed,
        escapeHtml: escapeHtml
    };
    /* 기존 인라인 코드 호환 — saveSetting 등에서 toast() 글로벌 호출 사용 */
    global.toast = toast;
    global.fmtB = fmtB;
    global.fmtSpeed = fmtSpeed;
    global.escapeHtml = escapeHtml;
    global.enqueueFiles = enqueueFiles;
})(window);
