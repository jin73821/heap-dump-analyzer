// ── 삼킨 예외 기록 (2026-09-09 정적분석 04.02 조치) ────
//    common.js 는 banner.html 이 이 파일보다 먼저 싣는다. 없으면 조용히 no-op.
function _azIgnored(where, e) { if (window.Common) window.Common.logIgnored('[Analyze] ' + where, e); }
function _azFailed(where, e)  { if (window.Common) window.Common.logError('[Analyze] ' + where, e); }

// ── 사이드바 nav-item 위임 핸들러 ──────────────────────
// 인라인 onclick 대신 data-panel/data-action 속성 + 위임 리스너 사용.
// 원본 + 배너 클론 양쪽 모두 단일 핸들러로 처리, 부모 페이지 이탈 가능성 차단.
document.addEventListener('click', function(e) {
    var btn = e.target.closest('.nav-item[data-panel], .nav-item[data-action]');
    if (!btn) return;
    e.preventDefault();
    e.stopPropagation();
    var panel = btn.getAttribute('data-panel');
    var action = btn.getAttribute('data-action');
    var extra = btn.getAttribute('data-extra');
    try {
        if (panel) showPanel(panel, btn);
        if (extra && typeof window[extra] === 'function') window[extra]();
        if (action && typeof window[action] === 'function') window[action]();
    } catch (err) {
        console.error('[nav-item handler]', err);
    }
    return false;
}, false);

// ── 배너 Analysis 탭 등록 ──────────────────────────────
(function() {
    var sidebar = document.getElementById('mobileSidebar');
    if (sidebar && typeof registerBannerAnalysisTab === 'function') {
        // 사이드바 내용 전체를 배너 Analysis 탭에 복제
        var wrapper = document.createElement('div');
        wrapper.style.cssText = 'padding:8px 12px;display:flex;flex-direction:column;gap:4px;overflow-y:auto;flex:1';
        // 각 sidebar-section을 복제 (위임 핸들러가 클론 버튼도 자동 처리)
        var sections = sidebar.querySelectorAll('.sidebar-section');
        sections.forEach(function(sec) {
            var clone = sec.cloneNode(true);
            wrapper.appendChild(clone);
        });
        registerBannerAnalysisTab(wrapper);
    }
})();

// ── PDF Report panel lazy-load ────────────────────────
// 첫 진입 시 미리보기 모드('pdf' | 'html')를 결정해 iframe src 설정:
//   모바일(≤900px)                    → 'html' (/print-html — PDF 인라인 미지원 회피)
//   navigator.pdfViewerEnabled=false  → 'html' + 안내 배너 (Chrome "PDF 다운로드" 설정 등.
//                                        PDF 시도 자체를 생략해 의도치 않은 자동 다운로드 방지)
//   구형 브라우저 + mimeTypes에 pdf 無 → 'html' + 안내 배너
//   그 외                             → 'pdf' (/print-pdf?mode=inline) + 4초 사후 감지:
//                                        load 미발생 시 'html' 자동 전환 + 안내 배너
// 토글 버튼으로 PDF↔HTML 수동 전환 가능. 다운로드 버튼 download 속성도 첫 진입 시 설정.
var _pdfPreviewMode = null;   // 'pdf' | 'html'
var _pdfLoadTimer = null;
var _pdfHtmlZoom = 100;       // HTML 미리보기 줌 % (50~200)

// HTML 모드 전용 확대/축소 — same-origin iframe 내부 .report 시트에 CSS zoom 적용
// (transform: scale 과 달리 문서 흐름이 함께 리플로우되어 중앙 정렬·높이가 유지됨)
function applyPdfHtmlZoom() {
    var label = document.getElementById('pdfZoomLabel');
    if (label) label.textContent = _pdfHtmlZoom + '%';
    var iframe = document.getElementById('pdfReportIframe');
    try {
        var rep = iframe && iframe.contentDocument &&
                  iframe.contentDocument.querySelector('.report');
        if (rep) rep.style.zoom = (_pdfHtmlZoom / 100);
    } catch (e) {
        /* iframe 미로드 등 — 다음 load 이벤트에서 재적용된다 */
        _azIgnored('PDF 미리보기 확대 적용 보류(iframe 미로드)', e);
    }
}
function adjustPdfHtmlZoom(delta) {
    _pdfHtmlZoom = Math.min(200, Math.max(50, _pdfHtmlZoom + delta));
    applyPdfHtmlZoom();
}
function resetPdfHtmlZoom() {
    _pdfHtmlZoom = 100;
    applyPdfHtmlZoom();
}

function setPdfPreviewMode(mode, isAutoFallback) {
    var iframe = document.getElementById('pdfReportIframe');
    var toggle = document.getElementById('pdfPreviewToggleBtn');
    var notice = document.getElementById('pdfReportNotice');
    var fb     = document.getElementById('pdfReportFallback');
    var zoom   = document.getElementById('pdfZoomCtrl');
    if (!iframe || typeof FILENAME === 'undefined' || !FILENAME) return;

    if (_pdfLoadTimer) { clearTimeout(_pdfLoadTimer); _pdfLoadTimer = null; }
    _pdfPreviewMode = mode;
    if (fb) fb.style.display = 'none';

    iframe.src = '/analyze/' + encodeURIComponent(FILENAME) +
                 (mode === 'pdf' ? '/print-pdf?mode=inline' : '/print-html');

    if (toggle) {
        toggle.style.display = 'inline-flex';
        toggle.querySelector('span').textContent = (mode === 'pdf' ? 'HTML로 보기' : 'PDF로 보기');
    }
    if (zoom) zoom.style.display = (mode === 'html' ? 'flex' : 'none');   // PDF 모드는 뷰어 자체 줌 사용
    if (notice) notice.style.display = (isAutoFallback ? 'flex' : 'none');

    if (mode === 'pdf') {
        // PDF 인라인은 일부 브라우저에서 load 이벤트가 발생 안 함 → 4초 내 미발생 시 HTML 자동 전환.
        var loaded = false;
        var onLoad = function() { loaded = true; iframe.removeEventListener('load', onLoad); };
        iframe.addEventListener('load', onLoad);
        _pdfLoadTimer = setTimeout(function() {
            _pdfLoadTimer = null;
            if (!loaded && _pdfPreviewMode === 'pdf') setPdfPreviewMode('html', true);
        }, 4000);
    } else {
        // HTML 모드조차 load 미발생하는 극단 케이스 → 기존 텍스트 오버레이 최후 폴백.
        var htmlLoaded = false;
        var onHtmlLoad = function() {
            htmlLoaded = true;
            iframe.removeEventListener('load', onHtmlLoad);
            applyPdfHtmlZoom();   // 재로드 시 현재 줌 배율 재적용
        };
        iframe.addEventListener('load', onHtmlLoad);
        setTimeout(function() { if (!htmlLoaded && fb) fb.style.display = 'flex'; }, 4000);
    }
}

function togglePdfPreview() {
    setPdfPreviewMode(_pdfPreviewMode === 'pdf' ? 'html' : 'pdf', false);
}

function loadPdfReportPanel() {
    var iframe = document.getElementById('pdfReportIframe');
    var btn    = document.getElementById('pdfReportDownloadBtn');
    if (!iframe || typeof FILENAME === 'undefined' || !FILENAME) return;

    if (btn && !btn.getAttribute('download')) {
        var base = FILENAME.replace(/\.(hprof|bin|dump)(\.gz)?$/i, '');
        btn.setAttribute('download', base + '-report.pdf');
    }
    if (iframe.getAttribute('src')) return;   // 이미 로드됨

    var isMobile = window.matchMedia('(max-width: 900px)').matches;
    if (isMobile) {
        setPdfPreviewMode('html', false);       // 현행 유지 (설정 문제 아님 → 배너 없음)
        return;
    }
    // 사전 감지: 브라우저가 PDF 인라인 뷰어를 제공하지 않음 (설정/정책/미내장)
    var viewerOff = (navigator.pdfViewerEnabled === false) ||
                    (navigator.pdfViewerEnabled === undefined &&
                     navigator.mimeTypes && !navigator.mimeTypes['application/pdf']);
    setPdfPreviewMode(viewerOff ? 'html' : 'pdf', viewerOff);
}

// ── Panel Navigation ──────────────────────────────────
/* ── Mobile sidebar toggle ─────────────────────── */
function toggleMobileSidebar() {
    var sb = document.getElementById('mobileSidebar');
    var ov = document.getElementById('sidebarOverlay');
    var opening = !sb.classList.contains('mobile-open');
    sb.classList.toggle('mobile-open');
    ov.classList.toggle('open');
}
function closeMobileSidebar() {
    var sb = document.getElementById('mobileSidebar');
    var ov = document.getElementById('sidebarOverlay');
    if (sb) sb.classList.remove('mobile-open');
    if (ov) ov.classList.remove('open');
    // 배너도 닫기
    if (typeof closeMobileBanner === 'function') closeMobileBanner();
}

var _threadStacksLoaded = false;

function showPanel(name, btn) {
    document.querySelectorAll('.panel').forEach(function(p) { p.classList.remove('active'); });
    document.querySelectorAll('.nav-item').forEach(function(n) { n.classList.remove('active'); });
    var panel = document.getElementById('panel-' + name);
    if (panel) panel.classList.add('active');
    if (btn) btn.classList.add('active');
    closeMobileSidebar();

    if (name === 'thread-stacks' && !_threadStacksLoaded) {
        _threadStacksLoaded = true;
        loadThreadStacks();
    }

    // PDF Report 패널: 첫 진입 시 src 설정 + 다운로드 파일명 갱신
    if (name === 'pdf-report') {
        loadPdfReportPanel();
    }

    // Dominator Tree 패널: 진입 시 인라인 바 차트 렌더 (transition 애니메이션 트리거)
    if (name === 'dominator-tree') {
        renderDomBars();
    }

    // GC 로그 패널: 첫 진입 시 연결된 로그 요약을 1회 조회 (2026-09-14)
    if (name === 'gc-log' && !_gcLogPanelLoaded) {
        _gcLogPanelLoaded = true;
        loadGcLogPanel();
    }

    // iframe lazy-load (Overview, Top Components, Suspects, Dominator Tree Raw)
    var iframeMap = {
        'mat-overview': 'matOverviewIframe',
        'mat-top': 'matTopIframe',
        'mat-suspects': 'matSuspectsIframe',
        'mat-domtree': 'matDomTreeIframe'
    };
    if (iframeMap[name]) {
        var iframe = document.getElementById(iframeMap[name]);
        if (iframe && !iframe.getAttribute('src')) {
            // load 핸들러는 한 번만 등록 — 내부 네비게이션 시마다 자동 재실행됨.
            // 동적 height 조정은 의도적으로 제거: iframe이 콘텐츠 전체 높이로 자라
            // 페이지가 거대 단일 스크롤이 되며 시각적으로 "전체 화면 전환"처럼 보이는 문제 방지.
            // 고정 75vh + iframe 내부 스크롤 사용.
            iframe.addEventListener('load', function() {
                try {
                    var doc = iframe.contentDocument || iframe.contentWindow.document;
                    activateClassLinksInIframe(doc);
                } catch (e) {
                    // 링크 활성화 실패 = iframe 안 클래스명 클릭이 동작하지 않는다. 조용히 넘기면 안 된다.
                    _azFailed('Raw Data iframe 내 클래스 링크 활성화 실패', e);
                }
            });
            iframe.src = iframe.getAttribute('data-src');
        }
    }
}

// ── iframe 내 클래스명 링크 활성화 ──────────────────────
// load 리스너는 호출자(showPanel)가 한 번만 등록하므로, 여기서는 추가 등록하지 않는다.
function activateClassLinksInIframe(doc) {
    // FQCN 패턴: 패키지.클래스명 (최소 2단계 이상)
    var FQCN_RE = /^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)*\.[A-Z][\w$]*$/;
    // data-mat-link: 서버가 mat:// 링크에서 href 를 떼고 남긴 표시(S3-013). javascript:void(0) 은 그 전 응답(1시간 캐시)용.
    var links = doc.querySelectorAll('a[data-mat-link], a[href="javascript:void(0)"]');
    for (var i = 0; i < links.length; i++) {
        var link = links[i];
        if (link._classLinkActivated) continue;
        var text = (link.textContent || '').trim();
        if (!FQCN_RE.test(text)) continue;
        link._classLinkActivated = true;
        link.style.opacity = '1';
        link.style.cursor = 'pointer';
        link.style.color = '#2563eb';
        link.style.textDecoration = 'underline';
        link.title = text + ' 상세 보기';
        link.setAttribute('href', '#');   // 키보드 포커스·Enter 를 되살린다 — 이동은 아래 click 에서 막는다
        (function(className) {
            link.addEventListener('click', function(e) {
                e.preventDefault();
                e.stopPropagation();
                window.parent.showComponentDetail(className);
            });
        })(text);
    }
}

// ── Suspect Toggle ────────────────────────────────────
function toggleSuspect(header) {
    var item = header.parentElement;
    item.classList.toggle('open');
}

// ── Stacktrace Modal ─────────────────────────────────

var _stmJdkCollapsed = false;
var _stmCurrentFrames = [];
var _stmSelectedEl = null;
var _stmLegendActive = null;

function openStacktraceModal(url, title, meta) {
    var modal = document.getElementById('stacktraceModal');
    var titleEl = document.getElementById('stacktraceModalTitle');
    var bodyEl = document.getElementById('stacktraceModalBody');
    if (!modal || !bodyEl) return;

    meta = meta || {};

    // 헤더 업데이트
    titleEl.textContent = title || '스택트레이스';
    var labelEl = document.getElementById('stmSuspectLabel');
    if (labelEl) labelEl.textContent = meta.suspectTitle || '';

    var badge = document.getElementById('stmSeverityBadge');
    if (badge) {
        var sev = meta.severity || '';
        if (sev) {
            var sevLabel = {critical:'위험',high:'높음',medium:'보통',low:'낮음'}[sev] || sev;
            badge.textContent = sevLabel;
            badge.className = 'stm-severity-badge stm-badge-' + sev;
            badge.style.display = '';
        } else {
            badge.style.display = 'none';
        }
    }

    // 툴바 초기화
    var searchEl = document.getElementById('stmSearch');
    if (searchEl) searchEl.value = '';
    _stmJdkCollapsed = false;
    var jdkBtn = document.getElementById('stmJdkToggle');
    if (jdkBtn) jdkBtn.textContent = 'JDK 접기';

    // 범례 숨김 (로딩 중)
    var legend = document.getElementById('stmLegend');
    if (legend) legend.style.display = 'none';

    // 상태바 숨김
    var statusBar = document.getElementById('stmStatusBar');
    if (statusBar) statusBar.style.display = 'none';

    bodyEl.innerHTML = '<div class="stm-empty">로딩 중...</div>';
    _stmCurrentFrames = [];
    _stmSelectedEl = null;
    _stmHideFrameDetail();
    _stmClearLegendFilter();

    modal.classList.add('open');

    fetch(url)
        .then(function(r) {
            if (!r.ok) throw new Error('HTTP ' + r.status);
            return r.text();
        })
        .then(function(html) {
            var frames = _parseMatStacktraceHtml(html);
            if (frames.length > 0) {
                _stmCurrentFrames = frames;
                var container = document.createElement('div');
                container.className = 'stm-frames';
                _renderStacktraceFrames(frames, container, meta.isLocalVars);
                bodyEl.innerHTML = '';
                bodyEl.appendChild(container);

                if (legend) legend.style.display = 'flex';
                _stmUpdateStatus(frames, null);
                if (statusBar) statusBar.style.display = 'flex';
            } else {
                // 폴백: 프레임을 못 뽑았으면 MAT 페이지의 글자만 보여 준다.
                // 보안 조치 S3-013: 종전엔 MAT 원문을 innerHTML 로 넣었다 — MAT 가 이스케이프를 놓치면 이 화면에서 실행된다.
                // DOMParser 문서는 스크립트·이미지를 실행·로드하지 않으므로 여기서 글자만 꺼낸다.
                var wrap = document.createElement('pre');
                wrap.className = 'stm-fallback';
                wrap.style.whiteSpace = 'pre-wrap';
                wrap.textContent = _matHtmlToText(html);
                bodyEl.innerHTML = '';
                bodyEl.appendChild(wrap);
            }
        })
        .catch(function(e) {
            bodyEl.innerHTML = '<div class="stm-empty" style="color:#fca5a5">로드 실패: ' + Common.escHtml(e.message) + '</div>';
        });
}

/** MAT 페이지 HTML → 화면에 보여 줄 글자(스크립트·스타일 제외). 마크업으로 해석하지 않는다(S3-013). */
function _matHtmlToText(html) {
    try {
        var doc = new DOMParser().parseFromString(html || '', 'text/html');
        doc.querySelectorAll('script,style,link,noscript,template').forEach(function(el) { el.remove(); });
        return (doc.body ? doc.body.textContent : '').replace(/\n{3,}/g, '\n\n').trim();
    } catch (e) {
        Common.logIgnored('MAT 스택 폴백 — HTML 해석 실패, 원문 글자로 표시', e);
        return String(html || '');
    }
}

function _parseMatStacktraceHtml(html) {
    if (!html) return [];
    // 테이블 포맷(지역변수 포함 페이지) vs <pre> 포맷(일반 스택트레이스) 자동 감지
    if (html.indexOf('<table') >= 0 && html.indexOf('class="result"') >= 0) {
        return _parseLocalVarsTableHtml(html);
    }
    return _parsePreStacktraceHtml(html);
}

// <pre> 기반 스택트레이스 파싱 (pages/25.html 형식)
function _parsePreStacktraceHtml(html) {
    var frames = [];
    try {
        var parser = new DOMParser();
        var doc = parser.parseFromString(html, 'text/html');
        doc.querySelectorAll('script,style,link').forEach(function(el) { el.remove(); });
        // <pre> 요소에서 직접 추출해 스레드명 정확히 획득
        var preEl = doc.querySelector('pre');
        var text = preEl ? preEl.textContent : (doc.body ? doc.body.textContent : '');
        var lines = text.split('\n');
        var headerPushed = false;
        for (var i = 0; i < lines.length; i++) {
            var line = lines[i].trim();
            if (!line) continue;
            if (line.match(/^\s*at\s+[\w$.]/)) {
                var frameLine = line.replace(/^\s*/, '');
                frames.push({ raw: frameLine, type: _classifyFrame(frameLine), isLocal: false });
            } else if (!headerPushed && frames.length === 0) {
                // 첫 번째 "at " 이전의 비어있지 않은 첫 줄 = 스레드명
                frames.push({ type: 'thread', name: line, isLocal: false });
                headerPushed = true;
            }
        }
    } catch(e) {
        return [];
    }
    return frames;
}

// <table class="result"> 기반 파싱 (pages/26.html 형식 — 지역변수 포함)
function _parseLocalVarsTableHtml(html) {
    var frames = [];
    try {
        var parser = new DOMParser();
        var doc = parser.parseFromString(html, 'text/html');
        doc.querySelectorAll('script,style,link,img').forEach(function(el) { el.remove(); });

        var table = doc.querySelector('table.result');
        if (!table) return [];

        // thead에서 컬럼 인덱스 자동 감지
        var heapColIdx = 4, nameColIdx = 1, stateColIdx = 8, daemonColIdx = 6, loaderColIdx = 5;
        table.querySelectorAll('thead th').forEach(function(th, idx) {
            var txt = th.textContent.trim().toLowerCase();
            if (txt.indexOf('max') >= 0 && txt.indexOf('local') >= 0) heapColIdx = idx;
            else if (txt === 'name') nameColIdx = idx;
            else if (txt === 'state' && txt.indexOf('value') < 0) stateColIdx = idx;
            else if (txt.indexOf('daemon') >= 0) daemonColIdx = idx;
            else if (txt.indexOf('context') >= 0 && txt.indexOf('loader') >= 0) loaderColIdx = idx;
        });

        var isFirstRow = true;
        table.querySelectorAll('tbody tr').forEach(function(tr) {
            var isSelected = tr.classList.contains('selected');
            if (tr.classList.contains('totals')) return;

            var tds = tr.querySelectorAll('td');
            if (!tds.length) return;

            var col0 = tds[0];
            // td 전체 텍스트 (entity 디코딩 포함) — "Java Local" 감지용
            var fullTdText = col0.textContent.trim();
            // 첫 번째 <a> 링크 텍스트 — 스택 프레임 텍스트가 더 정확
            var firstLink = col0.querySelector('a');
            var linkText = firstLink ? firstLink.textContent.trim() : '';
            // 링크 텍스트 우선, 없으면 td 전체 텍스트 사용
            var col0Text = (linkText || fullTdText)
                .replace(/\s*[»\xBB]\s*$/, '')  // trailing »
                .replace(/\s{2,}/g, ' ').trim();

            function cell(idx) { return tds[idx] ? tds[idx].textContent.trim() : ''; }

            // 첫 번째 selected 행 = 스레드 헤더 (at 으로 시작하지 않음)
            if (isFirstRow && isSelected && !col0Text.match(/^at\s+/)) {
                isFirstRow = false;
                frames.push({
                    type: 'thread',
                    name: cell(nameColIdx),
                    state: cell(stateColIdx),
                    isDaemon: cell(daemonColIdx),
                    contextLoader: cell(loaderColIdx),
                    isLocal: false
                });
                return;
            }
            isFirstRow = false;

            // 스택 프레임: "at " 로 시작
            if (col0Text.match(/^at\s+[\w$.]/)) {
                var localHeapStr = cell(heapColIdx);
                var localHeap = localHeapStr ? (parseInt(localHeapStr.replace(/[,\s]/g, '')) || 0) : 0;
                frames.push({
                    raw: col0Text,
                    type: _classifyFrame(col0Text),
                    isLocal: false,
                    localHeap: localHeap,
                    localHeapStr: localHeapStr,
                    isSignificant: isSelected
                });
                return;
            }

            // 지역 변수 행: td 전체 텍스트에 "<Java Local>" 포함 (DOMParser가 entity 디코딩)
            // 또는 "|+" 계열 접두사 (MAT 트리 들여쓰기)
            if (fullTdText.indexOf('Java Local') >= 0 || fullTdText.match(/^\|[+|]/)) {
                // 표시용 raw: "<Java Local> ..." 형태로 정리
                var localRaw = fullTdText
                    .replace(/^[|+\s]+/, '')  // "|+", "|\", leading whitespace 제거
                    .replace(/\s*[»\xBB]\s*$/, '')
                    .replace(/\s{2,}/g, ' ').trim();
                frames.push({
                    raw: localRaw,
                    type: 'local',
                    isLocal: true,
                    isSignificant: isSelected
                });
            }
        });
    } catch(e) {
        return [];
    }
    return frames;
}

// 바이트 수 → 사람이 읽기 쉬운 포맷
function _fmtHeapBytes(bytes) {
    if (!bytes || bytes <= 0) return '';
    if (bytes >= 1073741824) return (bytes / 1073741824).toFixed(1) + ' GB';
    if (bytes >= 1048576)    return (bytes / 1048576).toFixed(1) + ' MB';
    if (bytes >= 1024)       return (bytes / 1024).toFixed(1) + ' KB';
    return bytes + ' B';
}

function _classifyFrame(frameLine) {
    if (frameLine.indexOf('OutOfMemoryError') >= 0 || frameLine.indexOf('NullPointerException') >= 0) return 'oom';
    // 패키지 추출 (at pkg.Class... 에서 pkg 부분)
    var m = frameLine.match(/^at\s+([\w$.]+)\./);
    if (!m) return 'user';
    var pkg = m[1].toLowerCase();
    if (pkg.match(/^(java\.|javax\.|jdk\.|sun\.|com\.sun\.|java\.lang\.|java\.util\.|java\.io\.|java\.net\.|java\.nio\.)/)) return 'jdk';
    if (pkg.match(/^(org\.springframework\.|org\.apache\.|com\.fasterxml\.|io\.netty\.|org\.hibernate\.|jakarta\.|javax\.servlet\.)/)) return 'spring';
    return 'user';
}

function _buildThreadHeader(info) {
    var wrap = document.createElement('div');
    wrap.className = 'stm-thread-header';

    var nameDiv = document.createElement('div');
    nameDiv.className = 'stm-thread-name';
    nameDiv.textContent = info.name || 'Thread';
    wrap.appendChild(nameDiv);

    if (info.state || info.isDaemon) {
        var metaDiv = document.createElement('div');
        metaDiv.className = 'stm-thread-meta';
        if (info.state) {
            var stEl = document.createElement('span');
            stEl.className = 'stm-thread-state';
            stEl.textContent = 'State: ' + info.state;
            metaDiv.appendChild(stEl);
        }
        if (info.isDaemon) {
            var dmEl = document.createElement('span');
            dmEl.className = 'stm-thread-meta-item';
            dmEl.textContent = 'Daemon: ' + info.isDaemon;
            metaDiv.appendChild(dmEl);
        }
        wrap.appendChild(metaDiv);
    }

    if (info.contextLoader) {
        var loaderDiv = document.createElement('div');
        loaderDiv.className = 'stm-thread-loader';
        loaderDiv.textContent = 'Context ClassLoader: ' + info.contextLoader;
        wrap.appendChild(loaderDiv);
    }
    return wrap;
}

function _renderStacktraceFrames(frames, container, isLocalVars) {
    // 스레드 헤더 (첫 번째 프레임이 type:'thread'인 경우)
    var startIdx = 0;
    if (frames.length > 0 && frames[0].type === 'thread') {
        container.appendChild(_buildThreadHeader(frames[0]));
        startIdx = 1;
    }

    var frameCount = 0;
    for (var i = startIdx; i < frames.length; i++) {
        var f = frames[i];
        var div = document.createElement('div');
        if (f.isLocal) {
            div.className = 'stm-frame stm-local' + (f.isSignificant ? ' stm-local-sig' : '');
            var codeSpan = document.createElement('span');
            codeSpan.className = 'stm-frame-code';
            codeSpan.textContent = f.raw;
            div.appendChild(codeSpan);
        } else {
            frameCount++;
            div.className = 'stm-frame ' + f.type + (f.isSignificant ? ' stm-significant' : '');
            div.dataset.frameIdx = frameCount;
            div.dataset.frameRaw = f.raw;
            div.dataset.frameType = f.type;

            var numSpan = document.createElement('span');
            numSpan.className = 'stm-frame-num';
            numSpan.textContent = frameCount;

            var codeSpan = document.createElement('span');
            codeSpan.className = 'stm-frame-code';
            codeSpan.textContent = f.raw;

            div.appendChild(numSpan);
            div.appendChild(codeSpan);

            // 지역변수 보유량 배지 (localHeap > 0인 경우)
            if (f.localHeap > 0) {
                var heapBadge = document.createElement('span');
                heapBadge.className = 'stm-local-heap' + (f.isSignificant ? ' stm-local-heap-sig' : '');
                heapBadge.title = f.localHeapStr + ' bytes (지역변수 최대 보유량)';
                heapBadge.textContent = _fmtHeapBytes(f.localHeap);
                div.appendChild(heapBadge);
            }

            div.addEventListener('click', function() { _stmSelectFrame(this); });
        }
        container.appendChild(div);
    }
}

function _parseFrameDetail(rawText) {
    var r = { pkg:'', className:'', method:'', file:'', line:'', full:rawText };
    var m = rawText.match(/^at\s+([\w$.]+)\.([\w$<>]+)\(([^)]*)\)$/);
    if (!m) return r;
    var lastDot = m[1].lastIndexOf('.');
    r.className = lastDot >= 0 ? m[1].substring(lastDot + 1) : m[1];
    r.pkg = lastDot >= 0 ? m[1].substring(0, lastDot) : '';
    r.method = m[2];
    var fl = m[3].match(/^(.+):(\d+)$/);
    if (fl) { r.file = fl[1]; r.line = fl[2]; }
    else { r.file = m[3]; }
    return r;
}

function _stmSelectFrame(frameEl) {
    if (_stmSelectedEl === frameEl) {
        frameEl.classList.remove('stm-selected');
        _stmSelectedEl = null;
        _stmHideFrameDetail();
        return;
    }
    if (_stmSelectedEl) _stmSelectedEl.classList.remove('stm-selected');
    frameEl.classList.add('stm-selected');
    _stmSelectedEl = frameEl;
    var raw = frameEl.dataset.frameRaw || (frameEl.querySelector('.stm-frame-code') || {}).textContent || '';
    var parsed = _parseFrameDetail(raw);
    _stmUpdateFrameDetail(parsed, frameEl.dataset.frameType || '');
}

function _stmUpdateFrameDetail(parsed, frameType) {
    var detailEl = document.getElementById('stmFrameDetail');
    var badgeEl  = document.getElementById('stmDetailBadge');
    var textEl   = document.getElementById('stmDetailText');
    if (!detailEl) return;
    var labels  = { user:'User Code', jdk:'JDK', spring:'Framework', oom:'Exception' };
    var classes = { user:'badge-user', jdk:'badge-jdk', spring:'badge-spring', oom:'badge-oom' };
    if (badgeEl) {
        badgeEl.textContent = labels[frameType] || frameType.toUpperCase();
        badgeEl.className   = 'stm-detail-badge ' + (classes[frameType] || 'badge-jdk');
    }
    if (textEl) {
        var parts = [];
        if (parsed.pkg)       parts.push(parsed.pkg);
        if (parsed.className) parts.push(parsed.className);
        if (parsed.method)    parts.push(parsed.method);
        var loc = parsed.file + (parsed.line ? ':' + parsed.line : '');
        textEl.textContent = parts.join(' » ') + (loc ? ' · ' + loc : '');
        textEl.title = parsed.full;
    }
    detailEl.classList.add('visible');
}

function _stmHideFrameDetail() {
    var el = document.getElementById('stmFrameDetail');
    if (el) el.classList.remove('visible');
}

function _stmCopyFrame() {
    if (!_stmSelectedEl) return;
    var raw = _stmSelectedEl.dataset.frameRaw
        || (_stmSelectedEl.querySelector('.stm-frame-code') || {}).textContent || '';
    if (!raw) return;
    var btn = document.getElementById('stmDetailCopyBtn');
    function ok()   { if (btn) { btn.textContent='복사됨 ✓'; setTimeout(function(){ btn.textContent='📋 이 프레임 복사'; }, 1800); } }
    function fail() { if (btn) { btn.textContent='실패';     setTimeout(function(){ btn.textContent='📋 이 프레임 복사'; }, 1800); } }
    if (navigator.clipboard && navigator.clipboard.writeText)
        navigator.clipboard.writeText(raw).then(ok).catch(function(){ fallbackCopy(raw) ? ok() : fail(); });
    else fallbackCopy(raw) ? ok() : fail();
}

function filterStacktraceFrames() {
    var q = (document.getElementById('stmSearch').value || '').trim().toLowerCase();
    var frames = document.querySelectorAll('#stacktraceModalBody .stm-frame');
    var matchCount = 0;
    frames.forEach(function(el) {
        // 지역변수 라인은 검색 대상에서 제외(부모 프레임 hidden 여부에 따름)
        if (el.classList.contains('stm-local')) return;
        var text = el.textContent.toLowerCase();
        var match = !q || text.indexOf(q) >= 0;
        if (match) {
            el.classList.remove('stm-hidden');
            matchCount++;
            // 하이라이트
            var codeEl = el.querySelector('.stm-frame-code');
            if (codeEl) {
                var raw = codeEl.textContent;
                if (q) {
                    var idx = raw.toLowerCase().indexOf(q);
                    if (idx >= 0) {
                        codeEl.innerHTML = Common.escHtml(raw.substring(0, idx))
                            + '<mark class="stm-highlight">' + Common.escHtml(raw.substring(idx, idx + q.length)) + '</mark>'
                            + Common.escHtml(raw.substring(idx + q.length));
                    } else {
                        codeEl.textContent = raw;
                    }
                } else {
                    codeEl.textContent = raw;
                }
            }
        } else {
            el.classList.add('stm-hidden');
        }
    });
    _stmUpdateStatus(_stmCurrentFrames, q ? matchCount : null);
}

function toggleJdkFrames() {
    _stmJdkCollapsed = !_stmJdkCollapsed;
    document.querySelectorAll('#stacktraceModalBody .stm-frame.jdk').forEach(function(el) {
        if (_stmJdkCollapsed) el.classList.add('stm-hidden');
        else el.classList.remove('stm-hidden');
    });
    var btn = document.getElementById('stmJdkToggle');
    if (btn) btn.textContent = _stmJdkCollapsed ? 'JDK 펼치기' : 'JDK 접기';
}

function copyStacktrace() {
    var lines = [];
    // 스레드 헤더(이름)가 있으면 맨 앞에 포함
    var threadNameEl = document.querySelector('#stacktraceModalBody .stm-thread-header .stm-thread-name');
    if (threadNameEl) lines.push(threadNameEl.textContent);
    document.querySelectorAll('#stacktraceModalBody .stm-frame').forEach(function(el) {
        var codeEl = el.querySelector('.stm-frame-code');
        if (codeEl) lines.push(codeEl.textContent);
    });
    var text = lines.join('\n');
    if (!text) return;
    var btn = document.getElementById('stmCopyBtn');
    function onSuccess() { if (btn) { btn.textContent = '복사됨 ✓'; setTimeout(function() { btn.textContent = '📋 복사'; }, 1800); } }
    function onFail()    { if (btn) { btn.textContent = '실패'; setTimeout(function() { btn.textContent = '📋 복사'; }, 1800); } }
    if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).then(onSuccess).catch(function() { fallbackCopy(text) ? onSuccess() : onFail(); });
    } else {
        fallbackCopy(text) ? onSuccess() : onFail();
    }
}

function _stmUpdateStatus(frames, filteredCount) {
    var total = 0, user = 0, localVarFrames = 0;
    frames.forEach(function(f) {
        if (f.type === 'thread') return;
        if (!f.isLocal) {
            total++;
            if (f.type === 'user') user++;
            if (f.localHeap > 0) localVarFrames++;
        }
    });
    var countEl  = document.getElementById('stmFrameCount');
    var userEl   = document.getElementById('stmUserCount');
    var filtEl   = document.getElementById('stmFilterCount');
    var localEl  = document.getElementById('stmLocalVarCount');
    if (countEl) countEl.textContent = '총 ' + total + ' 프레임';
    if (userEl)  userEl.textContent  = '사용자 코드 ' + user + ' 프레임';
    if (filtEl)  filtEl.textContent  = (filteredCount !== null && filteredCount !== undefined) ? ('검색 일치 ' + filteredCount + ' 프레임') : '';
    if (localEl) {
        if (localVarFrames > 0) {
            localEl.textContent = '지역변수 보유 ' + localVarFrames + ' 프레임';
            localEl.style.display = '';
        } else {
            localEl.style.display = 'none';
        }
    }
}

function stmFilterByType(legendEl) {
    var type = legendEl.dataset.frameType;
    var legendItems = document.querySelectorAll('#stmLegend span[data-frame-type]');
    var frames = document.querySelectorAll('#stacktraceModalBody .stm-frame');

    if (_stmLegendActive === type) {
        _stmLegendActive = null;
        legendItems.forEach(function(el) { el.classList.remove('stm-legend-active'); });
        frames.forEach(function(el) { el.classList.remove('stm-type-dimmed'); });
        return;
    }

    _stmLegendActive = type;
    legendItems.forEach(function(el) {
        el.classList.toggle('stm-legend-active', el.dataset.frameType === type);
    });
    frames.forEach(function(el) {
        var isLocal = el.classList.contains('stm-local');
        var match = type === 'local' ? isLocal : (!isLocal && el.dataset.frameType === type);
        el.classList.toggle('stm-type-dimmed', !match);
    });
}

function _stmClearLegendFilter() {
    _stmLegendActive = null;
    document.querySelectorAll('#stmLegend span[data-frame-type]').forEach(function(el) {
        el.classList.remove('stm-legend-active');
    });
    document.querySelectorAll('#stacktraceModalBody .stm-frame').forEach(function(el) {
        el.classList.remove('stm-type-dimmed');
    });
}

function closeStacktraceModal() {
    var modal = document.getElementById('stacktraceModal');
    if (modal) modal.classList.remove('open');
    if (_stmSelectedEl) { _stmSelectedEl.classList.remove('stm-selected'); _stmSelectedEl = null; }
    _stmHideFrameDetail();
    _stmClearLegendFilter();
}

// ── Table Filter ──────────────────────────────────────
function filterTable() {
    var q = document.getElementById('objSearch').value.toLowerCase();
    var rows = document.querySelectorAll('#topObjectsTable tbody tr');
    rows.forEach(function(row) {
        var name = row.cells[1].textContent.toLowerCase();
        row.style.display = name.indexOf(q) >= 0 ? '' : 'none';
    });
}

// ── Histogram / Dominator Tree 표 — table-grid.js detach 페이지네이션 (2026-09-13) ──
// 현재 페이지의 tr 만 tbody 에 있다. 전량은 grid.allRows 에만 존재하므로 `querySelectorAll('#tbl tbody tr')`
// 로 훑는 코드는 grid.allRows 를 봐야 한다(findClassInHistogram 이 사례). 검색은 data-class 소문자 키를
// 1회 선계산해 150ms debounce 로 비교한다 — 종전엔 키 입력마다 500행 textContent 를 만들어 비교했다.
var _domGrid = null, _histGrid = null;
var _domFilterT = null, _histFilterT = null;

function _gridPrimeKeys(grid) {
    grid.allRows.forEach(function(r) { r._key = (r.dataset['class'] || '').toLowerCase(); });
}
function _gridFiltered(grid, inputId) {
    var el = document.getElementById(inputId);
    var q = el ? el.value.trim().toLowerCase() : '';
    if (!q) return grid.allRows.slice();
    return grid.allRows.filter(function(r) { return r._key.indexOf(q) >= 0; });
}

function initHistGrid() {
    if (typeof TableGrid === 'undefined' || !document.getElementById('histogramBody')) return;
    _histGrid = TableGrid.create({
        tbodyId: 'histogramBody', headerSelector: '#histogramTable th[data-sort-key]',
        pageSizeKey: 'analyzeHistPageSize', pageSizes: [25, 50, 100], defaultPageSize: 50,
        detach: true, sortAttrPrefix: 'data-',
        defaultSort: { key: 'retained', dir: 'desc', type: 'num' },
        applyFilter: _histApply,
        pageSizeSelectId: 'histPageSize', paginationBarId: 'histPaginationBar',
        pgInfoId: 'histPgInfo', pgListId: 'histPgList', noMatchId: 'histNoMatch'
    });
    _histGrid.init();
    _gridPrimeKeys(_histGrid);
    _histApply();
}
function _histApply() { if (_histGrid) _histGrid.setFiltered(_gridFiltered(_histGrid, 'histSearch')); }
function filterHistogram() {
    if (!_histGrid) return;
    clearTimeout(_histFilterT);
    _histFilterT = setTimeout(_histApply, 150);
}
function onHistHeaderSort(th) { if (_histGrid) _histGrid.onHeaderSort(th); }
function onHistPageSizeChange() { if (_histGrid) _histGrid.onPageSizeChange(); }

// ── Dominator Tree inline bar chart ───────────────────────────────────
// 척도(각 컬럼 최대값)는 전량 기준으로 1회만 계산해 페이지가 바뀌어도 막대 길이가 흔들리지 않는다.
// 폭 적용은 현재 페이지(tbody 에 붙은 행)에만 — 종전엔 패널 진입마다 500개에 트랜지션이 돌았다.
var _domBarMax = null;
function renderDomBars() {
    var rows = _domGrid ? _domGrid.allRows
                        : Array.prototype.slice.call(document.querySelectorAll('#domTreeTable tbody tr.dom-row'));
    if (!rows.length) return;
    if (!_domBarMax) {
        var ms = 0, mr = 0;
        rows.forEach(function(r) {
            var sv = parseFloat(r.dataset.shallow) || 0, rv = parseFloat(r.dataset.retained) || 0;
            if (sv > ms) ms = sv;
            if (rv > mr) mr = rv;
        });
        _domBarMax = { shallow: ms, retained: mr };
    }
    document.querySelectorAll('#domTreeTable .dom-bar-fill').forEach(function(el) {
        var v = parseFloat(el.getAttribute('data-val')) || 0;
        var max = el.classList.contains('dom-bar-retained') ? _domBarMax.retained : _domBarMax.shallow;
        var pct = max > 0 ? (v / max) * 100 : 0;
        if (v > 0 && pct < 2) pct = 2;   // 0이 아닌 값은 최소 2% 보장 (시각적 가시성)
        el.style.width = pct + '%';
    });
}

// ── Dominator Tree 그리드 + Filter ────────────────────────────────────
function initDomGrid() {
    if (typeof TableGrid === 'undefined' || !document.getElementById('domTreeBody')) return;
    _domGrid = TableGrid.create({
        tbodyId: 'domTreeBody', headerSelector: '#domTreeTable th[data-sort-key]',
        pageSizeKey: 'analyzeDomPageSize', pageSizes: [25, 50, 100, 200], defaultPageSize: 50,
        detach: true, sortAttrPrefix: 'data-',
        defaultSort: { key: 'retained', dir: 'desc', type: 'num' },
        applyFilter: _domApply,
        // 페이지·정렬·검색이 바뀌면 열린 드로어를 먼저 닫는다 — detail tr 이 allRows 밖에서 떠돌지 않게
        onRenderStart: _closeDomDetail,
        onAfterRender: renderDomBars,
        pageSizeSelectId: 'domPageSize', paginationBarId: 'domPaginationBar',
        pgInfoId: 'domPgInfo', pgListId: 'domPgList', noMatchId: 'domNoMatch'
    });
    _domGrid.init();
    _gridPrimeKeys(_domGrid);
    _domApply();
}
function _domApply() { if (_domGrid) _domGrid.setFiltered(_gridFiltered(_domGrid, 'domTreeSearch')); }
function filterDomTree() {
    if (!_domGrid) return;
    clearTimeout(_domFilterT);
    _domFilterT = setTimeout(_domApply, 150);
}
function onDomHeaderSort(th) { if (_domGrid) _domGrid.onHeaderSort(th); }
function onDomPageSizeChange() { if (_domGrid) _domGrid.onPageSizeChange(); }

// ── fetch 기반 SSE 리더 (2026-09-13) — dominator-refs / class-instances / classloader-classes 공용 ──
// EventSource 대신 fetch+reader 를 쓰는 이유: 행을 바꿔 누르면 AbortController 로 즉시 끊어야 해서.
// onEvent(name, parsed, parseErr): data 줄마다 호출 (JSON 실패 시 parsed=null, parseErr 세팅).
// onNetError(err): HTTP !ok / 네트워크 실패. AbortError 는 호출자의 취소이므로 전달하지 않는다.
// ⚠ 헬퍼는 onEvent 를 감싸지 않는다 — 각 호출자가 좁은 try/catch 로 렌더 실패를 화면에 드러내고
//   진행 표시를 정리해야 한다(넓게 감싸 삼키면 스켈레톤이 영원히 돈다).
function _sseStream(url, signal, onEvent, onNetError) {
    var buf = '', ev = '';
    function line(l) {
        if (l.indexOf('event:') === 0) { ev = l.substring(6).trim(); return; }
        if (l.indexOf('data:') !== 0) return;
        var raw = l.substring(5).trim(), name = ev;
        ev = '';
        var parsed = null, perr = null;
        try { parsed = JSON.parse(raw); } catch (pe) { perr = pe; }
        onEvent(name, parsed, perr);
    }
    return fetch(url, { credentials: 'same-origin', signal: signal })
        .then(function(r) {
            if (!r.ok) throw new Error('HTTP ' + r.status);
            var reader = r.body.getReader(), dec = new TextDecoder();
            return (function pump() {
                return reader.read().then(function(res) {
                    if (res.done) {
                        if (buf.trim()) buf.split('\n').forEach(line);
                        return;
                    }
                    buf += dec.decode(res.value, { stream: true });
                    var lines = buf.split('\n');
                    buf = lines.pop();
                    lines.forEach(line);
                    return pump();
                });
            })();
        })
        .catch(function(e) {
            if (e && e.name === 'AbortError') { _azIgnored('SSE 취소(사용자 조작) ' + url, e); return; }
            onNetError(e);
        });
}

var _domDetailRow = null;
var _domOpenAddr  = null;
var _domCache     = {};   // addr → { incoming, outgoing }
var _domAbortCtrl = null; // 진행 중인 SSE fetch AbortController
var _clCache      = {};   // addr → List<LoadedClassEntry>
var _clAbortCtrl  = null; // ClassLoader 클래스 목록 SSE fetch AbortController
var _classInstCache      = {}; // className → List<LoadedClassEntry> (인스턴스 조회 캐시)
var _classInstAbortCtrls = {}; // className → AbortController

function _closeDomDetail() {
    // 진행 중이던 lazy 조회가 있으면 표시도 함께 걷는다 (완료가 아니므로 소요시간 미표기)
    if (_domAbortCtrl) { _domAbortCtrl.abort(); _domAbortCtrl = null; _domLazyEnd('aborted'); }
    if (_domDetailRow && _domDetailRow.parentNode) {
        var owner = _domDetailRow.previousElementSibling;
        _domDetailRow.parentNode.removeChild(_domDetailRow);
        if (owner) owner.classList.remove('dom-open');
    }
    _domDetailRow = null;
    _domOpenAddr  = null;
}

function _renderDomRefsTable(refs, emptyMsg) {
    if (!refs || refs.length === 0) {
        return '<div class="dom-refs-empty">' + (emptyMsg || '참조 데이터 없음') + '</div>';
    }
    // retained 비례 막대용 최대값 (목록 내 정규화)
    var maxR = 0;
    for (var k = 0; k < refs.length; k++) {
        var rv = refs[k].retainedHeap || 0;
        if (rv > maxR) maxR = rv;
    }
    var rows = '';
    for (var i = 0; i < refs.length; i++) {
        var r = refs[i];
        var cls  = _escapeHtml(r.className || '-');
        var addr = _escapeHtml(r.objectAddress || '');
        var sh   = _escapeHtml(r.shallowHeapHuman || '');
        var rh   = _escapeHtml(r.retainedHeapHuman || '');
        var pct  = maxR > 0 ? Math.max(2, ((r.retainedHeap || 0) / maxR) * 100) : 0;
        rows += '<tr>'
              + '<td class="dom-ref-cls-cell" title="' + cls + (addr ? ' @ ' + addr : '') + '">'
              +   cls + (addr ? ' <code>@ ' + addr + '</code>' : '') + '</td>'
              + '<td class="dom-refs-num">' + sh + '</td>'
              + '<td class="dom-refs-num dom-ref-bar-cell">'
              +   '<span class="dom-ref-bar" style="width:' + pct.toFixed(1) + '%"></span>'
              +   '<span class="dom-ref-bar-val">' + rh + '</span>'
              + '</td>'
              + '</tr>';
    }
    return '<table class="dom-refs-tbl dense">'
         + '<thead><tr><th>Class @ Address</th><th style="width:84px;text-align:right">Shallow</th><th style="width:110px;text-align:right">Retained</th></tr></thead>'
         + '<tbody>' + rows + '</tbody>'
         + '</table>';
}

var _escapeHtml = Common.escHtml;   // 구현 동일(5문자 escape) — common.js 위임

// ── 2단 드로어 (2026-09-13) — 좌 Incoming · 우 Outgoing · CL 행이면 하단 전폭 Loaded Classes ──
// 종전 탭 3개(번갈아 눌러야 보임)를 대체. 본문 채우기는 _domFill 한 곳이 담당하고 헤더 건수 배지도 같이 찍는다.
var _DOM_REF_CAP = 50;   // 서버 incoming/outgoing 각 목록 상한(HeapReportApiController) — 도달 시 "(상한)" 표기

// 로딩 스켈레톤 (회색 펄스 행)
function _domSkeleton(label) {
    var widths = [62, 48, 70, 40, 55];
    var rows = '';
    for (var i = 0; i < widths.length; i++) {
        rows += '<div class="dom-skel-row">'
              + '<span class="dom-skel" style="width:' + widths[i] + '%"></span>'
              + '<span class="dom-skel dom-skel-sm"></span>'
              + '</div>';
    }
    return '<div class="dom-skel-wrap">'
         + '<div class="dom-skel-label"><span class="dom-spinner"></span>' + _escapeHtml(label || '조회 중...') + '</div>'
         + rows + '</div>';
}

function _domDrawerSection(which, title, desc, bodyHtml, extraCls) {
    return '<section class="dom-drawer-col' + (extraCls ? ' ' + extraCls : '') + '" data-col="' + which + '">'
        +    '<header class="dom-drawer-hd">'
        +      '<span class="dom-drawer-title">' + title + '</span>'
        +      '<span class="dom-drawer-cnt"></span>'
        +      '<span class="dom-drawer-desc">' + desc + '</span>'
        +    '</header>'
        +    '<div class="dom-drawer-body dom-' + which + '-body">' + bodyHtml + '</div>'
        +  '</section>';
}

function _buildDomDrawerHtml(isLoader) {
    var h = '<div class="dom-refs-wrap"><div class="dom-drawer">'
        + _domDrawerSection('in', '&#8592; Incoming', 'GC Root 참조 경로 — 이 객체가 살아있는 이유',
                            _domSkeleton('path2gc 참조 경로 조회 중...'))
        + _domDrawerSection('out', '&#8594; Outgoing', 'Retained Set — 이 객체가 보유(dominate)하는 객체, 클래스별 집계',
                            _domSkeleton('retained set 조회 중...'));
    if (isLoader) {
        h += _domDrawerSection('cl', '&#128218; Loaded Classes', '이 ClassLoader 가 정의한 Java 클래스 목록 (MAT OQL, 최대 90초)',
                               '<button class="dom-cl-load-btn" onclick="loadClassLoaderClasses(this)">목록 조회</button>',
                               'dom-cl-section');
    }
    return h + '</div></div>';
}

function _domCountLabel(n, cap) {
    return n.toLocaleString() + '건' + (cap && n >= cap ? ' (상한)' : '');
}

/** 드로어 한 칸 채우기 — which: 'in'|'out'|'cl'. count 가 숫자면 헤더 건수 배지 갱신, 아니면 비움. */
function _domFill(scope, which, html, count) {
    var body = scope.querySelector('.dom-' + which + '-body');
    if (body) body.innerHTML = html;
    var cnt = scope.querySelector('.dom-drawer-col[data-col="' + which + '"] .dom-drawer-cnt');
    if (cnt) cnt.textContent = (typeof count === 'number') ? _domCountLabel(count, which === 'cl' ? 0 : _DOM_REF_CAP) : '';
}

function _domErrorHtml(msg) {
    return '<div class="dom-refs-error">' + _escapeHtml(msg) + '</div>';
}

// ── MAT lazy 조회 진행 표시 ────────────────────────────────
// 서버가 사전계산/LRU 캐시를 모두 MISS 해 실제로 MAT 를 도는 경우에만 'lazy' SSE 이벤트를
// 보낸다(캐시 HIT 는 즉시 done → 스피너가 깜빡이지 않는다).
// 사이드바 스피너는 배너 Analysis 탭으로 cloneNode 복제되므로 반드시 class 로 전부 갱신한다(함정 8).
var _domLazyT0 = 0;
var _domLazyTimer = null;

function _domNavSpinners(show) {
    document.querySelectorAll('.dom-nav-spinner').forEach(function(el) { el.hidden = !show; });
}

function _domFmtElapsed(ms) {
    var sec = ms / 1000;
    if (sec < 60) return sec.toFixed(1) + '초';
    var m = Math.floor(sec / 60);
    return m + '분 ' + (sec - m * 60).toFixed(0) + '초';
}

function _domLazyTick() {
    var t = document.getElementById('domLazyTime');
    if (t) t.textContent = _domFmtElapsed(Date.now() - _domLazyT0);
}

/** MAT lazy 조회 시작 — 사이드바 스피너 + 패널 뱃지/스피너/경과시간 */
function _domLazyStart() {
    if (_domLazyTimer) clearInterval(_domLazyTimer);
    _domLazyT0 = Date.now();
    _domNavSpinners(true);

    var bar = document.getElementById('domLazyBar');
    if (bar) {
        bar.hidden = false;
        bar.classList.remove('done', 'failed');
        var badge = document.getElementById('domLazyBadge');
        var sp    = document.getElementById('domLazySpinner');
        var txt   = document.getElementById('domLazyText');
        if (badge) badge.textContent = 'MAT 분석 중';
        if (sp)  sp.hidden = false;
        if (txt) txt.textContent = '참조 경로를 추출하고 있습니다…';
    }
    _domLazyTick();
    _domLazyTimer = setInterval(_domLazyTick, 100);
}

// ── 사전계산(precompute) 진행 폴링 ──────────────────────────
// 재분석 직후 백그라운드로 도는 사전계산은 사용자 조작 없이 수십 초~수 분 MAT 를 돈다.
// 클릭 lazy(SSE)와 달리 스스로 알 수 없으므로 상태를 폴링해 같은 UI 에 표시한다.
// 행 클릭 lazy 가 진행 중이면(사용자가 직접 기다리는 중) 그쪽이 우선이라 UI 를 건드리지 않는다.
var _domPreTimer = null;
var _domPreActive = false;

function _domPrecomputePoll() {
    Common.fetchJSON('/api/dominator-refs/status/' + encodeURIComponent(FILENAME))
        .then(function(st) {
            if (_domLazyTimer) return;           // 클릭 lazy 우선
            var running = st && (st.state === 'running' || st.state === 'queued');
            if (running) {
                _domPreActive = true;
                _domPreApply(st);
                return;
            }
            // 진행 중이 아님 — 폴링 중이던 작업이 끝난 경우에만 완료 표시로 전환
            if (_domPreActive) {
                _domPreActive = false;
                _domPreFinish(st);
            }
            _domPrecomputeStop();
        })
        .catch(function(e) {
            // 세션 만료·네트워크 오류 시 폴링 중단 (무한 재시도 방지)
            _domPrecomputeStop();
            if (_domPreActive) { _domPreActive = false; _domLazyHide(); }
        });
}

function _domPreApply(st) {
    _domNavSpinners(true);
    var bar = document.getElementById('domLazyBar');
    if (!bar) return;
    bar.hidden = false;
    bar.classList.remove('done', 'failed');
    var badge = document.getElementById('domLazyBadge');
    var sp    = document.getElementById('domLazySpinner');
    var txt   = document.getElementById('domLazyText');
    var time  = document.getElementById('domLazyTime');
    if (badge) badge.textContent = 'MAT 분석 중';
    if (sp) sp.hidden = false;
    if (txt) {
        txt.textContent = st.state === 'queued'
            ? '참조 사전 계산을 준비하고 있습니다…'
            : '참조를 사전 계산하고 있습니다… (' + (st.done || 0) + '/' + (st.total || 0) + ')';
    }
    // 폴링(2초)마다 서버 경과시간으로 기준점만 다시 맞추고, 표시는 1초 로컬 타이머가 한다(2026-11-11)
    _domPreBase = Date.now() - (st.elapsedMs || 0);
    _domPreTick();
    if (!_domPreTickTimer) _domPreTickTimer = setInterval(_domPreTick, 1000);
}

/** 사전계산 경과시간 — 1초 단위 정수 표기 */
var _domPreBase = 0;
var _domPreTickTimer = null;
function _domFmtSec(ms) {
    var sec = Math.max(0, Math.floor(ms / 1000));
    if (sec < 60) return sec + '초';
    return Math.floor(sec / 60) + '분 ' + (sec % 60) + '초';
}
function _domPreTick() {
    if (_domLazyTimer) return;   // 클릭 lazy 가 같은 칸에 자기 경과시간을 쓰는 중 — 덮어쓰지 않는다
    var t = document.getElementById('domLazyTime');
    if (t) t.textContent = _domFmtSec(Date.now() - _domPreBase);
}
function _domPreTickStop() {
    if (_domPreTickTimer) { clearInterval(_domPreTickTimer); _domPreTickTimer = null; }
}

function _domPreFinish(st) {
    _domPreTickStop();
    _domNavSpinners(false);
    var bar = document.getElementById('domLazyBar');
    if (!bar) return;
    var badge = document.getElementById('domLazyBadge');
    var sp    = document.getElementById('domLazySpinner');
    var txt   = document.getElementById('domLazyText');
    var time  = document.getElementById('domLazyTime');
    if (sp) sp.hidden = true;
    bar.hidden = false;
    bar.classList.remove('done', 'failed');
    if (st && st.state === 'failed') {
        bar.classList.add('failed');
        if (badge) badge.textContent = '실패';
        if (txt) txt.textContent = '참조 사전 계산에 실패했습니다.' + (st.message ? ' (' + st.message + ')' : '');
    } else if (st && st.state === 'skipped') {
        bar.classList.add('done');
        if (badge) badge.textContent = '완료';
        if (txt) txt.textContent = '사전 계산 생략' + (st.message ? ' — ' + st.message : '') + '. 항목 클릭 시 조회합니다.';
    } else if (st && st.budgetExceeded) {
        // 시간 예산 내에 전량을 못 끝낸 정상 종료 — "완료" 로 표시하면 나머지가 누락된 것처럼 보인다
        bar.classList.add('done');
        if (badge) badge.textContent = '부분 완료';
        if (txt) txt.textContent = '시간 예산' + (st.budgetSeconds ? '(' + st.budgetSeconds + '초)' : '')
                + ' 내에 ' + (st.done || 0) + '/' + (st.total || 0) + '개를 사전 계산했습니다. '
                + '나머지는 항목 클릭 시 조회합니다.';
    } else {
        bar.classList.add('done');
        if (badge) badge.textContent = '완료';
        if (txt) txt.textContent = '참조 사전 계산이 완료되었습니다.'
                + (st && st.total ? ' (' + (st.done || 0) + '/' + st.total + ')' : '');
    }
    if (time) time.textContent = '총 ' + _domFmtSec((st && st.elapsedMs) || 0);
}

function _domPrecomputeStop() {
    if (_domPreTimer) { clearInterval(_domPreTimer); _domPreTimer = null; }
    _domPreTickStop();
}

/** 페이지 로드 시 1회 확인 → 진행 중이면 2초 간격 폴링 (완료되면 스스로 멈춘다) */
function _domPrecomputeWatch() {
    if (typeof FILENAME !== 'string' || !FILENAME) return;
    if (!document.getElementById('domLazyBar')) return;   // Dominator Tree 패널이 없는 결과
    _domPrecomputePoll();
    _domPrecomputeStop();
    _domPreTimer = setInterval(_domPrecomputePoll, 2000);
}

/** 표시 전체 제거 — MAT 를 돌지 않은 경우(캐시 HIT)에 이전 조회의 잔상이 남지 않게 한다. */
function _domLazyHide() {
    if (_domPreActive) return;   // 사전계산이 진행 중이면 그 표시를 유지한다
    _domNavSpinners(false);
    var bar = document.getElementById('domLazyBar');
    if (bar) bar.hidden = true;
}

/**
 * MAT lazy 조회 종료.
 * @param state 'done' 완료(총 소요시간 표시) | 'failed' 실패 | 'aborted' 사용자가 닫음(표시 제거)
 */
function _domLazyEnd(state) {
    if (!_domLazyTimer) { _domLazyHide(); return; }   // lazy 로 시작하지 않음(캐시 HIT)
    clearInterval(_domLazyTimer);
    _domLazyTimer = null;
    _domNavSpinners(false);

    var total = Date.now() - _domLazyT0;
    var bar = document.getElementById('domLazyBar');
    if (!bar) return;
    if (state === 'aborted') { bar.hidden = true; return; }

    var badge = document.getElementById('domLazyBadge');
    var sp    = document.getElementById('domLazySpinner');
    var txt   = document.getElementById('domLazyText');
    var time  = document.getElementById('domLazyTime');
    if (sp) sp.hidden = true;
    if (state === 'failed') {
        bar.classList.add('failed');
        if (badge) badge.textContent = '실패';
        if (txt)   txt.textContent = '참조 추출에 실패했습니다.';
    } else {
        bar.classList.add('done');
        if (badge) badge.textContent = '완료';
        if (txt)   txt.textContent = '참조 추출이 완료되었습니다.';
    }
    if (time) time.textContent = '총 ' + _domFmtElapsed(total);
}

function domRowClick(row) {
    if (!row || !row.dataset) return;
    var idx = parseInt(row.dataset.idx, 10);
    if (idx < 50) {
        toggleDomDetail(row);
    } else {
        showComponentDetail(row.dataset['class']);
    }
}

function toggleDomDetail(row) {
    if (!row || !row.dataset) return;
    var addr = row.dataset.address;
    if (!addr) return;
    var isLoader = row.dataset.isLoader === 'true';
    if (_domOpenAddr === addr) { _closeDomDetail(); return; }
    _closeDomDetail();  // 이전 SSE fetch도 abort됨

    var detail = document.createElement('tr');
    detail.className = 'dom-detail-row';
    var td = document.createElement('td');
    td.colSpan = 6;
    detail.appendChild(td);
    row.parentNode.insertBefore(detail, row.nextSibling);
    row.classList.add('dom-open');
    _domDetailRow = detail;
    _domOpenAddr  = addr;

    td.innerHTML = _buildDomDrawerHtml(isLoader);
    var accumulated = {};
    function fillIn(list) {
        accumulated.incoming = list;
        _domFill(td, 'in', _renderDomRefsTable(list, '인바운드 참조 없음 (GC root 경로)'), (list || []).length);
    }
    function fillOut(list) {
        accumulated.outgoing = list;
        _domFill(td, 'out', _renderDomRefsTable(list, '아웃바운드 참조 없음 (retained set)'), (list || []).length);
    }

    // 캐시 HIT → 즉시 렌더 (MAT 미실행 — 이전 조회의 진행/완료 표시는 걷는다)
    if (_domCache[addr]) {
        _domLazyHide();
        fillIn(_domCache[addr].incoming);
        fillOut(_domCache[addr].outgoing);
        return;
    }

    var url = '/api/dominator-refs/' + encodeURIComponent(FILENAME)
            + '?address=' + encodeURIComponent(addr);
    var ctrl = new AbortController();
    _domAbortCtrl = ctrl;

    function release() { if (_domAbortCtrl === ctrl) _domAbortCtrl = null; }
    // 아직 채워지지 않은 칸에 오류를 보이고 진행 표시를 닫는다 — 어느 경로로 실패하든 스켈레톤이 남지 않게
    function failBoth(msg) {
        if (!accumulated.incoming) _domFill(td, 'in', _domErrorHtml(msg), null);
        if (!accumulated.outgoing) _domFill(td, 'out', _domErrorHtml(msg), null);
        _domLazyEnd('failed');
        release();
    }

    _sseStream(url, ctrl.signal, function(event, parsed, perr) {
        if (_domOpenAddr !== addr) return;
        if (perr) {
            _azFailed('참조 조회 응답 파싱 실패 — event=' + event, perr);
            failBoth('참조 정보를 표시하지 못했습니다. 다시 시도해 주세요.');
            return;
        }
        try {
            if (event === 'lazy') {
                // 캐시 MISS 확정 — 실제 MAT 조회가 시작됐다(수 초~수십 초)
                _domLazyStart();
            } else if (event === 'waiting') {
                // 동시 MAT 한도(분석 진행 등)로 대기 — 스켈레톤 라벨을 대기 안내로 교체
                var wMsg = (parsed && parsed.message) || '다른 분석 진행 중 — 잠시 대기 중...';
                var lazyTxt = document.getElementById('domLazyText');
                if (lazyTxt && _domLazyTimer) lazyTxt.textContent = wMsg;
                if (!accumulated.incoming) _domFill(td, 'in', _domSkeleton(wMsg), null);
                if (!accumulated.outgoing) _domFill(td, 'out', _domSkeleton(wMsg), null);
            } else if (event === 'incoming') {
                fillIn(parsed || []);
            } else if (event === 'outgoing') {
                fillOut(parsed || []);
            } else if (event === 'done') {
                _domCache[addr] = accumulated;
                _domLazyEnd('done');
                release();
            } else if (event === 'refs-error') {
                failBoth((parsed && parsed.error) || '참조 추출 실패');
            }
        } catch (x) {
            // 렌더가 깨져도 _domLazyEnd 를 불러야 스켈레톤이 영원히 돌지 않는다
            _azFailed('참조 조회 응답 처리 실패 — event=' + event, x);
            failBoth('참조 정보를 표시하지 못했습니다. 다시 시도해 주세요.');
        }
    }, function(e) {
        if (_domOpenAddr !== addr) return;
        failBoth('네트워크 오류: ' + e.message);
    });
}

// ── ClassLoader 로드 클래스 목록 — 드로어 안 페이지 번호 페이저 (2026-09-13, 종전 "추가 조회" append 대체) ──
// 상태는 _clCache[addr] = { classes, total, sortCol, sortDir, page, pageSize } 하나. 정렬·페이지·크기 변경은
// 캐시 배열에서 다시 그린다(열린 인스턴스 서브행은 함께 닫힌다).

var _CL_PAGE_SIZES = [25, 50];

function _buildClRows(sorted, start, end) {
    var rows = '';
    var limit = Math.min(end, sorted.length);
    for (var i = start; i < limit; i++) {
        var c = sorted[i];
        var cn = _escapeHtml(c.className || '-');
        rows += '<tr class="cl-class-row" data-classname="' + cn + '"'
              + ' data-shallow="' + (c.shallowHeap || 0) + '"'
              + ' data-retained="' + (c.retainedHeap || 0) + '"'
              + ' onclick="toggleClassInstances(this)">'
              + '<td class="cl-name-cell dom-ref-cls-cell" title="' + cn + '">'
              + '<span class="cl-chev">&#9658;</span> ' + cn + '</td>'
              + '<td class="dom-refs-num">' + _escapeHtml(c.shallowHeapHuman || '') + '</td>'
              + '<td class="dom-refs-num">' + _escapeHtml(c.retainedHeapHuman || '') + '</td>'
              + '</tr>';
    }
    return rows;
}

function _clSortArray(classes, col, dir) {
    return classes.slice().sort(function(a, b) {
        var aVal = col === 'shallow' ? (a.shallowHeap || 0) : (a.retainedHeap || 0);
        var bVal = col === 'shallow' ? (b.shallowHeap || 0) : (b.retainedHeap || 0);
        return dir === 'desc' ? bVal - aVal : aVal - bVal;
    });
}

function _clPagerHtml(st, addr, totalPages) {
    var a = ' data-addr="' + _escapeHtml(addr) + '"';
    var from = (st.page - 1) * st.pageSize + 1;
    var to = Math.min(st.page * st.pageSize, st.classes.length);
    function btn(label, page, active, disabled) {
        return '<button type="button" class="pg-btn' + (active ? ' active' : '') + '"' + (disabled ? ' disabled' : '')
             + a + ' data-page="' + page + '" onclick="clGotoPage(this)">' + label + '</button>';
    }
    var h = '<div class="cl-pager">'
          + '<span class="cl-pager-info"><strong>' + from + '–' + to + '</strong> / ' + st.classes.length.toLocaleString() + '건</span>'
          + '<div class="pg-list">' + btn('&#8249;', st.page - 1, false, st.page <= 1);
    // 슬라이딩 윈도우 (현재 ±2) — table-grid.js 와 같은 모양
    var pages = [1, totalPages, st.page];
    for (var d = 1; d <= 2; d++) { pages.push(st.page - d); pages.push(st.page + d); }
    pages = pages.filter(function(p, i, arr) { return p >= 1 && p <= totalPages && arr.indexOf(p) === i; })
                 .sort(function(x, y) { return x - y; });
    var prev = 0;
    pages.forEach(function(p) {
        if (p - prev > 1) h += '<span class="pg-ellipsis">…</span>';
        h += btn(String(p), p, p === st.page, false);
        prev = p;
    });
    h += btn('&#8250;', st.page + 1, false, st.page >= totalPages) + '</div>'
       + '<label class="page-size-wrap"><span class="page-size-label">행 표시</span>'
       + '<select class="page-size-select"' + a + ' onchange="clPageSize(this)" aria-label="페이지당 행 수">'
       + _CL_PAGE_SIZES.map(function(n) { return '<option value="' + n + '"' + (n === st.pageSize ? ' selected' : '') + '>' + n + '</option>'; }).join('')
       + '</select></label></div>';
    return h;
}

function _renderClassLoaderTable(addr) {
    var st = _clCache[addr];
    if (!st || !st.classes || st.classes.length === 0) {
        return '<div class="dom-refs-empty">로드된 클래스 없음</div>';
    }
    var sorted = _clSortArray(st.classes, st.sortCol, st.sortDir);
    var totalPages = Math.max(1, Math.ceil(sorted.length / st.pageSize));
    if (st.page > totalPages) st.page = totalPages;
    if (st.page < 1) st.page = 1;
    var start = (st.page - 1) * st.pageSize;
    var end = Math.min(start + st.pageSize, sorted.length);

    var countLabel = st.classes.length.toLocaleString() + '개 클래스';
    if (st.total > 0 && st.total > st.classes.length) {
        countLabel += ' (전체 ' + Number(st.total).toLocaleString() + '개 중 상위)';
    }
    var a = ' data-addr="' + _escapeHtml(addr) + '"';
    function th(col, label, w) {
        var active = st.sortCol === col;
        return '<th class="cl-sort-th' + (active ? ' cl-sort-active' : '') + '"'
             + ' style="width:' + w + 'px;text-align:right;cursor:pointer;user-select:none"'
             + ' data-col="' + col + '"' + a + ' onclick="sortClTable(this)">' + label
             + ' <span class="cl-sort-icon">' + (active ? (st.sortDir === 'desc' ? '&#9660;' : '&#9650;') : '') + '</span></th>';
    }
    return '<div class="cl-inst-count">' + countLabel + ' — 행 클릭 시 인스턴스 조회</div>'
         + '<table class="dom-refs-tbl dense cl-class-tbl"' + a + '>'
         + '<thead><tr><th>Class Name</th>' + th('shallow', 'Shallow', 84) + th('retained', 'Retained', 100) + '</tr></thead>'
         + '<tbody>' + _buildClRows(sorted, start, end) + '</tbody>'
         + '</table>'
         + (sorted.length > _CL_PAGE_SIZES[0] ? _clPagerHtml(st, addr, totalPages) : '');
}

function _clRerender(addr) {
    if (!_clCache[addr]) return;
    var tbl = document.querySelector('.cl-class-tbl[data-addr="' + addr + '"]');   // addr 는 0x 16진수 — 이스케이프 불필요
    var body = tbl ? tbl.closest('.dom-cl-body') : null;
    if (body) body.innerHTML = _renderClassLoaderTable(addr);
}

function sortClTable(th) {
    var addr = th.dataset.addr, st = _clCache[addr];
    if (!st) return;
    var col = th.dataset.col;
    st.sortDir = (st.sortCol === col && st.sortDir === 'desc') ? 'asc' : 'desc';
    st.sortCol = col;
    st.page = 1;
    _clRerender(addr);
}

function clGotoPage(btn) {
    var st = _clCache[btn.dataset.addr];
    var p = parseInt(btn.dataset.page, 10);
    if (!st || !p) return;
    st.page = p;
    _clRerender(btn.dataset.addr);
}

function clPageSize(sel) {
    var st = _clCache[sel.dataset.addr];
    var n = parseInt(sel.value, 10);
    if (!st || _CL_PAGE_SIZES.indexOf(n) === -1) return;
    st.pageSize = n;
    st.page = 1;
    _clRerender(sel.dataset.addr);
}

function _renderInstanceTable(instances) {
    if (!instances || instances.length === 0) {
        return '<div class="dom-refs-empty">인스턴스 없음</div>';
    }
    var rows = '';
    for (var i = 0; i < instances.length; i++) {
        var inst = instances[i];
        rows += '<tr>'
              + '<td class="cl-inst-addr">' + _escapeHtml(inst.objectAddress || '-') + '</td>'
              + '<td class="dom-refs-num">' + _escapeHtml(inst.shallowHeapHuman || '') + '</td>'
              + '<td class="dom-refs-num">' + _escapeHtml(inst.retainedHeapHuman || '') + '</td>'
              + '</tr>';
    }
    return '<div class="cl-inst-count">' + instances.length + '개 인스턴스 (최대 200)</div>'
         + '<table class="dom-refs-tbl dense cl-inst-tbl"><thead>'
         + '<tr><th>Object Address</th>'
         + '<th style="width:84px;text-align:right">Shallow</th>'
         + '<th style="width:100px;text-align:right">Retained</th></tr>'
         + '</thead><tbody>' + rows + '</tbody></table>';
}

function toggleClassInstances(row) {
    if (!row || !row.dataset) return;
    var className = row.dataset.classname;
    if (!className || className === '-') return;

    // 이미 열려있으면 닫기
    var next = row.nextElementSibling;
    if (next && next.classList.contains('cl-inst-row')) {
        next.parentNode.removeChild(next);
        row.classList.remove('expanded');
        return;
    }
    row.classList.add('expanded');

    // 서브 행 삽입
    var instRow = document.createElement('tr');
    instRow.className = 'cl-inst-row';
    var td = document.createElement('td');
    td.colSpan = 3;
    td.innerHTML = '<span class="dom-spinner"></span> OQL 인스턴스 조회 중 (최대 90초)...';
    instRow.appendChild(td);
    row.parentNode.insertBefore(instRow, row.nextSibling);

    // 캐시 HIT
    if (_classInstCache[className]) {
        td.innerHTML = _renderInstanceTable(_classInstCache[className]);
        return;
    }

    // 진행 중인 요청 취소
    if (_classInstAbortCtrls[className]) _classInstAbortCtrls[className].abort();
    var ctrl = new AbortController();
    _classInstAbortCtrls[className] = ctrl;

    var url = '/api/class-instances/' + encodeURIComponent(FILENAME)
            + '?className=' + encodeURIComponent(className);

    function release() { if (_classInstAbortCtrls[className] === ctrl) delete _classInstAbortCtrls[className]; }
    // 드로어가 닫혀(재렌더) 서브행이 DOM 에서 빠졌으면 더 그리지 않는다
    function cell() { return instRow.isConnected ? instRow.querySelector('td') : null; }

    _sseStream(url, ctrl.signal, function(event, parsed, perr) {
        var c = cell();
        if (!c) return;
        if (perr) {
            _azFailed('클래스 인스턴스 응답 파싱 실패 — event=' + event + ', class=' + className, perr);
            c.innerHTML = _domErrorHtml('인스턴스 목록을 표시하지 못했습니다. 다시 시도해 주세요.');
            release();
            return;
        }
        try {
            if (event === 'inst-waiting') {
                c.innerHTML = '<span class="dom-spinner"></span> '
                    + _escapeHtml((parsed && parsed.message) || '다른 분석 진행 중 — 잠시 대기 중...');
            } else if (event === 'instances') {
                _classInstCache[className] = parsed || [];
                c.innerHTML = _renderInstanceTable(parsed || []);
            } else if (event === 'done') {
                release();
            } else if (event === 'inst-error') {
                c.innerHTML = _domErrorHtml((parsed && parsed.error) || '조회 실패');
                release();
            }
        } catch (x) {
            // 삼키면 스피너가 남은 채 멈춘다 — 실패를 화면에 드러내고 정리한다.
            _azFailed('클래스 인스턴스 응답 처리 실패 — event=' + event + ', class=' + className, x);
            c.innerHTML = _domErrorHtml('인스턴스 목록을 표시하지 못했습니다. 다시 시도해 주세요.');
            release();
        }
    }, function(e) {
        var c = cell();
        if (c) c.innerHTML = _domErrorHtml('네트워크 오류: ' + e.message);
        release();
    });
}

function loadClassLoaderClasses(btn) {
    if (!btn) return;
    var detailRow = btn.closest('.dom-detail-row');
    if (!detailRow) return;
    var ownerRow = detailRow.previousElementSibling;
    var addr = ownerRow ? ownerRow.dataset.address : _domOpenAddr;
    if (!addr) return;
    var clBody = btn.closest('.dom-cl-body');
    if (!clBody) return;

    // 캐시 HIT → 즉시 렌더
    if (_clCache[addr]) {
        _domFill(detailRow, 'cl', _renderClassLoaderTable(addr), _clCache[addr].classes.length);
        return;
    }

    btn.disabled = true;
    clBody.innerHTML = '<span class="dom-spinner"></span> OQL 쿼리 실행 중 (최대 90초)...';

    if (_clAbortCtrl) { _clAbortCtrl.abort(); _clAbortCtrl = null; }
    var ctrl = new AbortController();
    _clAbortCtrl = ctrl;

    var url = '/api/classloader-classes/' + encodeURIComponent(FILENAME)
            + '?address=' + encodeURIComponent(addr);

    function release() { if (_clAbortCtrl === ctrl) _clAbortCtrl = null; }
    function body() { return detailRow.isConnected ? detailRow.querySelector('.dom-cl-body') : null; }

    _sseStream(url, ctrl.signal, function(event, parsed, perr) {
        var b = body();
        if (!b) return;
        if (perr) {
            _azFailed('클래스로더 로드 클래스 응답 파싱 실패 — event=' + event, perr);
            b.innerHTML = _domErrorHtml('로드된 클래스 목록을 표시하지 못했습니다. 다시 시도해 주세요.');
            release();
            return;
        }
        try {
            if (event === 'cl-waiting') {
                b.innerHTML = '<span class="dom-spinner"></span> '
                    + _escapeHtml((parsed && parsed.message) || '다른 분석 진행 중 — 잠시 대기 중...');
            } else if (event === 'classes') {
                // payload: { classes: [...], total: N }
                var list = (parsed && parsed.classes) || [];
                _clCache[addr] = { classes: list, total: (parsed && parsed.total) || -1,
                                   sortCol: 'retained', sortDir: 'desc', page: 1, pageSize: _CL_PAGE_SIZES[0] };
                _domFill(detailRow, 'cl', _renderClassLoaderTable(addr), list.length);
            } else if (event === 'done') {
                release();
            } else if (event === 'cl-error') {
                b.innerHTML = _domErrorHtml((parsed && parsed.error) || '조회 실패');
                release();
            }
        } catch (x) {
            // 조용히 멈추지 않게 오류를 표시하고 컨트롤러를 정리한다.
            _azFailed('클래스로더 로드 클래스 응답 처리 실패 — event=' + event, x);
            b.innerHTML = _domErrorHtml('로드된 클래스 목록을 표시하지 못했습니다. 다시 시도해 주세요.');
            release();
        }
    }, function(e) {
        var b = body();
        if (b) b.innerHTML = _domErrorHtml('네트워크 오류: ' + e.message);
        release();
    });
}

// ── OOM 배너 → 행 스크롤 + flash ─────────────────────
function scrollToOomThread(idx) {
    var row = document.querySelector('tr.thread-row[data-idx="' + idx + '"]');
    if (!row) return;
    row.scrollIntoView({ block: 'center', behavior: 'smooth' });
    row.classList.add('oom-flash');
    setTimeout(function() { row.classList.remove('oom-flash'); }, 1200);
}

// Overview 배너 → Thread Overview 패널 전환 + 해당 행 스크롤
function goToOomThread(idx) {
    var navBtn = document.querySelector('.nav-item[data-panel="threads"]');
    showPanel('threads', navBtn);
    // 패널 활성화 후 layout 완료를 보장 (즉시 scrollIntoView 호출 시 비활성 패널 좌표 위험)
    requestAnimationFrame(function() {
        scrollToOomThread(idx);
    });
}

// Overview Leak 요약 카드 "전체 보기" → Leak Suspects 패널 전환
function goToSuspects() {
    var navBtn = document.querySelector('.nav-item[data-panel="suspects"]');
    showPanel('suspects', navBtn);
}

// Overview AI 인사이트 요약 카드 → AI 인사이트 패널 전환
function goToAiInsight() {
    var navBtn = document.querySelector('.nav-item[data-panel="ai-insight"]');
    showPanel('ai-insight', navBtn);
}

// recommendations 문자열에서 첫 항목만 추출 (번호 "1. .. 2. .." / 줄바꿈 / 단일 문장 모두 처리).
// 번호 정규식은 setNumberedList 와 동일 패턴 유지.
function firstRecommendation(text) {
    if (!text || !String(text).trim()) return '';
    var normalized = String(text).replace(/(\d+)\s*[.)]\s*/g, '\n$1. ').trim();
    var lines = normalized.split('\n').map(function(l) { return l.trim(); }).filter(function(l) { return l.length; });
    for (var i = 0; i < lines.length; i++) {
        var m = lines[i].match(/^\d+\.\s*(.*)/);
        if (m) return m[1].trim();
    }
    return lines[0] || String(text).trim();
}

// Overview 의 AI 인사이트 요약 카드 갱신 (showAiResult/auto-load 에서 호출).
// data 가 없거나 summary 가 비면 미생성 상태로 되돌린다.
function renderOverviewInsight(data) {
    var loading = document.getElementById('ovAiInsightLoading');
    if (loading) loading.style.display = 'none';
    var empty = document.getElementById('ovAiInsightEmpty');
    var body  = document.getElementById('ovAiInsightBody');
    var sumEl = document.getElementById('ovAiSummary');
    var sevEl = document.getElementById('ovAiSeverity');
    var rcRow  = document.getElementById('ovAiRootCauseRow');
    var rcVal  = document.getElementById('ovAiRootCause');
    var rcoRow = document.getElementById('ovAiRecoRow');
    var rcoVal = document.getElementById('ovAiReco');
    if (!empty || !body) return;

    var summary = (data && data.summary != null) ? String(data.summary) : '';
    if (summary.trim()) {
        if (sumEl) sumEl.textContent = summary;
        // 보강 행: 근본 원인 + 첫 번째 권장 조치 (없으면 행 숨김)
        var rc = (data && data.rootCause != null) ? String(data.rootCause).trim() : '';
        if (rcRow && rcVal) {
            if (rc) { rcVal.textContent = rc; rcRow.style.display = ''; }
            else rcRow.style.display = 'none';
        }
        var reco = firstRecommendation(data && data.recommendations);
        if (rcoRow && rcoVal) {
            if (reco) { rcoVal.textContent = reco; rcoRow.style.display = ''; }
            else rcoRow.style.display = 'none';
        }
        if (sevEl) {
            var sev = data.severity;
            if (sev) {
                var cfg = (typeof _SEV_CONFIG !== 'undefined') ? (_SEV_CONFIG[sev] || _SEV_CONFIG.Unknown) : null;
                sevEl.textContent = sev;
                sevEl.style.display = '';
                if (cfg) { sevEl.style.color = cfg.color; sevEl.style.background = cfg.bg; sevEl.style.borderColor = cfg.border; }
            } else {
                sevEl.style.display = 'none';
            }
        }
        empty.style.display = 'none';
        body.style.display = '';
    } else {
        empty.style.display = '';
        body.style.display = 'none';
        if (sevEl) sevEl.style.display = 'none';
        if (rcRow)  rcRow.style.display  = 'none';
        if (rcoRow) rcoRow.style.display = 'none';
    }
}

// ── Thread Filter ─────────────────────────────────────
function filterThreads() {
    var q = document.getElementById('threadSearch').value.toLowerCase();
    // 열린 상세 행 닫기
    _closeThreadDetail();
    document.querySelectorAll('#threadTable tbody tr.thread-row').forEach(function(r) {
        r.style.display = r.textContent.toLowerCase().indexOf(q) >= 0 ? '' : 'none';
    });
}

var _threadDetailRow = null;  // 공유 상세 행 (1개만 존재)
var _threadOpenIdx = -1;      // 현재 열린 스레드 인덱스

function _closeThreadDetail() {
    if (_threadDetailRow && _threadDetailRow.parentNode) {
        _threadDetailRow.parentNode.removeChild(_threadDetailRow);
    }
    if (_threadOpenIdx >= 0) {
        var prevRow = document.querySelector('#threadTable tr.thread-row[data-idx="' + _threadOpenIdx + '"]');
        if (prevRow) {
            prevRow.style.background = '';
            var ch = prevRow.querySelector('.thread-chevron');
            if (ch) ch.style.transform = '';
        }
    }
    _threadOpenIdx = -1;
}

function toggleThreadDetail(row) {
    var idx = parseInt(row.dataset.idx, 10);

    // 같은 행 클릭 → 닫기
    if (_threadOpenIdx === idx) {
        _closeThreadDetail();
        return;
    }

    // 기존 열린 것 닫기
    _closeThreadDetail();

    // 상세 행 생성 (한 번만)
    if (!_threadDetailRow) {
        _threadDetailRow = document.createElement('tr');
        _threadDetailRow.className = 'thread-detail';
        var td = document.createElement('td');
        td.colSpan = 6;
        td.style.cssText = 'padding:0;border-bottom:2px solid var(--primary)';
        _threadDetailRow.appendChild(td);
    }

    var stack = (typeof THREAD_STACKS !== 'undefined' && THREAD_STACKS[idx]) ? THREAD_STACKS[idx] : '';
    var td = _threadDetailRow.firstChild;
    if (stack) {
        var lines = stack.split('\n');
        var oomLineCount = 0;
        var frameHtml = '';
        for (var li = 0; li < lines.length; li++) {
            var esc = Common.escHtml(lines[li]);
            if (lines[li].indexOf('OutOfMemoryError') >= 0) {
                frameHtml += '<span class="stack-oom-line">' + esc + '</span>\n';
                oomLineCount++;
            } else {
                frameHtml += esc + '\n';
            }
        }
        var oomBanner = oomLineCount > 0
            ? '<div class="stack-oom-banner">&#9888; OOM 프레임 ' + oomLineCount + '개 감지 — 붉은 라인이 OutOfMemoryError 발생 지점입니다</div>'
            : '';
        td.innerHTML = '<div>'
            + oomBanner
            + '<div style="background:#0f172a;padding:14px 18px;font-family:var(--mono);font-size:12px;line-height:1.7;color:#a7f3d0;max-height:300px;overflow:auto;white-space:pre-wrap;word-break:break-all;cursor:text;user-select:text">'
            + frameHtml
            + '</div></div>';
    } else {
        td.innerHTML = '<div style="padding:16px;text-align:center;color:var(--text-secondary);font-size:13px;cursor:default">No stack trace available for this thread.</div>';
    }

    // 상세 행 클릭 시 토글 방지
    _threadDetailRow.onclick = function(e) { e.stopPropagation(); };

    // 행 바로 아래 삽입
    row.parentNode.insertBefore(_threadDetailRow, row.nextSibling);
    _threadOpenIdx = idx;
    row.style.background = 'var(--primary-light)';
    var chevron = row.querySelector('.thread-chevron');
    if (chevron) chevron.style.transform = 'rotate(90deg)';
}

// ── Table Sort ────────────────────────────────────────
var sortState = {};
function sortTable(colIdx) {
    var table = document.getElementById('topObjectsTable');
    if (!table) return;
    var rows = Array.from(table.tBodies[0].rows);
    var asc = sortState[colIdx] = !sortState[colIdx];
    var headers = table.querySelectorAll('thead th');
    headers.forEach(function(h) { h.classList.remove('sorted'); });
    headers[colIdx].classList.add('sorted');

    rows.sort(function(a, b) {
        var av, bv;
        if (colIdx === 0) { av = parseInt(a.cells[0].textContent); bv = parseInt(b.cells[0].textContent); }
        else if (colIdx === 1) { av = a.cells[1].textContent.toLowerCase(); bv = b.cells[1].textContent.toLowerCase(); return asc ? av.localeCompare(bv) : bv.localeCompare(av); }
        else if (colIdx === 2) { av = parseInt(a.cells[2].textContent.replace(/[^0-9]/g,'')); bv = parseInt(b.cells[2].textContent.replace(/[^0-9]/g,'')); }
        else if (colIdx === 3) { av = parseFloat(a.dataset.size||0); bv = parseFloat(b.dataset.size||0); }
        else { av = parseFloat(a.dataset.pct||0); bv = parseFloat(b.dataset.pct||0); }
        return asc ? av - bv : bv - av;
    });
    rows.forEach(function(r) { table.tBodies[0].appendChild(r); });
}

// ── Re-Analyze Modal ──────────────────────────────────
// ── Component Detail Modal ─────────────────────────
var _cdRawLoaded = false;
var _cdCurrentClass = '';
var _cdCurrentIdx = null;

function showComponentDetail(className, idx) {
    var modal = document.getElementById('componentDetailModal');
    var title = document.getElementById('componentDetailTitle');
    var tabs = document.getElementById('cdTabs');
    var parsedView = document.getElementById('cdParsedView');
    var rawView = document.getElementById('cdRawView');
    var loading = document.getElementById('cdLoading');

    _cdRawLoaded = false;
    _cdCurrentClass = className;
    _cdCurrentIdx = idx;

    title.textContent = className;
    parsedView.style.display = 'none';
    parsedView.innerHTML = '';
    rawView.style.display = 'none';
    rawView.innerHTML = '';
    loading.style.display = 'block';
    tabs.style.display = 'none';
    modal.classList.add('open');

    // parsed JSON 먼저 시도
    var url = '/report/' + encodeURIComponent(FILENAME) + '/component-detail-parsed?className=' + encodeURIComponent(className);
    if (idx !== undefined && idx !== null) url += '&index=' + idx;
    Common.fetchJSON(url)
        .then(function(data) {
            if (data.parsedSuccessfully && (data.metadata || (data.sections && data.sections.length > 0))) {
                loading.style.display = 'none';
                parsedView.innerHTML = renderParsedDetail(data);
                parsedView.style.display = 'block';
                tabs.style.display = 'flex';
                switchCdTab('parsed', tabs.children[0]);
            } else {
                // 파싱 실패 → raw HTML 폴백
                loadRawComponentDetail(className, idx);
            }
        })
        .catch(function() {
            // parsed 엔드포인트 실패 → raw HTML 폴백
            loadRawComponentDetail(className, idx);
        });
}

function loadRawComponentDetail(className, idx) {
    var loading = document.getElementById('cdLoading');
    var rawView = document.getElementById('cdRawView');
    var parsedView = document.getElementById('cdParsedView');
    var tabs = document.getElementById('cdTabs');

    var url = '/report/' + encodeURIComponent(FILENAME) + '/component-detail?className=' + encodeURIComponent(className);
    if (idx !== undefined && idx !== null) url += '&index=' + idx;
    fetch(url)
        .then(function(r) {
            if (!r.ok) throw new Error('Not found');
            return r.text();
        })
        .then(function(html) {
            loading.style.display = 'none';
            rawView.innerHTML = '<div class="mat-frame" style="max-height:none">' + html + '</div>';
            rawView.style.display = 'block';
            parsedView.style.display = 'none';
            _cdRawLoaded = true;
            // 탭 없이 raw만 표시 (파싱 실패 케이스)
            if (!parsedView.innerHTML) {
                tabs.style.display = 'none';
            }
        })
        .catch(function(err) {
            loading.style.display = 'none';
            // Histogram에서 해당 클래스 정보를 찾아 표시
            var histInfo = findClassInHistogram(className);
            if (histInfo) {
                parsedView.innerHTML = renderHistogramFallback(className, histInfo);
                parsedView.style.display = 'block';
                rawView.style.display = 'none';
                tabs.style.display = 'none';
            } else {
                rawView.innerHTML = '<div style="text-align:center;padding:40px;color:var(--text-secondary)">' +
                    '<div style="font-size:48px;margin-bottom:16px">&#128269;</div>' +
                    '<div style="font-size:16px;font-weight:700;margin-bottom:8px">상세 정보를 사용할 수 없습니다</div>' +
                    '<div style="font-size:14px">이 컴포넌트의 상세 하위 페이지를 찾을 수 없습니다.<br>힙 덤프를 다시 분석하여 상세 페이지를 생성해 보세요.</div>' +
                    '<div style="font-size:12px;margin-top:12px;color:#9ca3af;font-family:var(--mono)">오류: ' + err + '</div></div>';
                rawView.style.display = 'block';
                tabs.style.display = 'none';
            }
        });
}

// Histogram 테이블에서 클래스명으로 정보 검색
function findClassInHistogram(className) {
    // detach 페이지네이션 — 현재 페이지 밖의 행은 DOM 에 없으므로 그리드의 전량 배열을 본다
    var rows = _histGrid ? _histGrid.allRows
                         : Array.prototype.slice.call(document.querySelectorAll('#histogramTable tbody tr'));
    for (var i = 0; i < rows.length; i++) {
        var cells = rows[i].querySelectorAll('td');
        if (cells.length >= 5) {
            var cn = (rows[i].dataset['class'] || cells[1].textContent || '').trim();
            if (cn === className) {
                return {
                    rank: (cells[0].textContent || '').trim(),
                    objects: (cells[2].textContent || '').trim(),
                    shallowHeap: (cells[3].textContent || '').trim(),
                    retainedHeap: (cells[4].textContent || '').trim(),
                    retainedBytes: parseInt(rows[i].dataset.retained || '0', 10),
                    shallowBytes: parseInt(rows[i].dataset.shallow || '0', 10),
                    objectCount: parseInt(rows[i].dataset.objects || '0', 10)
                };
            }
        }
    }
    return null;
}

// 바이트 수를 사람이 읽기 쉬운 형태로 변환
function formatBytesHuman(str) {
    if (!str) return '-';
    // HTML 엔티티 디코딩 + ">= " 접두사 제거
    var prefix = '';
    var s = str.replace(/&gt;/g, '>').replace(/&lt;/g, '<').replace(/&amp;/g, '&');
    s = s.replace(/^[>=≥\s]+/, function(m) { prefix = '≥ '; return ''; });
    // 콤마 제거 후 숫자 파싱
    var num = parseInt(s.replace(/,/g, ''), 10);
    if (isNaN(num)) return str;
    var display;
    if (num >= 1073741824) display = (num / 1073741824).toFixed(2) + ' GB';
    else if (num >= 1048576) display = (num / 1048576).toFixed(2) + ' MB';
    else if (num >= 1024) display = (num / 1024).toFixed(2) + ' KB';
    else display = num + ' B';
    return prefix + display;
}

// Leak Suspects에서 클래스명이 언급된 항목 검색
/**
 * 구성요소 상세 모달 → Leak Suspect 패널의 같은 제목 항목을 연다.
 * 보안 조사 S3-006: 종전엔 제목을 onclick 의 JS 문자열에 escHtml 로 넣었다 — 속성값을 읽을 때 &#39; 가 ' 로 되돌아가
 * 문자열을 벗어났다. 지금은 data-suspect-title 에 두고 this.dataset 으로 받는다(FRONTEND.md 함정 112).
 */
function gotoLeakSuspectByTitle(title) {
    showPanel('suspects');
    setTimeout(function() {
        document.querySelectorAll('#panel-suspects .suspect-item').forEach(function(el) {
            var t = el.querySelector('.suspect-title-text');
            if (t && t.textContent.trim() === title) {
                el.classList.add('open');
                el.scrollIntoView({behavior: 'smooth', block: 'center'});
            }
        });
    }, 200);
    document.getElementById('componentDetailModal').classList.remove('open');
}

/** 구성요소 상세 모달을 닫고 Top Consumers 의 그 클래스 상세를 다시 연다 (S3-006 — 클래스명은 data-* 로만 받는다). */
function gotoTopConsumerDetail(className, idx) {
    document.getElementById('componentDetailModal').classList.remove('open');
    var n = parseInt(idx, 10);
    setTimeout(function() { showComponentDetail(className, isNaN(n) ? idx : n); }, 300);
}

function findRelatedLeakSuspects(className) {
    var suspects = [];
    var shortName = className.indexOf('.') >= 0 ? className.substring(className.lastIndexOf('.') + 1) : className;
    document.querySelectorAll('#panel-suspects .suspect-item').forEach(function(item) {
        var desc = item.querySelector('.suspect-desc');
        var titleEl = item.querySelector('.suspect-title-text');
        var text = (desc ? desc.textContent : '') + ' ' + (titleEl ? titleEl.textContent : '');
        if (text.indexOf(className) >= 0 || text.indexOf(shortName) >= 0) {
            suspects.push({
                title: titleEl ? titleEl.textContent.trim() : 'Leak Suspect',
                element: item
            });
        }
    });
    return suspects;
}

// Top Consumers 테이블에서 클래스명 검색
function findClassInTopConsumers(className) {
    var rows = document.querySelectorAll('#topObjectsTable tbody tr');
    for (var i = 0; i < rows.length; i++) {
        var cn = rows[i].dataset['class'];
        if (cn === className) {
            return {
                idx: rows[i].dataset.idx,
                row: rows[i],
                pct: parseFloat(rows[i].dataset.pct || '0'),
                size: parseInt(rows[i].dataset.size || '0', 10)
            };
        }
    }
    return null;
}

// 자주 등장하는 클래스에 대한 부연설명 사전
var CLASS_DESCRIPTIONS = {
    'byte[]': {
        desc: 'Java 원시 바이트 배열. I/O 버퍼, 네트워크 데이터, 파일 콘텐츠, 직렬화 데이터 등에 광범위하게 사용됩니다.',
        detail: 'Java 9+에서는 String 내부 저장소가 char[]에서 byte[]로 변경되어(Compact Strings), 문자열이 많은 애플리케이션에서 byte[]가 상위에 위치하는 것은 정상적입니다.',
        icon: '&#128196;'
    },
    'char[]': {
        desc: 'Java 원시 문자 배열. Java 8 이하에서 String의 내부 저장소로 사용됩니다.',
        detail: 'char[]가 상위에 있다면 문자열 데이터가 힙의 큰 부분을 차지하고 있음을 의미합니다. 문자열 중복(String deduplication)이나 인터닝(interning) 적용을 고려해 볼 수 있습니다.',
        icon: '&#128172;'
    },
    'int[]': {
        desc: 'Java 원시 정수 배열. HashMap/HashSet 등 해시 기반 컬렉션의 내부 버킷 배열로 주로 사용됩니다.',
        detail: '대량의 int[]는 해시맵 크기가 크거나 비트맵/인덱스 데이터를 많이 사용하고 있음을 나타낼 수 있습니다.',
        icon: '&#128290;'
    },
    'java.lang.String': {
        desc: 'Java 문자열 객체. 내부적으로 byte[] (Java 9+) 또는 char[] (Java 8)에 실제 데이터를 저장합니다.',
        detail: '문자열 객체가 상위에 있으면 문자열 중복이 많을 수 있습니다. -XX:+UseStringDeduplication (G1 GC) 옵션을 고려해 보세요.',
        icon: '&#128221;'
    },
    'java.lang.Object[]': {
        desc: 'Object 배열. ArrayList, HashMap 등 대부분의 Java 컬렉션 내부 저장소로 사용됩니다.',
        detail: '컬렉션 프레임워크가 내부적으로 Object[]를 사용하므로, 이 클래스의 메모리가 크다면 컬렉션의 초기 용량(initial capacity) 최적화를 검토해 보세요.',
        icon: '&#128230;'
    },
    'java.util.HashMap$Node': {
        desc: 'HashMap의 개별 엔트리(키-값 쌍) 노드입니다.',
        detail: '노드 수가 많다면 대형 HashMap이 존재하거나, 작은 HashMap이 대량으로 생성되고 있을 수 있습니다. 불필요한 맵 생성을 줄이는 것을 검토하세요.',
        icon: '&#128279;'
    },
    'java.util.LinkedHashMap$Entry': {
        desc: 'LinkedHashMap의 엔트리 노드. 삽입 순서 또는 접근 순서를 유지하는 연결 리스트 구조입니다.',
        detail: 'LRU 캐시 구현이나 순서 보장이 필요한 경우에 사용됩니다. 일반 HashMap보다 엔트리당 메모리를 더 소비합니다.',
        icon: '&#128279;'
    },
    'java.util.concurrent.ConcurrentHashMap$Node': {
        desc: 'ConcurrentHashMap의 엔트리 노드. 스레드 안전한 해시맵의 내부 구조입니다.',
        detail: '동시성 캐시나 공유 데이터 구조에서 많이 사용됩니다. 노드 수가 과도하면 캐시 정리(eviction) 정책을 확인하세요.',
        icon: '&#128279;'
    },
    'java.lang.ref.Finalizer': {
        desc: 'finalize() 메서드를 가진 객체를 추적하는 참조 객체입니다.',
        detail: 'Finalizer가 많으면 finalize()를 오버라이드한 객체들이 GC 지연을 유발하고 있을 수 있습니다. try-with-resources 패턴으로 전환을 고려하세요.',
        icon: '&#9888;'
    },
    'java.lang.Class': {
        desc: 'JVM에 로드된 클래스의 메타데이터 객체입니다.',
        detail: 'Class 객체 수가 과도하면 클래스 로더 누수(ClassLoader leak)나 동적 프록시/리플렉션의 과다 사용을 의심해 볼 수 있습니다.',
        icon: '&#127979;'
    },
    'long[]': {
        desc: 'Java 원시 long 배열. 타임스탬프, ID 값, 통계 카운터 등에 사용됩니다.',
        detail: 'BitSet 내부 저장소로도 사용됩니다. 대량의 long[]은 대형 BitSet이나 시계열 데이터 저장을 나타낼 수 있습니다.',
        icon: '&#128290;'
    },
    'short[]': {
        desc: 'Java 원시 short 배열. 오디오 데이터, 이미지 처리 등 메모리 절약이 필요한 수치 데이터에 사용됩니다.',
        icon: '&#128290;'
    },
    'boolean[]': {
        desc: 'Java 원시 boolean 배열. 플래그 집합이나 상태 추적에 사용됩니다.',
        detail: 'JVM에서 boolean 하나가 1바이트를 차지하므로, 대량의 플래그에는 BitSet 사용이 더 효율적입니다.',
        icon: '&#128290;'
    },
    'double[]': {
        desc: 'Java 원시 double 배열. 수치 계산, 통계, 좌표 데이터 등에 사용됩니다.',
        icon: '&#128290;'
    },
    'float[]': {
        desc: 'Java 원시 float 배열. 그래픽, 과학 계산 등에서 단정밀도 부동소수점 데이터에 사용됩니다.',
        icon: '&#128290;'
    },
    'java.util.ArrayList': {
        desc: '가변 길이 배열 기반 리스트. 내부적으로 Object[]를 사용합니다.',
        detail: '빈 ArrayList도 내부 배열을 할당할 수 있습니다. 크기를 예측할 수 있다면 초기 용량을 지정하여 불필요한 배열 복사를 줄이세요.',
        icon: '&#128203;'
    },
    'java.util.HashMap': {
        desc: '해시 기반 키-값 쌍 저장 컬렉션. 내부적으로 Node[]와 TreeNode를 사용합니다.',
        detail: '기본 초기 용량(16)과 로드 팩터(0.75)가 적용됩니다. 예상 크기를 알고 있다면 초기 용량을 지정하여 리해싱(rehashing)을 줄이세요.',
        icon: '&#128203;'
    },
    'java.lang.ref.WeakReference': {
        desc: '약한 참조(Weak Reference) 객체. GC가 참조 대상을 회수할 수 있게 합니다.',
        detail: 'WeakHashMap이나 캐시에서 주로 사용됩니다. 많은 수의 WeakReference는 캐시 구현을 확인해 볼 필요가 있음을 나타냅니다.',
        icon: '&#128279;'
    },
    'java.lang.ref.SoftReference': {
        desc: '소프트 참조(Soft Reference) 객체. 메모리 부족 시에만 GC가 회수합니다.',
        detail: '캐시에 자주 사용됩니다. OOM 상황에서 SoftReference가 많으면 캐시 크기 제한을 검토하세요.',
        icon: '&#128279;'
    },
    'java.util.TreeMap$Entry': {
        desc: 'TreeMap의 레드-블랙 트리 노드입니다. 정렬된 키-값 쌍을 저장합니다.',
        detail: 'HashMap$Node보다 엔트리당 메모리 사용이 크지만, 키 정렬이 필요한 경우에 사용됩니다.',
        icon: '&#128279;'
    }
};

// Histogram 기반 폴백 렌더링
function renderHistogramFallback(className, info) {
    // 힙 점유율 계산
    var retainedBytes = info.retainedBytes || 0;
    var heapPct = (typeof TOTAL_BYTES !== 'undefined' && TOTAL_BYTES > 0) ? (retainedBytes / TOTAL_BYTES * 100) : 0;

    // 클래스명 + 순위 뱃지
    var h = '<div style="margin-bottom:14px;padding:12px 14px;background:var(--bg);border-radius:8px;display:flex;align-items:flex-start;gap:10px">';
    h += '<div style="flex:1">';
    h += '<div style="font-size:11px;color:var(--text-secondary);text-transform:uppercase;letter-spacing:.5px;margin-bottom:4px">클래스명</div>';
    h += '<div style="font-size:14px;font-weight:600;color:var(--text);font-family:var(--mono);word-break:break-all">' + escHtml(className) + '</div>';
    h += '</div>';
    if (info.rank) {
        h += '<div style="flex-shrink:0;background:var(--primary);color:#fff;border-radius:12px;padding:4px 12px;font-size:12px;font-weight:700;white-space:nowrap">';
        h += 'Histogram #' + escHtml(info.rank);
        h += '</div>';
    }
    h += '</div>';

    // 클래스 부연설명
    var classDesc = CLASS_DESCRIPTIONS[className];
    if (classDesc) {
        h += '<div style="margin-bottom:14px;padding:12px 14px;background:#f0f9ff;border:1px solid #bae6fd;border-radius:8px">';
        h += '<div style="font-size:13px;color:#0c4a6e;line-height:1.6">';
        h += '<span style="margin-right:6px">' + (classDesc.icon || '&#128204;') + '</span>';
        h += '<strong>' + escHtml(className) + '</strong> &mdash; ' + classDesc.desc;
        if (classDesc.detail) {
            h += '<div style="margin-top:8px;padding-top:8px;border-top:1px solid #bae6fd;font-size:12px;color:#0369a1">';
            h += '&#128161; ' + classDesc.detail;
            h += '</div>';
        }
        h += '</div></div>';
    }

    // 메타 카드
    h += '<div class="cd-meta">';
    h += cdMetaCard('객체 수', info.objects);
    h += cdMetaCard('얕은 힙', formatBytesHuman(info.shallowHeap));
    h += cdMetaCard('보유 힙', formatBytesHuman(info.retainedHeap));
    if (heapPct > 0) {
        h += cdMetaCard('힙 점유율', heapPct.toFixed(2) + '%');
    }
    h += '</div>';

    // 힙 점유율 바
    if (heapPct > 0) {
        h += '<div style="margin-top:14px;padding:12px 14px;background:var(--bg);border-radius:8px">';
        h += '<div style="font-size:11px;color:var(--text-secondary);text-transform:uppercase;letter-spacing:.5px;margin-bottom:8px">전체 힙 대비 Retained Heap</div>';
        h += '<div style="background:#e5e7eb;border-radius:6px;height:22px;overflow:hidden;position:relative">';
        var barWidth = Math.min(heapPct, 100);
        var barColor = heapPct >= 30 ? '#ef4444' : heapPct >= 10 ? '#f59e0b' : '#3b82f6';
        h += '<div style="height:100%;width:' + barWidth + '%;background:' + barColor + ';border-radius:6px;transition:width .3s ease"></div>';
        h += '<div style="position:absolute;top:0;left:8px;line-height:22px;font-size:12px;font-weight:700;color:' + (heapPct >= 15 ? '#fff' : '#374151') + '">' + heapPct.toFixed(2) + '%</div>';
        h += '</div>';
        h += '</div>';
    }

    // 연관 Leak Suspect 검색
    var suspects = findRelatedLeakSuspects(className);
    if (suspects.length > 0) {
        h += '<div style="margin-top:14px;padding:14px;background:#fef2f2;border:1px solid #fecaca;border-radius:8px">';
        h += '<div style="font-size:12px;font-weight:700;color:#991b1b;margin-bottom:8px">&#9888; 관련 Leak Suspect</div>';
        suspects.forEach(function(s) {
            // S3-006: 값은 data-* 에(escHtml), 핸들러는 this.dataset 으로 읽는다 — JS 문자열 안에 넣지 않는다(FRONTEND.md 함정 112)
            h += '<div style="font-size:13px;color:#991b1b;padding:4px 0;cursor:pointer;text-decoration:underline" ';
            h += 'data-suspect-title="' + escHtml(s.title) + '" onclick="gotoLeakSuspectByTitle(this.dataset.suspectTitle)">';
            h += '&#8594; ' + escHtml(s.title);
            h += '</div>';
        });
        h += '</div>';
    }

    // Top Consumers에 존재하면 링크 표시
    var tcMatch = findClassInTopConsumers(className);
    if (tcMatch) {
        h += '<div style="margin-top:14px;padding:14px;background:#eff6ff;border:1px solid #bfdbfe;border-radius:8px">';
        h += '<div style="font-size:12px;font-weight:700;color:#1e40af;margin-bottom:6px">&#128204; Top Consumers 상세 분석 가능</div>';
        h += '<div style="font-size:13px;color:#1e40af;cursor:pointer;text-decoration:underline" ';
        // S3-006: 클래스명은 업로드한 힙 덤프가 정한다('·괄호 가능) — data-* 로만 넘긴다
        h += 'data-class-name="' + escHtml(className) + '" data-idx="' + escHtml(String(tcMatch.idx)) + '" ';
        h += 'onclick="gotoTopConsumerDetail(this.dataset.className, this.dataset.idx)">';
        h += '&#8594; Top Consumers에서 상세 분석 보기';
        h += '</div>';
        h += '</div>';
    }

    // 안내 메시지
    h += '<div style="margin-top:14px;padding:16px;background:#fffbeb;border:1px solid #fde68a;border-radius:8px;font-size:13px;color:#92400e">';
    h += '<strong>&#9432; 참고:</strong> 위 정보는 Class Histogram에서 가져온 기본 데이터입니다.';
    if (!tcMatch) {
        h += ' 이 클래스는 Top Components 리포트에 포함되어 있지 않아 상세 분석 데이터가 제한적입니다.';
    }
    h += '</div>';
    return h;
}

function switchCdTab(tab, btn) {
    var parsedView = document.getElementById('cdParsedView');
    var rawView = document.getElementById('cdRawView');
    var tabs = document.getElementById('cdTabs');

    // 탭 버튼 활성화
    for (var i = 0; i < tabs.children.length; i++) tabs.children[i].classList.remove('active');
    if (btn) btn.classList.add('active');

    if (tab === 'parsed') {
        parsedView.style.display = 'block';
        rawView.style.display = 'none';
    } else {
        parsedView.style.display = 'none';
        rawView.style.display = 'block';
        // Raw Data 최초 클릭 시 lazy 로드
        if (!_cdRawLoaded) {
            rawView.innerHTML = '<div style="text-align:center;padding:40px;color:var(--text-secondary)">원본 데이터 로딩 중...</div>';
            _cdRawLoaded = true;
            var url = '/report/' + encodeURIComponent(FILENAME) + '/component-detail?className=' + encodeURIComponent(_cdCurrentClass);
            if (_cdCurrentIdx !== undefined && _cdCurrentIdx !== null) url += '&index=' + _cdCurrentIdx;
            fetch(url)
                .then(function(r) { return r.ok ? r.text() : Promise.reject('Not found'); })
                .then(function(html) {
                    rawView.innerHTML = '<div class="mat-frame" style="max-height:none">' + html + '</div>';
                })
                .catch(function() {
                    rawView.innerHTML = '<div style="text-align:center;padding:20px;color:var(--text-secondary)">원본 데이터를 사용할 수 없습니다</div>';
                });
        }
    }
}

// ── MAT 영문 → 한국어 번역 사전 ──────────────────────────
var MAT_TITLE_MAP = {
    // 섹션 제목
    'Miscellaneous': '기타 분석',
    'Map Collision Ratios': '맵 충돌 비율',
    'Duplicate Strings': '중복 문자열',
    'Duplicate Classes': '중복 클래스',
    'Empty Collections': '빈 컬렉션',
    'Collection Fill Ratios': '컬렉션 채움 비율',
    'Zero-Length Arrays': '길이 0 배열',
    'Primitive Arrays with a Constant Value': '상수 값 원시 배열',
    'Array Fill Ratios': '배열 채움 비율',
    'Possible Memory Waste': '메모리 낭비 가능성',
    'Memory Waste': '메모리 낭비',
    'Possible Memory Leak': '메모리 누수 가능성',
    'Memory Leak': '메모리 누수',
    'Soft Reference Statistics': '소프트 참조 통계',
    'Weak Reference Statistics': '약한 참조 통계',
    'Phantom Reference Statistics': '팬텀 참조 통계',
    'Finalizer Statistics': 'Finalizer 통계',
    'Finalizer Summary': 'Finalizer 요약',
    'Class Histogram': '클래스 히스토그램',
    'Top Components': '상위 컴포넌트',
    'Table Of Contents': '목차',
    'Component Report': '컴포넌트 리포트',
    'Overview': '개요',
    'Details': '상세 정보',
    'Top Consumers': '상위 소비자',
    'Retained Set': '보유 집합',
    'Suspects': '의심 항목',
    'Leak Suspects': '누수 의심 항목',
    'System Overview': '시스템 개요',
    'Thread Overview': '스레드 개요',
    'Thread Details': '스레드 상세',
    'Description': '설명',
    'Shortest Paths To the Accumulation Point': '축적 지점까지의 최단 경로',
    'Accumulated Objects in Dominator Tree': '도미네이터 트리의 축적 객체',
    'Accumulated Objects by Class in Dominator Tree': '도미네이터 트리의 클래스별 축적 객체',
    'All Accumulated Objects by Class': '클래스별 전체 축적 객체'
};

var MAT_HEADER_MAP = {
    // 테이블 헤더
    'Class Name': '클래스명',
    'Objects': '객체 수',
    'Shallow Heap': '얕은 힙',
    'Retained Heap': '보유 힙',
    'Heap Size': '힙 크기',
    'Percentage': '비율',
    'Num Objects': '객체 수',
    'Used Heap Size': '사용 힙 크기',
    'Class': '클래스',
    'Name': '이름',
    'Value': '값',
    'Count': '개수',
    'Size': '크기',
    'Waste': '낭비',
    'Instances': '인스턴스',
    'Total': '합계',
    'Empty': '비어있음',
    'Non-Empty': '비어있지 않음',
    'Number of Objects': '객체 수',
    'Shallow Size': '얕은 크기',
    'Retained Size': '보유 크기',
    'Ref.Count': '참조 수',
    'Average': '평균',
    'Minimum': '최소',
    'Maximum': '최대',
    'Median': '중간값',
    'Standard Deviation': '표준편차',
    'Address': '주소',
    'Type': '유형',
    'Collection': '컬렉션',
    'Fill Ratio': '채움 비율',
    'Length': '길이',
    'Key': '키',
    'Collision Ratio': '충돌 비율',
    'Number of Collisions': '충돌 수',
    'Total Size': '총 크기',
    'Wasted Size': '낭비 크기'
};

// 자주 등장하는 MAT 영문 문구 → 한국어 패턴 매칭 (줄 단위)
var MAT_LINE_PATTERNS = [
    [/^Detected the following maps with collision ratios above (\d+)%:/i,
        function(m) { return '다음 맵에서 ' + m[1] + '% 이상의 충돌 비율이 감지되었습니다:'; }],
    [/^(\d[\d,]*)\s+instances?\s+of\s+([\w.$\[\]<>]+)\s+retain\s+>=?\s*([\d,]+)\s+bytes/i,
        function(m) { return m[2] + '의 인스턴스 ' + m[1] + '개가 ' + m[3] + ' 바이트 이상을 보유하고 있습니다'; }],
    [/^One\s+instance\s+of\s+([\w.$\[\]<>]+)\s+retain[s]?\s+>=?\s*([\d,]+)\s+bytes/i,
        function(m) { return m[1] + '의 인스턴스 1개가 ' + m[2] + ' 바이트를 보유하고 있습니다'; }],
    [/^(\d[\d,]*)\s+instances?\s+of\s+([\w.$\[\]<>]+)\s+retain\s+([\d,]+)\s+bytes/i,
        function(m) { return m[2] + '의 인스턴스 ' + m[1] + '개가 ' + m[3] + ' 바이트를 보유하고 있습니다'; }],
    [/^Table Of Contents$/i, function() { return '목차'; }],
    [/^Created by Eclipse Memory Analyzer$/i, function() { return 'Eclipse Memory Analyzer에 의해 생성됨'; }],
    [/^Created by (.+)$/i, function(m) { return m[1] + '에 의해 생성됨'; }],
    [/^The class(?:es)? (.+?) (is|are) loaded by (\d+) class loaders?/i,
        function(m) { return m[1] + ' 클래스가 ' + m[3] + '개의 클래스 로더에 의해 로드되었습니다'; }],
    [/^(\d[\d,]*)\s+instances\s+of\s+(.*?),\s+loaded by\s+(.*?),?\s+occupy\s+([\d,]+)\s+\(([\d.]+)%\)\s+bytes/i,
        function(m) { return m[3] + '에 의해 로드된 ' + m[2] + '의 인스턴스 ' + m[1] + '개가 ' + m[4] + ' 바이트(' + m[5] + '%)를 점유하고 있습니다'; }],
    [/^One\s+instance\s+of\s+(.*?),?\s+loaded by\s+(.*?),?\s+occup(?:y|ies)\s+([\d,]+)\s+\(([\d.]+)%\)\s+bytes/i,
        function(m) { return m[2] + '에 의해 로드된 ' + m[1] + '의 인스턴스 1개가 ' + m[3] + ' 바이트(' + m[4] + '%)를 점유하고 있습니다'; }],
    [/^These\s+(\d+)\s+instances?\s+are?\s+referenced\s+from\s+one\s+instance\s+of\s+([\w.$]+)/i,
        function(m) { return '이 인스턴스 ' + m[1] + '개는 ' + m[2] + '의 인스턴스 1개에서 참조됩니다'; }],
    [/^Biggest instances?:/i, function() { return '가장 큰 인스턴스:'; }],
    [/^The memory is accumulated in one instance of\s+(.*?)\s+loaded by\s+(.*?)(?:\s*@\s*0x[0-9a-fA-F]+)?$/i,
        function(m) { return '메모리가 ' + m[2] + '에 의해 로드된 ' + m[1] + '의 인스턴스 1개에 축적되어 있습니다'; }],
    [/^The memory is accumulated in\s+(.*?)\s+loaded by\s+(.*?)$/i,
        function(m) { return '메모리가 ' + m[2] + '에 의해 로드된 ' + m[1] + '에 축적되어 있습니다'; }],
    [/^Keywords$/i, function() { return '키워드'; }],
    [/^See stacktrace$/i, function() { return '스택트레이스 보기'; }],
    [/^Problem Suspect (\d+)$/i, function(m) { return '의심 항목 ' + m[1]; }],
    [/^Suspect (\d+)$/i, function(m) { return '의심 항목 ' + m[1]; }],
    [/^(\d[\d,]*)\s*×\s*(.*?)\s*\(([\d,]+)\s*bytes\)$/i,
        function(m) { return m[1] + ' × ' + m[2] + ' (' + m[3] + ' 바이트)'; }]
];

// 긴 문장 전체를 매칭하는 패턴 (줄 분리 전에 적용)
var MAT_SENTENCE_PATTERNS = [
    // Duplicate Strings — "Found N occurrences of X with at least M instances..."
    [/Found (\d[\d,]*) occurrences? of ([\w.$\[\]]+) with at least (\d[\d,]*) instances? having identical content\.\s*Total size is ([\d,]+) bytes\.\s*Top elements include:\s*/i,
        function(m) { return '동일한 내용을 가진 인스턴스가 ' + m[3] + '개 이상인 ' + m[2] + '가 ' + m[1] + '건 발견되었습니다. 총 크기는 ' + m[4] + ' 바이트입니다. 주요 항목: '; }],
    // "N × value (bytes)" 패턴 — 리스트 항목 및 인라인
    [/^(\d[\d,]*)\s*×\s*(.*?)\s*\(([\d,]+)\s*bytes\)$/i,
        function(m) { return m[1] + ' × ' + m[2] + ' (' + m[3] + ' 바이트)'; }],
    // Soft Reference Statistics
    [/A total of (\d[\d,]*) ([\w.$]+) objects have been found, which softly reference (\d[\d,]*) objects?\./i,
        function(m) { return '총 ' + m[1] + '개의 ' + m[2] + ' 객체가 발견되었으며, ' + m[3] + '개의 객체를 소프트 참조하고 있습니다.'; }],
    [/A total of (\d[\d,]*) ([\w.$]+) objects have been found, which softly reference no objects?\./i,
        function(m) { return '총 ' + m[1] + '개의 ' + m[2] + ' 객체가 발견되었으며, 소프트 참조하는 객체는 없습니다.'; }],
    // Weak Reference Statistics
    [/A total of (\d[\d,]*) ([\w.$]+) objects have been found, which weakly reference (\d[\d,]*) objects?\./i,
        function(m) { return '총 ' + m[1] + '개의 ' + m[2] + ' 객체가 발견되었으며, ' + m[3] + '개의 객체를 약한 참조하고 있습니다.'; }],
    [/A total of (\d[\d,]*) ([\w.$]+) objects have been found, which weakly reference no objects?\./i,
        function(m) { return '총 ' + m[1] + '개의 ' + m[2] + ' 객체가 발견되었으며, 약한 참조하는 객체는 없습니다.'; }],
    // Phantom Reference Statistics
    [/A total of (\d[\d,]*) ([\w.$]+) objects have been found, which phantom reference (\d[\d,]*) objects?\./i,
        function(m) { return '총 ' + m[1] + '개의 ' + m[2] + ' 객체가 발견되었으며, ' + m[3] + '개의 객체를 팬텀 참조하고 있습니다.'; }],
    // "No objects totalling X B are retained (kept alive) only via soft/weak references."
    [/No objects totalling ([\d,]+ \w+) are retained \(kept alive\) only via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[2]==='soft'?'소프트':m[2]==='weak'?'약한':'팬텀'; return t + ' 참조만으로 유지(alive)되는 객체는 없습니다 (총 ' + m[1] + ').'; }],
    // "N objects totalling X unit are retained (kept alive) only via soft/weak references." — 실제 MAT 출력 포맷
    [/(\d[\d,]*) objects totalling ([\d,.]+ \w+) are retained \(kept alive\) only via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[3]==='soft'?'소프트':m[3]==='weak'?'약한':'팬텀'; return t + ' 참조만으로 유지(alive)되는 객체가 ' + m[1] + '개 있습니다 (총 ' + m[2] + ').'; }],
    [/([\d,]+ \w+) of objects are retained \(kept alive\) only via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[2]==='soft'?'소프트':m[2]==='weak'?'약한':'팬텀'; return t + ' 참조만으로 유지(alive)되는 객체가 ' + m[1] + ' 있습니다.'; }],
    // "No objects totalling X B are softly/weakly referenced and also strongly retained..."
    [/No objects totalling ([\d,]+ \w+) are (softly|weakly) referenced and also strongly retained \(kept alive\) via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[3]==='soft'?'소프트':m[3]==='weak'?'약한':'팬텀'; var r = m[2]==='softly'?'소프트':'약한'; return r + ' 참조되면서 ' + t + ' 참조를 통해 강하게 유지(alive)되는 객체는 없습니다 (총 ' + m[1] + ').'; }],
    // "N objects totalling X unit are softly/weakly referenced and also strongly retained..." — 실제 MAT 출력 포맷
    [/(\d[\d,]*) objects totalling ([\d,.]+ \w+) are (softly|weakly) referenced and also strongly retained \(kept alive\) via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[4]==='soft'?'소프트':m[4]==='weak'?'약한':'팬텀'; var r = m[3]==='softly'?'소프트':'약한'; return r + ' 참조되면서 ' + t + ' 참조를 통해 강하게 유지(alive)되는 객체가 ' + m[1] + '개 있습니다 (총 ' + m[2] + ').'; }],
    // "One object totalling X unit are softly/weakly referenced and also strongly retained..." — 단수형 (1 개) 변형
    [/One object totalling ([\d,.]+ \w+) (?:is|are) (softly|weakly) referenced and also strongly retained \(kept alive\) via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[3]==='soft'?'소프트':m[3]==='weak'?'약한':'팬텀'; var r = m[2]==='softly'?'소프트':'약한'; return r + ' 참조되면서 ' + t + ' 참조를 통해 강하게 유지(alive)되는 객체가 1개 있습니다 (총 ' + m[1] + ').'; }],
    // "One object totalling X unit is retained (kept alive) only via soft/weak/phantom references." — 단수형 (only via) 변형
    [/One object totalling ([\d,.]+ \w+) (?:is|are) retained \(kept alive\) only via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[2]==='soft'?'소프트':m[2]==='weak'?'약한':'팬텀'; return t + ' 참조만으로 유지(alive)되는 객체가 1개 있습니다 (총 ' + m[1] + ').'; }],
    [/([\d,]+ \w+) of objects are (softly|weakly) referenced and also strongly retained \(kept alive\) via (soft|weak|phantom) references\./ig,
        function(m) { var t = m[3]==='soft'?'소프트':m[3]==='weak'?'약한':'팬텀'; var r = m[2]==='softly'?'소프트':'약한'; return r + ' 참조되면서 ' + t + ' 참조를 통해 강하게 유지(alive)되는 객체가 ' + m[1] + ' 있습니다.'; }],
    // "Possible Memory Leak" — 라벨 (위 retained 문장 앞에 자주 등장)
    [/Possible Memory Leak/ig,
        function() { return '잠재적 메모리 누수'; }],
    // Reference type component-keep statements (Soft/Weak/Phantom References)
    [/Component does not keep (Soft|Weak|Phantom) References alive\./ig,
        function(m) { var t = m[1].toLowerCase()==='soft'?'소프트':m[1].toLowerCase()==='weak'?'약한':'팬텀'; return '이 컴포넌트는 ' + t + ' 참조를 유지(alive)하지 않습니다.'; }],
    // Finalizer
    [/Component does not keep objects? with Finalizer methods? alive\./i,
        function() { return '이 컴포넌트는 Finalizer 메서드를 가진 객체를 유지(alive)하지 않습니다.'; }],
    [/A total of (\d[\d,]*) objects with finalizers? have been found\./i,
        function(m) { return 'Finalizer를 가진 객체가 총 ' + m[1] + '개 발견되었습니다.'; }],
    [/A total of (\d[\d,]*) objects? implement the finalize method\./i,
        function(m) { return '총 ' + m[1] + '개의 객체가 finalize 메서드를 구현하고 있습니다.'; }],
    [/Heap dump contains no java\.lang\.ref\.Finalizer objects?\.\s*IBM VMs implement Finalizer differently and are currently not supported by this report\./i,
        function() { return '힙 덤프에 java.lang.ref.Finalizer 객체가 없습니다. IBM VM 은 Finalizer 를 다르게 구현하며, 본 리포트에서는 현재 지원되지 않습니다.'; }],
    [/Heap dump contains no java\.lang\.ref\.Finalizer objects?\./i,
        function() { return '힙 덤프에 java.lang.ref.Finalizer 객체가 없습니다.'; }],
    [/IBM VMs implement Finalizer differently and are currently not supported by this report\./i,
        function() { return 'IBM VM 은 Finalizer 를 다르게 구현하며, 본 리포트에서는 현재 지원되지 않습니다.'; }],
    // Map collision ratios
    [/No maps found with collision ratios greater than (\d+)%\./i,
        function(m) { return '충돌 비율이 ' + m[1] + '%를 초과하는 맵이 발견되지 않았습니다.'; }],
    [/Detected the following maps with collision ratios greater than (\d+)%:/i,
        function(m) { return '충돌 비율이 ' + m[1] + '%를 초과하는 다음 맵이 발견되었습니다:'; }],
    // Collection fill ratios
    [/Detected the following collections with fill ratios below (\d+)%:/i,
        function(m) { return '채움 비율이 ' + m[1] + '% 미만인 다음 컬렉션이 발견되었습니다:'; }],
    [/Detected the following arrays with fill ratios below (\d+)%:/i,
        function(m) { return '채움 비율이 ' + m[1] + '% 미만인 다음 배열이 발견되었습니다:'; }],
    // "211 instances of java.util.HashMap retain >= 4,045,896 bytes."
    [/(\d[\d,]*) instances? of ([\w.$]+) retain >= ([\d,]+) bytes\./ig,
        function(m) { return m[2] + ' 인스턴스 ' + m[1] + '개가 ' + m[3] + ' 바이트 이상을 유지하고 있습니다.'; }],
    // Empty collections / duplicate strings
    [/No excessive duplicate strings found\./i,
        function() { return '과도한 중복 문자열이 발견되지 않았습니다.'; }],
    [/No suspicious empty collections found\./i,
        function() { return '의심스러운 빈 컬렉션이 발견되지 않았습니다.'; }],
    [/No excessive usage of empty collections found\./i,
        function() { return '빈 컬렉션의 과도한 사용이 발견되지 않았습니다.'; }],
    [/No suspicious collection fill ratios found\./i,
        function() { return '의심스러운 컬렉션 채움 비율이 발견되지 않았습니다.'; }],
    [/No serious amount of collections with low fill ratios found\./i,
        function() { return '낮은 채움 비율을 가진 컬렉션이 심각한 수준으로 발견되지 않았습니다.'; }],
    [/No suspicious zero-length arrays found\./i,
        function() { return '의심스러운 길이 0 배열이 발견되지 않았습니다.'; }],
    [/No excessive usage of zero-length arrays found\./i,
        function() { return '길이 0 배열의 과도한 사용이 발견되지 않았습니다.'; }],
    [/No suspicious array fill ratios found\./i,
        function() { return '의심스러운 배열 채움 비율이 발견되지 않았습니다.'; }],
    [/No serious amount of arrays with low fill ratios found\./i,
        function() { return '낮은 채움 비율을 가진 배열이 심각한 수준으로 발견되지 않았습니다.'; }],
    [/No suspicious primitive arrays with constant values found\./i,
        function() { return '의심스러운 상수 값 원시 배열이 발견되지 않았습니다.'; }],
    [/No excessive usage of primitive arrays with a constant value found\./i,
        function() { return '상수 값 원시 배열의 과도한 사용이 발견되지 않았습니다.'; }],
    // MAT 리포트 footer (Table Of Contents / Created by Eclipse Memory Analyzer) — 본문 inline 등장 시 제거.
    // 표시 가치가 없고 단락 끝에 붙어 시각적 노이즈만 유발.
    // (단독 라인 형태는 MAT_LINE_PATTERNS 의 ^Table Of Contents$ / ^Created by Eclipse... 규칙이 별도 처리)
    [/Table Of Contents\s+Created by Eclipse Memory Analyzer/ig,
        function() { return ''; }],
    [/Created by Eclipse Memory Analyzer/ig,
        function() { return ''; }],
    [/Table Of Contents/ig,
        function() { return ''; }]
];

function trTitle(title) {
    if (!title) return '';
    if (MAT_TITLE_MAP[title]) return MAT_TITLE_MAP[title];
    // 부분 매칭: "Duplicate Strings" 같은 키가 포함된 경우
    for (var k in MAT_TITLE_MAP) {
        if (title === k) return MAT_TITLE_MAP[k];
    }
    return title;
}

function trHeader(header) {
    if (!header) return '';
    if (MAT_HEADER_MAP[header]) return MAT_HEADER_MAP[header];
    return header;
}

function decodeHtmlEntities(s) {
    return s.replace(/&gt;/g, '>').replace(/&lt;/g, '<').replace(/&amp;/g, '&')
            .replace(/&#61;/g, '=').replace(/&#62;/g, '>').replace(/&#60;/g, '<')
            .replace(/&#34;/g, '"').replace(/&quot;/g, '"').replace(/&#39;/g, "'");
}

function trText(text) {
    if (!text) return '';
    // HTML 엔티티 디코딩
    text = decodeHtmlEntities(text);

    // 1) 문장 단위 패턴 매칭 (전체 텍스트에 대해 반복 적용)
    for (var i = 0; i < MAT_SENTENCE_PATTERNS.length; i++) {
        var pat = MAT_SENTENCE_PATTERNS[i][0];
        var fn = MAT_SENTENCE_PATTERNS[i][1];
        // global 플래그가 있으면 replaceAll, 아니면 단일 매칭
        if (pat.global) {
            text = text.replace(pat, function() {
                var args = Array.prototype.slice.call(arguments);
                return fn(args);
            });
        } else {
            var m = text.match(pat);
            if (m) {
                text = text.replace(pat, fn(m));
            }
        }
    }

    // 2) 줄 단위 패턴 매칭
    var lines = text.split('\n');
    var result = [];
    for (var li = 0; li < lines.length; li++) {
        var line = lines[li];
        var prefix = '';
        var content = line;
        if (line.indexOf('- ') === 0) {
            prefix = '- ';
            content = line.substring(2);
        }
        var translated = false;
        for (var j = 0; j < MAT_LINE_PATTERNS.length; j++) {
            var lm = content.match(MAT_LINE_PATTERNS[j][0]);
            if (lm) {
                result.push(prefix + MAT_LINE_PATTERNS[j][1](lm));
                translated = true;
                break;
            }
        }
        if (!translated) result.push(line);
    }
    // blanked 패턴(e.g. MAT footer) 제거 후 남은 다중 공백/끝 공백 정돈
    return result.join('\n').replace(/[ \t]{2,}/g, ' ').replace(/[ \t]+(\n|$)/g, '$1');
}

// 섹션 트리에서 경고/오류 수 집계
function countSectionSeverities(sections) {
    var result = { warnings: 0, errors: 0, total: 0 };
    if (!sections) return result;
    for (var i = 0; i < sections.length; i++) {
        result.total++;
        if (sections[i].severity === 'warning') result.warnings++;
        if (sections[i].severity === 'error') result.errors++;
        if (sections[i].children && sections[i].children.length > 0) {
            var sub = countSectionSeverities(sections[i].children);
            result.warnings += sub.warnings;
            result.errors += sub.errors;
            result.total += sub.total;
        }
    }
    return result;
}

// 분석 요약 텍스트 생성
function generateAnalysisSummary(data, className, heapPct, severities, histInfo, suspects) {
    var points = [];

    // 힙 점유율 기반 평가
    if (heapPct >= 30) {
        points.push('&#9888; 이 컴포넌트는 전체 힙의 <strong>' + heapPct.toFixed(1) + '%</strong>를 차지하고 있어 <strong>주요 메모리 소비자</strong>입니다. 메모리 최적화가 필요할 수 있습니다.');
    } else if (heapPct >= 10) {
        points.push('&#128313; 전체 힙의 <strong>' + heapPct.toFixed(1) + '%</strong>를 차지하며, 상당한 메모리를 사용하고 있습니다.');
    } else if (heapPct > 0) {
        points.push('&#9989; 전체 힙의 <strong>' + heapPct.toFixed(1) + '%</strong>를 차지하며, 정상 범위 내입니다.');
    }

    // 경고/오류
    if (severities.errors > 0) {
        points.push('&#128308; MAT 분석에서 <strong>' + severities.errors + '건의 오류</strong>가 감지되었습니다. 아래 섹션을 확인하세요.');
    }
    if (severities.warnings > 0) {
        points.push('&#128992; MAT 분석에서 <strong>' + severities.warnings + '건의 경고</strong>가 발견되었습니다.');
    }

    // Leak Suspect 연관
    if (suspects.length > 0) {
        points.push('&#128270; 이 클래스가 <strong>' + suspects.length + '개의 Leak Suspect</strong>에서 언급되고 있습니다 — 메모리 누수 가능성을 검토하세요.');
    }

    // Histogram 연동
    if (histInfo) {
        points.push('&#128202; Histogram 기준 <strong>#' + histInfo.rank + '위</strong>, 객체 수 <strong>' + histInfo.objects + '</strong>, Shallow Heap <strong>' + histInfo.shallowHeap + '</strong>');
    }

    // 객체 수 대비 크기 비율 (metadata 기반)
    if (data.metadata && data.metadata.objectCount > 0 && data.metadata.sizeBytes > 0) {
        var avgObjSize = data.metadata.sizeBytes / data.metadata.objectCount;
        if (avgObjSize > 1048576) {
            points.push('&#128200; 객체당 평균 크기가 <strong>' + (avgObjSize / 1048576).toFixed(1) + ' MB</strong>로, 대형 객체가 포함되어 있습니다.');
        } else if (data.metadata.objectCount > 100000) {
            points.push('&#128200; 객체 수가 <strong>' + formatNum(data.metadata.objectCount) + '</strong>개로 매우 많습니다. 객체 풀링이나 캐시 정리를 검토하세요.');
        }
    }

    return points;
}

function renderParsedDetail(data) {
    var h = '';
    var className = _cdCurrentClass || (data.className || '');

    // 클래스 부연설명
    var classDesc = CLASS_DESCRIPTIONS[className];
    if (classDesc) {
        h += '<div style="margin-bottom:14px;padding:12px 14px;background:#f0f9ff;border:1px solid #bae6fd;border-radius:8px">';
        h += '<div style="font-size:13px;color:#0c4a6e;line-height:1.6">';
        h += '<span style="margin-right:6px">' + (classDesc.icon || '&#128204;') + '</span>';
        h += '<strong>' + escHtml(className) + '</strong> &mdash; ' + classDesc.desc;
        if (classDesc.detail) {
            h += '<div style="margin-top:8px;padding-top:8px;border-top:1px solid #bae6fd;font-size:12px;color:#0369a1">';
            h += '&#128161; ' + classDesc.detail;
            h += '</div>';
        }
        h += '</div></div>';
    }

    // 메타데이터 카드
    // Top Consumers 테이블의 MAT 기준 퍼센트를 우선 사용 (정확한 dominator 분석 값)
    var tcInfo = findClassInTopConsumers(className);
    var heapPct = (tcInfo && tcInfo.pct > 0) ? tcInfo.pct : 0;
    var retainedSize = (tcInfo && tcInfo.size > 0) ? tcInfo.size : 0;

    if (data.metadata) {
        var m = data.metadata;
        // Top Consumers에 없는 경우에만 metadata.sizeBytes로 폴백
        if (heapPct === 0 && typeof TOTAL_BYTES !== 'undefined' && TOTAL_BYTES > 0 && m.sizeBytes > 0) {
            heapPct = m.sizeBytes / TOTAL_BYTES * 100;
        }
        h += '<div class="cd-meta">';
        h += cdMetaCard('크기', m.sizeDisplay || '-');
        if (retainedSize > 0) {
            h += cdMetaCard('Retained Heap', formatBytesHuman(String(retainedSize)));
        }
        h += cdMetaCard('클래스 수', formatNum(m.classCount));
        h += cdMetaCard('객체 수', formatNum(m.objectCount));
        h += cdMetaCard('클래스 로더', m.classLoader || '-');
        if (heapPct > 0) {
            h += cdMetaCard('힙 점유율', heapPct.toFixed(2) + '%');
        }
        h += '</div>';

        // 힙 점유율 바
        if (heapPct > 0) {
            h += '<div style="margin:10px 0 14px;padding:0 2px">';
            var barWidth = Math.min(heapPct, 100);
            var barColor = heapPct >= 30 ? '#ef4444' : heapPct >= 10 ? '#f59e0b' : '#3b82f6';
            h += '<div style="background:#e5e7eb;border-radius:6px;height:20px;overflow:hidden;position:relative">';
            h += '<div style="height:100%;width:' + barWidth + '%;background:' + barColor + ';border-radius:6px;transition:width .3s ease"></div>';
            h += '<div style="position:absolute;top:0;left:8px;line-height:20px;font-size:11px;font-weight:700;color:' + (heapPct >= 15 ? '#fff' : '#374151') + '">전체 힙의 ' + heapPct.toFixed(2) + '%</div>';
            h += '</div></div>';
        }
    }

    // 요약 카드 생성
    var severities = countSectionSeverities(data.sections);
    var histInfo = findClassInHistogram(className);
    var suspects = findRelatedLeakSuspects(className);
    var summaryPoints = generateAnalysisSummary(data, className, heapPct, severities, histInfo, suspects);

    if (summaryPoints.length > 0) {
        var summaryBg = severities.errors > 0 ? '#fef2f2' : (severities.warnings > 0 || heapPct >= 30) ? '#fffbeb' : '#f0fdf4';
        var summaryBorder = severities.errors > 0 ? '#fecaca' : (severities.warnings > 0 || heapPct >= 30) ? '#fde68a' : '#bbf7d0';
        var summaryColor = severities.errors > 0 ? '#991b1b' : (severities.warnings > 0 || heapPct >= 30) ? '#92400e' : '#166534';
        h += '<div style="margin-bottom:14px;padding:14px;background:' + summaryBg + ';border:1px solid ' + summaryBorder + ';border-radius:8px">';
        h += '<div style="font-size:12px;font-weight:700;color:' + summaryColor + ';margin-bottom:8px;text-transform:uppercase;letter-spacing:.5px">&#128221; 분석 요약</div>';
        h += '<ul style="margin:0;padding-left:20px;list-style:none">';
        for (var sp = 0; sp < summaryPoints.length; sp++) {
            h += '<li style="font-size:13px;color:' + summaryColor + ';line-height:1.8;padding:2px 0">' + summaryPoints[sp] + '</li>';
        }
        h += '</ul>';

        // Leak Suspect 링크
        if (suspects.length > 0) {
            h += '<div style="margin-top:10px;padding-top:10px;border-top:1px solid ' + summaryBorder + '">';
            suspects.forEach(function(s) {
                h += '<div style="font-size:12px;color:' + summaryColor + ';padding:3px 0;cursor:pointer;text-decoration:underline" ';
                h += 'data-suspect-title="' + escHtml(s.title) + '" onclick="gotoLeakSuspectByTitle(this.dataset.suspectTitle)">';
                h += '&#128270; Leak Suspect로 이동: ' + escHtml(s.title);
                h += '</div>';
            });
            h += '</div>';
        }
        h += '</div>';
    }

    // 섹션 (전역 인덱스 카운터로 고유 ID 보장)
    _cdSectionIdx = 0;
    if (data.sections && data.sections.length > 0) {
        for (var i = 0; i < data.sections.length; i++) {
            h += renderCdSection(data.sections[i], true, 0); // 최상위는 기본 열림
        }
    }

    if (!h) h = '<div style="text-align:center;padding:30px;color:var(--text-secondary)">파싱된 데이터가 없습니다</div>';
    return h;
}

// 메타 카드 부연설명 사전
var META_HELP = {
    '크기': '이 클래스 로더가 로드한 모든 클래스와 객체의 총 크기입니다. 다른 컴포넌트와 공유되는 객체도 포함되어 Retained Heap보다 클 수 있습니다.',
    'Retained Heap': '이 컴포넌트가 GC root에서 독점적으로 보유(retain)하는 힙 크기입니다. 이 컴포넌트가 해제되면 실제로 회수되는 메모리량입니다.',
    '클래스 수': '이 컴포넌트에 포함된 Java 클래스의 수입니다.',
    '객체 수': '이 컴포넌트에 속한 객체 인스턴스의 총 수입니다. 수가 매우 많다면 객체 생성 최적화를 검토할 수 있습니다.',
    '클래스 로더': '이 컴포넌트의 클래스를 로드한 ClassLoader입니다. <system class loader>는 JVM 부트스트랩/시스템 클래스 로더를 의미합니다.',
    '힙 점유율': '전체 힙 메모리 대비 이 컴포넌트의 Retained Heap 비율입니다. MAT의 dominator 분석 기준으로 계산됩니다.',
    '얕은 힙': 'Shallow Heap — 객체 헤더와 필드가 차지하는 메모리입니다. 참조하는 다른 객체의 크기는 포함하지 않습니다.',
    '보유 힙': 'Retained Heap — 이 객체가 GC되면 함께 회수되는 전체 메모리입니다. 객체 자체 + 이 객체만이 유일하게 참조하는 다른 객체들의 크기를 포함합니다.'
};

function escAttr(s) {
    if (!s) return '';
    return s.replace(/&/g,'&amp;').replace(/"/g,'&quot;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
}

function toggleMetaHelp(btn) {
    var wasOpen = btn._cdHelpOpen;
    // 다른 모든 팝업 닫기
    document.querySelectorAll('.cd-help-popup').forEach(function(p) { p.remove(); });
    document.querySelectorAll('.cd-help-btn').forEach(function(b) { b._cdHelpOpen = false; });
    // 같은 버튼이면 토글 (닫기만)
    if (wasOpen) return;
    // 새 팝업 생성 (body에 추가하여 overflow 영향 없음)
    var popup = document.createElement('div');
    popup.className = 'cd-help-popup';
    popup.textContent = btn.getAttribute('data-help');
    document.body.appendChild(popup);
    btn._cdHelpOpen = true;
    // 버튼 위치 기준으로 팝업 배치
    var rect = btn.getBoundingClientRect();
    var popupW = 240;
    var popupH = popup.offsetHeight;
    var spaceBelow = window.innerHeight - rect.bottom;
    var showBelow = spaceBelow > popupH + 16;
    // 모달 박스의 실제 경계를 기준으로 사용 (모달 내부일 경우)
    var modalBox = btn.closest('.modal-box');
    var rightBound = window.innerWidth;
    var leftBound = 0;
    if (modalBox) {
        var modalRect = modalBox.getBoundingClientRect();
        rightBound = modalRect.right;
        leftBound = modalRect.left;
    }
    // 수평 위치: 버튼 중앙 기준, 모달/화면 밖으로 안 나가도록 보정
    var btnCenter = rect.left + rect.width / 2;
    var left = btnCenter - popupW / 2;
    if (left < leftBound + 8) left = leftBound + 8;
    if (left + popupW > rightBound - 8) left = rightBound - popupW - 8;
    if (showBelow) {
        popup.style.top = (rect.bottom + 8) + 'px';
        popup.classList.add('arrow-top');
    } else {
        popup.style.top = (rect.top - popupH - 8) + 'px';
        popup.classList.add('arrow-bottom');
    }
    popup.style.left = left + 'px';
    // 화살표 DOM 요소 추가 (버튼 중심에 맞춤)
    var arrow = document.createElement('div');
    arrow.className = 'cd-help-arrow';
    var arrowPos = btnCenter - left - 6;
    arrowPos = Math.max(10, Math.min(arrowPos, popupW - 22));
    arrow.style.left = arrowPos + 'px';
    popup.appendChild(arrow);
    // 외부 클릭 또는 스크롤 시 닫기
    var cleanup = function() {
        popup.remove();
        btn._cdHelpOpen = false;
        document.removeEventListener('click', closeHandler, true);
        var scrollTarget = document.getElementById('componentDetailBody');
        if (scrollTarget) scrollTarget.removeEventListener('scroll', cleanup);
    };
    var closeHandler = function(e) {
        if (!popup.contains(e.target) && e.target !== btn) cleanup();
    };
    setTimeout(function() {
        document.addEventListener('click', closeHandler, true);
        var scrollTarget = document.getElementById('componentDetailBody');
        if (scrollTarget) scrollTarget.addEventListener('scroll', cleanup, { once: true });
    }, 0);
}

function cdMetaCard(label, value) {
    var help = META_HELP[label];
    var helpBtn = help ? ' <button class="cd-help-btn" onclick="event.stopPropagation();toggleMetaHelp(this)" data-help="' + escAttr(help) + '">?</button>' : '';
    return '<div class="cd-meta-card"><div class="cd-meta-label">' + escHtml(label) + helpBtn + '</div><div class="cd-meta-value">' + escHtml(value) + '</div></div>';
}

var _cdSectionIdx = 0;

function renderCdSection(sec, defaultOpen, depth) {
    var idx = _cdSectionIdx++;
    var hasChildren = sec.children && sec.children.length > 0;
    var indent = depth > 0 ? ' style="margin-left:' + (depth * 8) + 'px"' : '';

    var h = '<div class="cd-section"' + indent + '>';
    // 헤더
    h += '<div class="cd-section-hdr" onclick="toggleCdSection(' + idx + ')">';
    h += '<span class="cd-arrow' + (defaultOpen ? ' open' : '') + '" id="cdArrow' + idx + '">&#9654;</span> ';
    if (sec.severity === 'warning') h += '<span class="cd-badge cd-badge-warning">경고</span> ';
    if (sec.severity === 'error') h += '<span class="cd-badge cd-badge-error">오류</span> ';
    h += escHtml(trTitle(sec.title) || '섹션');
    if (hasChildren) h += ' <span style="color:var(--text-secondary);font-size:11px;font-weight:400">(' + sec.children.length + ')</span>';
    h += '</div>';

    // 본문
    h += '<div class="cd-section-body' + (defaultOpen ? ' open' : '') + '" id="cdBody' + idx + '">';

    // 자체 콘텐츠
    if (sec.description) {
        h += '<div class="cd-text" style="margin-bottom:10px">' + escHtml(trText(sec.description)) + '</div>';
    }

    if (sec.type === 'TABLE' && sec.tables) {
        for (var t = 0; t < sec.tables.length; t++) {
            h += renderCdTable(sec.tables[t]);
        }
    } else if (sec.type === 'TEXT' && sec.textContent) {
        var text = trText(sec.textContent);
        var lines = text.split('\n');
        var hasList = false;
        var textPart = '';
        var listItems = [];
        for (var li = 0; li < lines.length; li++) {
            if (lines[li].indexOf('- ') === 0) {
                hasList = true;
                listItems.push(lines[li].substring(2));
            } else {
                textPart += (textPart ? ' ' : '') + lines[li];
            }
        }
        if (textPart) h += '<div class="cd-text">' + escHtml(textPart) + '</div>';
        if (hasList) {
            h += '<ul class="cd-list">';
            for (var li2 = 0; li2 < listItems.length; li2++) {
                h += '<li>' + escHtml(listItems[li2]) + '</li>';
            }
            h += '</ul>';
        }
    }

    // 하위 섹션 재귀 렌더링
    if (hasChildren) {
        h += '<div style="margin-top:8px">';
        for (var ci = 0; ci < sec.children.length; ci++) {
            h += renderCdSection(sec.children[ci], false, depth + 1);
        }
        h += '</div>';
    }

    h += '</div></div>';
    return h;
}

function renderCdTable(tbl) {
    if (!tbl || !tbl.headers || tbl.headers.length === 0) return '';
    var h = '<table class="cd-table"><thead><tr>';
    for (var i = 0; i < tbl.headers.length; i++) {
        var align = (tbl.rightAligned && tbl.rightAligned[i]) ? ' class="num"' : '';
        h += '<th' + align + '>' + escHtml(trHeader(tbl.headers[i])) + '</th>';
    }
    h += '</tr></thead><tbody>';
    if (tbl.rows) {
        var maxRows = Math.min(tbl.rows.length, 100);
        for (var r = 0; r < maxRows; r++) {
            h += '<tr>';
            for (var c = 0; c < tbl.rows[r].length && c < tbl.headers.length; c++) {
                var align2 = (tbl.rightAligned && tbl.rightAligned[c]) ? ' class="num"' : '';
                h += '<td' + align2 + '>' + escHtml(tbl.rows[r][c]) + '</td>';
            }
            h += '</tr>';
        }
        if (tbl.rows.length > 100) {
            h += '<tr><td colspan="' + tbl.headers.length + '" style="text-align:center;color:var(--text-secondary);font-size:12px">... ' + (tbl.rows.length - 100) + '개 행 추가 (전체 보기는 원본 데이터 탭 사용)</td></tr>';
        }
    }
    h += '</tbody></table>';
    return h;
}

function toggleCdSection(idx) {
    var body = document.getElementById('cdBody' + idx);
    var arrow = document.getElementById('cdArrow' + idx);
    if (body.classList.contains('open')) {
        body.classList.remove('open');
        arrow.classList.remove('open');
    } else {
        body.classList.add('open');
        arrow.classList.add('open');
    }
}

function formatNum(n) {
    if (n === null || n === undefined) return '-';
    return n.toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',');
}

// escHtml → Common.escHtml (common.js). 기존 textContent 버전은 `"` `'` 미처리 → Common 은 5 문자 escape 로 강화.
var escHtml = Common.escHtml;

function closeComponentDetail() {
    document.getElementById('componentDetailModal').classList.remove('open');
    document.querySelectorAll('.cd-help-popup').forEach(function(p) { p.remove(); });
}

function showReanalyzeModal() {
    document.getElementById('reanalyzeModal').classList.add('open');
}
function closeReanalyzeModal() {
    document.getElementById('reanalyzeModal').classList.remove('open');
}
function doReanalyze() {
    closeReanalyzeModal();
    var f = document.createElement('form');
    f.method = 'POST'; f.action = '/analyze/rerun/' + encodeURIComponent(FILENAME); f.style.display = 'none';
    Common.appendCsrfToForm(f);
    document.body.appendChild(f); f.submit();
}

// ── Download File Modal ───────────────────────────────
function showDownloadModal() {
    document.getElementById('dlModal').classList.add('open');
}
function closeDlModal() {
    document.getElementById('dlModal').classList.remove('open');
}
function doDlFile() {
    closeDlModal();
    // Common.downloadFile — 세션 만료·삭제된 파일·DB 장애를 화면 이동 없이 알린다(함정 71).
    // 이 페이지는 common.css 를 싣지 않아 Common.toast 가 보이지 않으므로 alert 를 쓴다
    Common.downloadFile('/download/' + encodeURIComponent(FILENAME), { fallbackName: FILENAME })
        .catch(function(e) {
            if (e.sessionExpired) { alert(e.message); window.location.href = '/login'; return; }
            alert('다운로드 실패: ' + e.message);
        });
}

// ── CSV Export ────────────────────────────────────────
function exportCSV() {
    if (!OBJ_NAMES || OBJ_NAMES.length === 0) { alert('No data to export'); return; }
    var csvFilename = FILENAME.replace(/\.[^.]+$/, '') + '_top_objects.csv';
    document.getElementById('csvModalFilename').textContent = csvFilename;
    document.getElementById('csvModalRows').textContent = OBJ_NAMES.length;
    document.getElementById('csvModal').classList.add('open');
}
function closeCsvModal() {
    document.getElementById('csvModal').classList.remove('open');
}
function doExportCSV() {
    closeCsvModal();
    var csv = 'Rank,Class Name,Objects,Retained Heap (bytes),% of Heap\n';
    for (var i = 0; i < OBJ_NAMES.length; i++) {
        csv += (i+1) + ',"' + OBJ_NAMES[i].replace(/"/g,'""') + '",' + OBJ_COUNTS[i] + ',' + OBJ_SIZES[i] + ',' + OBJ_PCTS[i].toFixed(2) + '\n';
    }
    var blob = new Blob([csv], {type:'text/csv'});
    var url = URL.createObjectURL(blob);
    var a = document.createElement('a');
    a.href = url; a.download = FILENAME.replace(/\.[^.]+$/, '') + '_top_objects.csv';
    a.click(); URL.revokeObjectURL(url);
}

// ── Charts ────────────────────────────────────────────
(function initCharts() {
    if (typeof TOTAL_BYTES === 'undefined' || (USED_BYTES === 0 && FREE_BYTES === 0 && OBJ_NAMES.length === 0)) return;

    // 브라우저가 로딩 스피너를 먼저 페인트한 뒤 차트를 렌더링하도록 한 프레임 양보
    requestAnimationFrame(function() {

    // ── Stacked Bar (Top Objects breakdown) ──
    buildStackedBar();

    // ── Pie Chart (MAT Style: Top Objects + Others) ──
    var pieCtx = document.getElementById('pieChart');
    if (pieCtx && OBJ_NAMES.length > 0) {
        var pieLabels = OBJ_NAMES.slice(0, 8).map(function(n) {
            var parts = n.split('.');
            var s = parts[parts.length-1] || n;
            return s.length > 28 ? s.slice(0,28) + '...' : s;
        });
        var pieSizes = OBJ_SIZES.slice(0, 8);
        var othersSize = TOTAL_BYTES - pieSizes.reduce(function(a,b){return a+b;}, 0);
        if (othersSize > 0) { pieLabels.push('Others'); pieSizes.push(othersSize); }

        var pieColors = ['#2563eb','#3b82f6','#60a5fa','#93c5fd','#0891b2','#06b6d4','#0d9488','#10b981','#d1d5db'];
        var pieClassCount = Math.min(OBJ_NAMES.length, 8);

        new Chart(pieCtx, {
            type: 'pie',
            data: { labels: pieLabels, datasets: [{ data: pieSizes, backgroundColor: pieColors, borderColor: '#fff', borderWidth: 2, hoverOffset: 8 }] },
            options: {
                responsive: true, maintainAspectRatio: true,
                onClick: function(evt, elements) {
                    if (!elements || elements.length === 0) return;
                    var idx = elements[0].index;
                    if (idx < pieClassCount) {
                        showComponentDetail(OBJ_NAMES[idx], idx);
                    }
                },
                onHover: function(evt, elements) {
                    if (!evt || !evt.native || !evt.native.target) return;
                    var clickable = elements && elements.length > 0 && elements[0].index < pieClassCount;
                    evt.native.target.style.cursor = clickable ? 'pointer' : 'default';
                },
                plugins: {
                    legend: { position:'right', onClick: function(e, item, legend) {
                            if (item && item.index < pieClassCount) {
                                showComponentDetail(OBJ_NAMES[item.index], item.index);
                            }
                        }, labels: { padding:8, font:{size:11}, boxWidth:12, color:'#374151',
                        generateLabels: function(chart) {
                            var ds = chart.data.datasets[0];
                            var total = ds.data.reduce(function(a,b){return a+b;},0);
                            return chart.data.labels.map(function(label, i) {
                                var pct = total > 0 ? ((ds.data[i]/total)*100).toFixed(1) : '0.0';
                                return { text: label + ' (' + pct + '%)', fillStyle: ds.backgroundColor[i], strokeStyle: '#fff', lineWidth: 1, index: i };
                            });
                        }
                    }},
                    tooltip: { backgroundColor:'rgba(15,23,42,.92)', padding:10,
                        callbacks: { label: function(ctx) { var mb=(ctx.parsed/1048576).toFixed(1); var tot=ctx.dataset.data.reduce(function(a,b){return a+b;},0); var pct=((ctx.parsed/tot)*100).toFixed(1); var hint = ctx.dataIndex < pieClassCount ? ' (클릭하여 상세 보기)' : ''; return ' '+ctx.label+': '+mb+' MB ('+pct+'%)'+hint; } }
                    }
                },
                animation: { duration:800, easing:'easeInOutQuart' }
            }
        });
        var pieLoader = document.getElementById('pieChartLoader');
        if (pieLoader) pieLoader.style.display = 'none';
    }

    // ── Bar Chart (Horizontal) ──
    var bCtx = document.getElementById('barChart');
    if (bCtx && OBJ_NAMES.length > 0) {
        var top10names = OBJ_NAMES.slice(0,10);
        var top10sizes = OBJ_SIZES.slice(0,10);
        var shortLabels = top10names.map(function(n) {
            var parts = n.split('.'); var s = parts[parts.length-1]||n;
            return s.length > 30 ? s.slice(0,30)+'...' : s;
        });
        var maxSize = Math.max.apply(null, top10sizes) || 1;
        var bgColors = top10sizes.map(function(s) {
            var ratio = s/maxSize;
            if (ratio > 0.6) return '#dc2626';
            if (ratio > 0.3) return '#d97706';
            return '#2563eb';
        });
        var sizesMB = top10sizes.map(function(s) { return (s/1048576).toFixed(2); });

        new Chart(bCtx, {
            type: 'bar',
            data: { labels: shortLabels, datasets: [{ label:'Retained Heap (MB)', data:sizesMB, backgroundColor:bgColors, borderRadius:4, hoverBackgroundColor:'#1e40af' }] },
            options: {
                indexAxis:'y', responsive:true, maintainAspectRatio:true,
                onClick: function(evt, elements) {
                    if (!elements || elements.length === 0) return;
                    var idx = elements[0].index;
                    if (idx >= 0 && idx < top10names.length) {
                        showComponentDetail(top10names[idx], idx);
                    }
                },
                onHover: function(evt, elements) {
                    if (!evt || !evt.native || !evt.native.target) return;
                    evt.native.target.style.cursor = (elements && elements.length > 0) ? 'pointer' : 'default';
                },
                plugins: {
                    legend:{display:false},
                    tooltip:{ backgroundColor:'rgba(15,23,42,.92)', padding:10,
                        callbacks:{ title:function(items){return top10names[items[0].dataIndex]||items[0].label;}, label:function(ctx){return ' '+ctx.parsed.x+' MB (클릭하여 상세 보기)';} }
                    }
                },
                scales: {
                    x:{ beginAtZero:true, grid:{color:'#f3f4f6'}, ticks:{color:'#6b7280',font:{size:11},callback:function(v){return v+' MB';}}, title:{display:true,text:'Retained Heap (MB)',color:'#374151',font:{size:12,weight:'600'}} },
                    y:{ grid:{display:false}, ticks:{color:'#1f2937',font:{size:11},autoSkip:false} }
                },
                animation:{duration:900,easing:'easeInOutQuart'}
            }
        });
        var barLoader = document.getElementById('barChartLoader');
        if (barLoader) barLoader.style.display = 'none';
    }

    // ── Treemap ──
    buildTreemap();

    }); // end requestAnimationFrame
})();

// ── Treemap Builder ───────────────────────────────────
function buildTreemap() {
    var container = document.getElementById('treemap');
    if (!container || typeof OBJ_NAMES === 'undefined' || OBJ_NAMES.length === 0) return;

    var W = container.offsetWidth;
    var H = container.offsetHeight || 200;
    container.innerHTML = '';

    var items = [];
    var total = 0;
    for (var i = 0; i < OBJ_NAMES.length; i++) { items.push({name:OBJ_NAMES[i], size:OBJ_SIZES[i], pct:OBJ_PCTS[i], index:i, clickable:true}); total += OBJ_SIZES[i]; }
    if (TOTAL_BYTES > total) { items.push({name:'Others', size:TOTAL_BYTES-total, pct:((TOTAL_BYTES-total)/TOTAL_BYTES*100), clickable:false}); total = TOTAL_BYTES; }

    var colors = ['#2563eb','#3b82f6','#0891b2','#0d9488','#059669','#d97706','#dc2626','#7c3aed','#be185d','#475569','#94a3b8'];
    var tooltip = document.getElementById('treemapTooltip');

    // Simple squarified treemap
    function layout(items, x, y, w, h) {
        if (items.length === 0 || w <= 0 || h <= 0) return;
        if (items.length === 1) {
            createCell(items[0], x, y, w, h);
            return;
        }
        var totalSize = items.reduce(function(a,b){return a+b.size;},0);
        if (totalSize === 0) return;
        var half = totalSize / 2; var sum = 0; var splitIdx = 0;
        for (var i = 0; i < items.length; i++) {
            sum += items[i].size;
            if (sum >= half) { splitIdx = i + 1; break; }
        }
        if (splitIdx === 0) splitIdx = 1;
        if (splitIdx >= items.length) splitIdx = items.length - 1;

        var ratio = sum / totalSize;
        if (w >= h) {
            var sw = Math.round(w * ratio);
            layout(items.slice(0, splitIdx), x, y, sw, h);
            layout(items.slice(splitIdx), x + sw, y, w - sw, h);
        } else {
            var sh = Math.round(h * ratio);
            layout(items.slice(0, splitIdx), x, y, w, sh);
            layout(items.slice(splitIdx), x, y + sh, w, h - sh);
        }
    }

    function createCell(item, x, y, w, h) {
        var div = document.createElement('div');
        div.className = 'treemap-cell';
        div.style.left = x + 'px'; div.style.top = y + 'px';
        div.style.width = Math.max(w-1,0) + 'px'; div.style.height = Math.max(h-1,0) + 'px';
        div.style.background = colors[container.children.length % colors.length];
        if (w > 50 && h > 28) {
            var parts = item.name.split('.'); var short = parts[parts.length-1] || item.name;
            if (short.length > 20) short = short.slice(0,18) + '..';
            var label = document.createElement('div');
            label.className = 'cell-label';
            label.textContent = short;
            if (w > 80 && h > 44) {
                label.textContent += '\n' + (item.size/1048576).toFixed(1) + ' MB';
                label.style.fontSize = '10px';
            }
            div.appendChild(label);
        }
        div.addEventListener('mouseenter', function(e) {
            tooltip.style.display = 'block';
            tooltip.innerHTML = '<div class="tt-name">' + escHtml(item.name) + '</div>'
                + '<div class="tt-size">' + (item.size/1048576).toFixed(2) + ' MB</div>'
                + '<div class="tt-pct">' + item.pct.toFixed(2) + '% of heap</div>'
                + (item.clickable ? '<div class="tt-hint" style="margin-top:4px;font-size:10px;opacity:.75">클릭하여 상세 보기</div>' : '');
        });
        div.addEventListener('mousemove', function(e) {
            positionTooltip(tooltip, e);
        });
        div.addEventListener('mouseleave', function() { tooltip.style.display = 'none'; });
        if (item.clickable) {
            div.style.cursor = 'pointer';
            div.title = '클릭하여 상세 보기';
            div.addEventListener('click', function() {
                if (tooltip) tooltip.style.display = 'none';
                showComponentDetail(item.name, item.index);
            });
        }
        container.appendChild(div);
    }

    layout(items, 0, 0, W, H);
}

// 두 번째 escHtml 선언(중복) — Common.escHtml 별칭으로 통일.
var escHtml = Common.escHtml;

// 툴팁 위치 계산 — 오른쪽 넘침 시 왼쪽으로, 하단 넘침 시 위쪽으로
function positionTooltip(tt, e) {
    var ttW = tt.offsetWidth || 320;
    var ttH = tt.offsetHeight || 60;
    var mx = e.clientX, my = e.clientY;
    var left = mx + 14;
    var top = my - 10;
    if (left + ttW > window.innerWidth - 8) left = mx - ttW - 14;
    if (left < 8) left = 8;
    if (top + ttH > window.innerHeight - 8) top = my - ttH - 10;
    if (top < 8) top = 8;
    tt.style.left = left + 'px';
    tt.style.top = top + 'px';
}

// ── Stacked Bar Builder ───────────────────────────────
function buildStackedBar() {
    var container = document.getElementById('stackedBar');
    var legend = document.getElementById('stackedLegend');
    if (!container || typeof OBJ_NAMES === 'undefined' || TOTAL_BYTES <= 0) return;

    var colors = ['#2563eb','#0891b2','#059669','#d97706','#dc2626','#7c3aed','#be185d','#0d9488','#6366f1','#475569'];
    var tooltip = document.getElementById('treemapTooltip');
    var segments = [];
    var usedTotal = 0;

    for (var i = 0; i < OBJ_NAMES.length && i < 10; i++) {
        var pct = (OBJ_SIZES[i] / TOTAL_BYTES * 100);
        usedTotal += OBJ_SIZES[i];
        var parts = OBJ_NAMES[i].split('.');
        var shortName = parts[parts.length-1] || OBJ_NAMES[i];
        if (shortName.length > 20) shortName = shortName.slice(0,18) + '..';
        segments.push({ name: OBJ_NAMES[i], shortName: shortName, size: OBJ_SIZES[i], pct: pct, color: colors[i % colors.length], index: i, clickable: true });
    }

    var otherSize = TOTAL_BYTES - usedTotal;
    if (otherSize > 0) {
        segments.push({ name: 'Others', shortName: 'Others', size: otherSize, pct: (otherSize / TOTAL_BYTES * 100), color: '#d1d5db', clickable: false });
    }

    container.innerHTML = '';
    legend.innerHTML = '';

    segments.forEach(function(seg) {
        // Segment bar
        var div = document.createElement('div');
        div.className = 'stacked-segment';
        div.style.width = '0%';
        div.style.background = seg.color;

        if (seg.pct > 5) {
            var label = document.createElement('span');
            label.className = 'seg-label';
            label.textContent = seg.shortName + ' ' + seg.pct.toFixed(1) + '%';
            if (seg.name === 'Others') label.style.color = '#6b7280';
            div.appendChild(label);
        }

        div.addEventListener('mouseenter', function(e) {
            tooltip.style.display = 'block';
            tooltip.innerHTML = '<div class="tt-name">' + escHtml(seg.name) + '</div>'
                + '<div class="tt-size">' + (seg.size/1048576).toFixed(2) + ' MB</div>'
                + '<div class="tt-pct">' + seg.pct.toFixed(2) + '% of total heap</div>'
                + (seg.clickable ? '<div class="tt-hint" style="margin-top:4px;font-size:10px;opacity:.75">클릭하여 상세 보기</div>' : '');
        });
        div.addEventListener('mousemove', function(e) {
            positionTooltip(tooltip, e);
        });
        div.addEventListener('mouseleave', function() { tooltip.style.display = 'none'; });

        if (seg.clickable) {
            div.style.cursor = 'pointer';
            div.title = '클릭하여 상세 보기';
            div.addEventListener('click', function() {
                if (tooltip) tooltip.style.display = 'none';
                showComponentDetail(seg.name, seg.index);
            });
        } else {
            div.style.cursor = 'default';
        }

        container.appendChild(div);

        // Animate width
        setTimeout(function() { div.style.width = seg.pct + '%'; }, 100);

        // Legend item
        var li = document.createElement('div');
        li.className = 'stacked-legend-item';
        li.innerHTML = '<span class="stacked-legend-dot" style="background:' + seg.color + '"></span>'
            + '<span>' + escHtml(seg.shortName) + ' <strong>' + seg.pct.toFixed(1) + '%</strong> (' + (seg.size/1048576).toFixed(1) + ' MB)</span>';
        if (seg.clickable) {
            li.style.cursor = 'pointer';
            li.title = '클릭하여 상세 보기';
            li.addEventListener('click', function() {
                if (tooltip) tooltip.style.display = 'none';
                showComponentDetail(seg.name, seg.index);
            });
        }
        legend.appendChild(li);
    });
}

// ── Progress Bar Animation ────────────────────────────
setTimeout(function() {
    document.querySelectorAll('.pct-bar-fill').forEach(function(bar) {
        var w = bar.style.width;
        bar.style.width = '0%'; bar.style.transition = 'none';
        requestAnimationFrame(function() { requestAnimationFrame(function() {
            bar.style.transition = 'width .8s ease'; bar.style.width = w;
        }); });
    });
}, 200);

// ── Log Lazy Loading ──────────────────────────────────
var LOG_CHUNK = 10000;
var logOffset = 0, logLoaded = false, logLoading = false;
var _lc = null, _lst = null, _blm = null, _bla = null;

function _getLogEls() {
    if (!_lc)  _lc  = document.getElementById('logContent');
    if (!_lst) _lst = document.getElementById('logStatusTxt');
    if (!_blm) _blm = document.getElementById('btnLoadMore');
    if (!_bla) _bla = document.getElementById('btnLoadAll');
}

function loadThreadStacks() {
    var el = document.getElementById('threadStackContent');
    var status = document.getElementById('threadStackStatus');
    status.textContent = 'Loading...';
    console.log('[ThreadStacks] Loading thread stacks for:', FILENAME);
    var startTime = Date.now();
    fetch('/report/' + encodeURIComponent(FILENAME) + '/thread-stacks')
        .then(function(r) { return r.text(); })
        .then(function(text) {
            el.textContent = text;
            var lineCount = text.split('\n').length;
            var elapsed = Date.now() - startTime;
            status.textContent = lineCount + ' lines';
            console.log('[ThreadStacks] Loaded successfully:', lineCount, 'lines,', text.length, 'bytes,', elapsed + 'ms');
        })
        .catch(function(err) {
            status.textContent = 'Failed to load';
            console.error('[ThreadStacks] Failed to load:', err);
        });
}

function copyThreadStacks() {
    var el = document.getElementById('threadStackContent');
    var text = el.textContent;
    if (!text || text === 'Click Load to view thread stacks...') return;
    var status = document.getElementById('threadStackStatus');
    var prev = status.textContent;
    var btn = document.getElementById('btnCopyStacks');
    function onSuccess() { btn.textContent = 'Copied!'; setTimeout(function() { btn.textContent = 'Copy'; }, 1500); }
    function onFail() { btn.textContent = 'Failed'; setTimeout(function() { btn.textContent = 'Copy'; }, 1500); }
    if (navigator.clipboard && navigator.clipboard.writeText) {
        navigator.clipboard.writeText(text).then(onSuccess).catch(function() { fallbackCopy(text) ? onSuccess() : onFail(); });
    } else {
        fallbackCopy(text) ? onSuccess() : onFail();
    }
}
function fallbackCopy(text) {
    var ta = document.createElement('textarea');
    ta.value = text;
    ta.style.cssText = 'position:fixed;left:-9999px;top:-9999px';
    document.body.appendChild(ta);
    ta.select();
    var ok = false;
    try { ok = document.execCommand('copy'); }
    catch (e) { _azIgnored('execCommand 복사 폴백 실패', e); }
    document.body.removeChild(ta);
    return ok;
}

function loadLog() {
    if (logLoaded || logLoading) return;
    logLoading = true; _getLogEls();
    _lst.textContent = 'Loading...';
    fetch('/analyze/log/' + encodeURIComponent(FILENAME) + '?offset=0&limit=' + LOG_CHUNK)
        .then(function(r) {
            var total = parseInt(r.headers.get('X-Log-Total-Length')||'0',10);
            var more = r.headers.get('X-Log-Has-More') === 'true';
            return r.text().then(function(t) { return {t:t,total:total,more:more}; });
        })
        .then(function(d) {
            _lc.textContent = d.t;
            logOffset = d.t.length; logLoading = false; logLoaded = true;
            _updateLogStatus(logOffset, d.total, d.more);
            requestAnimationFrame(function() { _lc.scrollTop = 0; });
        })
        .catch(function(e) { _lc.textContent = 'Load failed: ' + e.message; logLoading = false; });
}

function loadMoreLog() {
    if (logLoading) return;
    logLoading = true; _getLogEls(); _lst.textContent = 'Loading more...';
    fetch('/analyze/log/' + encodeURIComponent(FILENAME) + '?offset=' + logOffset + '&limit=' + LOG_CHUNK)
        .then(function(r) {
            var total = parseInt(r.headers.get('X-Log-Total-Length')||'0',10);
            var more = r.headers.get('X-Log-Has-More') === 'true';
            return r.text().then(function(t) { return {t:t,total:total,more:more}; });
        })
        .then(function(d) {
            _lc.appendChild(document.createTextNode(d.t));
            logOffset += d.t.length; logLoading = false;
            _updateLogStatus(logOffset, d.total, d.more);
            requestAnimationFrame(function() { _lc.scrollTop = 999999; });
        })
        .catch(function(e) { _lst.textContent = 'Failed: ' + e.message; logLoading = false; });
}

function loadAllLog() {
    if (logLoading) return;
    if (!confirm('Load entire log (' + Math.round(LOG_TOTAL_LEN/1024) + ' KB)?')) return;
    logLoading = true;
    _getLogEls();
    _bla.disabled = true;
    _blm.disabled = true;
    _lst.textContent = 'Fetching...';

    var remaining = LOG_TOTAL_LEN - logOffset;
    fetch('/analyze/log/' + encodeURIComponent(FILENAME) + '?offset=' + logOffset + '&limit=' + remaining)
        .then(function(r) { return r.text(); })
        .then(function(fullText) {
            // 네트워크 수신 완료 → rAF로 50KB씩 DOM에 분산 반영하여 브라우저 hang 방지
            var RENDER_CHUNK = 50000;
            var pos = 0;
            var totalLen = fullText.length;

            function renderNext() {
                if (pos >= totalLen) {
                    logOffset += totalLen;
                    logLoading = false;
                    _lst.textContent = 'Fully loaded — ' + Math.round(logOffset / 1024) + ' KB';
                    _blm.disabled = true;
                    _bla.disabled = true;
                    return;
                }
                _lc.appendChild(document.createTextNode(fullText.slice(pos, pos + RENDER_CHUNK)));
                pos += RENDER_CHUNK;
                _lst.textContent = 'Rendering… ' + Math.round((logOffset + pos) / 1024)
                    + ' / ' + Math.round(LOG_TOTAL_LEN / 1024) + ' KB';
                requestAnimationFrame(renderNext);
            }

            _lst.textContent = 'Rendering…';
            requestAnimationFrame(renderNext);
        })
        .catch(function(e) {
            _lst.textContent = 'Failed: ' + e.message;
            logLoading = false;
            _bla.disabled = false;
            _blm.disabled = false;
        });
}

function _updateLogStatus(loaded, total, hasMore) {
    _getLogEls();
    _lst.textContent = Math.round(loaded/1024) + ' KB / ' + Math.round(total/1024) + ' KB';
    _blm.disabled = !hasMore; _bla.disabled = !hasMore;
}

function scrollLogBottom() { if (_lc) requestAnimationFrame(function() { _lc.scrollTop = 999999; }); }

// ── Resize handler for treemap ────────────────────────
var resizeTimer;
window.addEventListener('resize', function() {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(function() { buildTreemap(); }, 300);
});

// ═══════════════════════════════════════════════════════
// AI INSIGHT MODULE — v3.0
// 1. 결과 저장/불러오기 (경로 표시)  2. 개선된 디자인
// 3. 진행 단계 표시                  4. 이탈 경고 + 방어 로직
// 5. 구조화 로그                     6. 상세 에러 분류 + 힌트
// ═══════════════════════════════════════════════════════

var _aiAnalysisInProgress = false;  // [4] 이탈 방어용 플래그
var _aiElapsedTimer       = null;   // 경과 시간 타이머
var _aiElapsedStart       = 0;
var _aiSavedPath          = null;   // [1] 저장된 파일 경로
var _aiUnsavedPayload     = null;   // 자동 저장 실패 시 보관해둔 인사이트 데이터 (수동 재시도용)

// ── [4] 브라우저 이탈 경고 (새로고침/탭닫기/주소직접입력) ─────────
window.addEventListener('beforeunload', function(e) {
    // 세션 만료로 자동 이동하는 중이면 경고를 띄우지 않는다 — 사용자가 '취소'하면 자동 로그아웃이
    // 통째로 무산된다(그리고 함정 36 대로 스피너가 남는다). addEventListener 로 등록된 핸들러는
    // 외부에서 제거할 수 없어 이렇게 스스로 빠져야 한다.
    if (window.SessionTimeout && window.SessionTimeout.isExpiring()) return;
    if (_aiAnalysisInProgress) {
        var msg = 'AI 분석이 진행 중입니다. 페이지를 벗어나면 분석이 중단될 수 있습니다.';
        e.preventDefault();
        e.returnValue = msg;
        return msg;
    }
});

// 배너 페이지 로딩 스피너 가드 — 경고 팝업이 뜰 조건이면 스피너 예약을 건너뛴다.
// (팝업을 '취소'로 닫으면 네비게이션은 없는데 예약된 스피너만 남아 무한 회전 — banner.html 참조)
if (typeof registerUnloadGuard === 'function') {
    registerUnloadGuard(function() { return _aiAnalysisInProgress; });
}
// LLM 스트리밍은 수 분 걸리는데 그동안 사용자 입력이 없다 — 활동으로 선언해 만료를 막는다.
if (window.SessionTimeout) {
    window.SessionTimeout.registerActivityGuard(function() { return _aiAnalysisInProgress; });
}

// ── [4] SPA 링크 이탈 가로채기 (a 태그 클릭) ───────────────────
document.addEventListener('click', function(e) {
    if (!_aiAnalysisInProgress) return;
    var a = e.target.closest('a[href]');
    if (!a) return;
    var href = a.getAttribute('href');
    if (!href || href === '#' || href.startsWith('javascript:')) return;
    e.preventDefault();
    e.stopPropagation();
    showLeaveWarning(href);
}, true);

// ── [4] history.pushState 가로채기 ───────────────────────────
(function() {
    var origPush = history.pushState;
    history.pushState = function(state, title, url) {
        if (_aiAnalysisInProgress && url && url !== window.location.href) {
            showLeaveWarning(String(url));
            return;
        }
        return origPush.apply(history, arguments);
    };
    var origReplace = history.replaceState;
    history.replaceState = function(state, title, url) {
        if (_aiAnalysisInProgress && url && url !== window.location.href) {
            showLeaveWarning(String(url));
            return;
        }
        return origReplace.apply(history, arguments);
    };
})();

function showLeaveWarning(pendingHref) {
    var overlay = document.getElementById('aiLeaveWarning');
    if (!overlay) return;
    overlay.classList.add('show');
    overlay._pendingHref = pendingHref;
}
function confirmLeave() {
    _aiAnalysisInProgress = false;
    var overlay = document.getElementById('aiLeaveWarning');
    if (overlay) overlay.classList.remove('show');
    var href = overlay ? overlay._pendingHref : null;
    if (href) {
        window.location.href = href;
    } else {
        window.history.back();
    }
}
function cancelLeave() {
    var overlay = document.getElementById('aiLeaveWarning');
    if (overlay) overlay.classList.remove('show');
}

// ── [1] 저장 경로 팝업 표시 ──────────────────────────────────
function showSavedPathInfo() {
    if (_aiSavedPath) {
        alert('AI 인사이트 저장 위치: Database (MariaDB)\n\n삭제하기 전까지 언제든 불러올 수 있습니다.');
    }
}

// ── 초기화 ──────────────────────────────────────────────────
function initAiPanel() {
    // LLM 활성화 상태 확인
    fetch('/api/settings').then(function(r){ return r.json(); }).then(function(d) {
        var enabled = d.llm && d.llm.enabled;
        // 채팅 FAB 표시/숨김
        var fab = document.getElementById('aiChatFab');
        if (fab) fab.style.display = enabled ? '' : 'none';
        // 모델명 뱃지
        if (enabled && d.llm.model) {
            _aiChatModel = d.llm.model;
            var badge = document.getElementById('aiChatModelBadge');
            if (badge) badge.textContent = d.llm.model;
        }
        if (!enabled) {
            var btn = document.getElementById('aiStartBtn');
            if (btn) { btn.disabled = true; btn.style.opacity = '.45'; btn.style.cursor = 'not-allowed'; }
            var msg = document.getElementById('aiDisabledMsg');
            if (msg) { msg.style.removeProperty('display'); msg.style.display = 'block'; }
        }
    }).catch(function (e) {
        // 설정 조회 실패 — AI 패널은 기본(활성) 상태로 둔다.
        _azIgnored('AI 패널 초기화용 설정 조회 실패 — 기본 상태 유지', e);
    });

    // [1] 저장된 AI 인사이트 자동 로드
    var _ovLoading = document.getElementById('ovAiInsightLoading');
    var _ovEmpty   = document.getElementById('ovAiInsightEmpty');

    function _hideOvLoading() {
        if (_ovLoading) _ovLoading.style.display = 'none';
    }

    if (typeof FILENAME !== 'undefined' && FILENAME) {
        fetch('/api/llm/insight/' + encodeURIComponent(FILENAME))
        .then(function(r){ return r.json(); })
        .then(function(d) {
            _hideOvLoading();
            if (d.found) {
                console.log('[AI-Insight] 저장된 인사이트 로드 성공 — severity=' + d.severity);
                if (d.savedTo || d.savedPath) _aiSavedPath = d.savedTo || d.savedPath;
                showAiResult(d, true);
            } else {
                if (_ovEmpty) _ovEmpty.style.display = '';
            }
        }).catch(function(e){
            _hideOvLoading();
            if (_ovEmpty) _ovEmpty.style.display = '';
            console.warn('[AI-Insight] 저장된 인사이트 로드 실패:', e.message);
        });
    } else {
        _hideOvLoading();
        if (_ovEmpty) _ovEmpty.style.display = '';
    }
}

// ── 상태 관리 ─────────────────────────────────────────────────
function setAiState(state) {
    ['NotAnalyzed','Loading','Result','Error'].forEach(function(s) {
        var el = document.getElementById('aiState' + s);
        if (el) el.style.display = 'none';
    });
    var target = document.getElementById('aiState' + state);
    if (target) target.style.display = '';
    // 헤더 액션 버튼 표시/숨김
    var actions = document.getElementById('aiHeaderActions');
    if (actions) actions.style.display = (state === 'Result') ? 'flex' : 'none';
}

function updateAiBadges(state) {
    var badgeOn   = document.getElementById('aiHeaderBadge');
    var badgeOff  = document.getElementById('aiHeaderBadgeOff');
    var panelBadge = document.getElementById('aiPanelBadge');
    var cfg = {
        none:      { on:false, badge:'미분석',   bg:'#F3F4F6', color:'#9CA3AF', border:'#E5E7EB' },
        analyzing: { on:false, badge:'분석중…',  bg:'#EFF6FF', color:'#2563EB', border:'#BFDBFE' },
        done:      { on:true,  badge:'완료',     bg:'#DBEAFE', color:'#1D4ED8', border:'#93C5FD' },
        error:     { on:false, badge:'실패',     bg:'#FEE2E2', color:'#DC2626', border:'#FECACA' }
    };
    var c = cfg[state] || cfg.none;
    if (badgeOn)  badgeOn.style.display  = c.on ? '' : 'none';
    if (badgeOff) badgeOff.style.display = c.on ? 'none' : '';
    if (panelBadge) {
        panelBadge.textContent = c.badge;
        panelBadge.style.background  = c.bg;
        panelBadge.style.color       = c.color;
        panelBadge.style.borderColor = c.border;
    }
    // 사이드바 + 배너에 복제된 모든 aiNavStatus 요소 업데이트
    var navStatuses = document.querySelectorAll('.ai-nav-status');
    navStatuses.forEach(function(el) {
        el.textContent = c.badge;
        el.style.background = c.bg;
        el.style.color      = c.color;
    });
}

// ── [3] 진행 단계 업데이트 ────────────────────────────────────
var _STEP_MSGS = [
    null,
    { msg:'데이터 수집 중…',    detail:'분석 페이지에서 KPI · 누수 의심 항목 · 메모리 상위 클래스를 수집합니다.',       pct:15 },
    { msg:'프롬프트 구성 중…',  detail:'수집된 분석 데이터를 LLM 전용 구조화 텍스트로 변환합니다.',                   pct:35 },
    { msg:'LLM 분석 요청 중…',  detail:'AI 모델이 힙 덤프를 분석합니다. 모델에 따라 15~40초가 소요될 수 있습니다.', pct:65 },
    { msg:'결과 저장 중…',      detail:'분석 결과를 서버에 영속화하고 화면에 렌더링합니다.',                          pct:92 }
];

function setAiStep(stepNum) {
    for (var i = 1; i <= 4; i++) {
        var circle = document.querySelector('#aiStep' + i + ' .ai-step-circle');
        var stepEl = document.getElementById('aiStep' + i);
        var lineEl = document.getElementById('aiStepLine' + (i < 4 ? i : 3));
        if (!circle) continue;
        circle.classList.remove('ai-step-active', 'ai-step-done');
        if (stepEl) stepEl.classList.remove('active', 'done');
        if (lineEl) lineEl.classList.remove('done');
        if (i < stepNum) {
            circle.classList.add('ai-step-done');
            circle.innerHTML = '<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3"><polyline points="20 6 9 17 4 12"/></svg>';
            if (stepEl) stepEl.classList.add('done');
        } else if (i === stepNum) {
            circle.classList.add('ai-step-active');
            circle.textContent = String(i);
            if (stepEl) stepEl.classList.add('active');
        } else {
            circle.textContent = String(i);
        }
    }
    // 완료된 연결선 표시
    for (var j = 1; j <= 3; j++) {
        var line = document.getElementById('aiStepLine' + j);
        if (line) line.classList.toggle('done', j < stepNum);
    }
    var s = _STEP_MSGS[stepNum];
    if (s) {
        var msgEl    = document.getElementById('aiLoadingMsg');
        var detailEl = document.getElementById('aiLoadingDetail');
        var progEl   = document.getElementById('aiProgressBar');
        if (msgEl)    msgEl.textContent = s.msg;
        if (detailEl) detailEl.textContent = s.detail;
        if (progEl)   progEl.style.width = s.pct + '%';
    }
}

function startElapsedTimer() {
    _aiElapsedStart = Date.now();
    _aiElapsedTimer = setInterval(function() {
        var sec = Math.floor((Date.now() - _aiElapsedStart) / 1000);
        var el = document.getElementById('aiElapsedTime');
        if (el) el.textContent = '경과 시간: ' + sec + '초';
    }, 1000);
}
function stopElapsedTimer() {
    if (_aiElapsedTimer) { clearInterval(_aiElapsedTimer); _aiElapsedTimer = null; }
}

// ── 분석 시작 ─────────────────────────────────────────────────
function startAiAnalysis() {
    // 재분석 여부 판별 (이미 결과가 있으면 재분석)
    var isReanalyze = document.getElementById('aiStateResult') &&
                      document.getElementById('aiStateResult').style.display !== 'none';
    var title = document.getElementById('aiConfirmTitle');
    var desc = document.getElementById('aiConfirmDesc');
    var reWarn = document.getElementById('aiConfirmReanalyzeWarn');
    if (isReanalyze) {
        title.textContent = 'AI 재분석';
        desc.textContent = '기존 AI 분석 결과를 폐기하고 LLM API를 다시 호출하여 새로 분석합니다.';
        reWarn.style.display = '';
    } else {
        title.textContent = 'AI 분석 시작';
        desc.textContent = 'LLM API를 호출하여 힙 덤프 분석 결과를 AI가 종합 분석합니다.';
        reWarn.style.display = 'none';
    }
    var costWarn = document.getElementById('aiConfirmCostWarn');
    if (costWarn) {
        costWarn.style.display = '';
        fetch('/api/settings').then(function(r) { return r.json(); }).then(function(s) {
            var llm = s.llm || {};
            if (llm.provider === 'custom' && llm.sslVerify === false) {
                costWarn.style.display = 'none';
            }
        }).catch(function (e) {
            // 조회 실패 시 비용 경고는 그대로 노출(안전한 쪽).
            _azIgnored('비용 경고 판단용 설정 조회 실패 — 경고를 유지한다', e);
        });
    }
    prefillAiJvm();
    document.getElementById('aiConfirmModal').classList.add('open');
}

function closeAiConfirmModal() {
    document.getElementById('aiConfirmModal').classList.remove('open');
}

function confirmAiAnalysis() {
    closeAiConfirmModal();
    _doStartAiAnalysis();
}

function _doStartAiAnalysis() {
    _aiAnalysisInProgress = true;
    _aiSavedPath = null;
    _aiUnsavedPayload = null;
    setAiState('Loading');
    updateAiBadges('analyzing');
    setAiStep(1);
    startElapsedTimer();

    // 저장 배너 숨기기
    var savedBanner = document.getElementById('aiSavedPathBanner');
    var saveErrBanner = document.getElementById('aiSaveErrorBanner');
    if (savedBanner) savedBanner.style.display = 'none';
    if (saveErrBanner) saveErrBanner.style.display = 'none';

    // STEP 1: 데이터 수집
    var data = collectAnalysisData();

    // [5] 로그
    console.log('[AI-Insight] 분석 시작 — file=' + (data.filename || '') +
        ', kpis=' + (data.kpis ? data.kpis.length : 0) +
        ', suspects=' + (data.suspects ? data.suspects.length : 0) +
        ', topConsumers=' + (data.topConsumers ? data.topConsumers.length : 0) +
        ', jvmXms=' + (data.jvmXms || 'N/A') + ', jvmXmx=' + (data.jvmXmx || 'N/A'));

    // STEP 2: 프롬프트 구성
    setTimeout(function() {
        setAiStep(2);
        var prompt = buildAnalysisPrompt(data);

        // [5] 로그
        console.log('[AI-Insight] 프롬프트 구성 완료 — promptLen=' + prompt.length);

        // STEP 3: LLM 요청
        setTimeout(function() {
            setAiStep(3);
            requestAiAnalysis(data, prompt);
        }, 400);
    }, 300);
}

// ── 데이터 수집 ───────────────────────────────────────────────
function collectAnalysisData() {
    var data = { filename: typeof FILENAME !== 'undefined' ? FILENAME : '' };
    data.kpis = [];
    document.querySelectorAll('.kpi-item').forEach(function(item) {
        var label = item.querySelector('.kpi-label');
        var value = item.querySelector('.kpi-value');
        if (label && value) data.kpis.push({ label: label.textContent.trim(), value: value.textContent.trim() });
    });
    data.suspects = [];
    document.querySelectorAll('#panel-suspects .suspect-item').forEach(function(s) {
        var title = s.querySelector('.suspect-title-text');
        var desc  = s.querySelector('.suspect-desc');
        if (title) data.suspects.push({
            title: title.textContent.trim(),
            desc:  desc ? desc.textContent.trim().substring(0, 600) : ''
        });
    });
    // 컬럼: [0]순위, [1]ClassName, [2]Objects수, [3]RetainedHeap, [4]% of Total
    data.topConsumers = [];
    document.querySelectorAll('#topObjectsTable tbody tr').forEach(function(r, i) {
        if (i >= 10) return;
        var cells = r.querySelectorAll('td');
        if (cells.length >= 5) {
            var cnCell = cells[1].querySelector('.class-name-cell');
            data.topConsumers.push({
                rank:      cells[0].textContent.trim(),
                className: cnCell ? cnCell.textContent.trim() : cells[1].textContent.trim(),
                count:     cells[2].textContent.trim(),
                size:      cells[3].textContent.trim(),
                pct:       cells[4].textContent.trim()
            });
        }
    });
    var xmsEl = document.getElementById('aiJvmXms');
    var xmxEl = document.getElementById('aiJvmXmx');
    data.jvmXms = xmsEl ? xmsEl.value.trim() : '';
    data.jvmXmx = xmxEl ? xmxEl.value.trim() : '';
    return data;
}

// ── 프롬프트 생성 ─────────────────────────────────────────────
function buildAnalysisPrompt(data) {
    var p = [];
    p.push('Java 힙 덤프 분석 결과를 해석해주세요. 파일: ' + data.filename);
    p.push('');
    if (data.jvmXms || data.jvmXmx) {
        p.push('== JVM 힙 설정 ==');
        if (data.jvmXms) p.push('-Xms (초기 힙 크기): ' + data.jvmXms);
        if (data.jvmXmx) p.push('-Xmx (최대 힙 크기): ' + data.jvmXmx);
        p.push('※ 위 JVM 설정과 실제 힙 사용량을 비교하여 힙 여유 공간, 메모리 압박 수준, Xmx 증설 필요 여부를 판단해주세요.');
        p.push('');
    }
    if (data.kpis && data.kpis.length) {
        p.push('== 힙 통계 ==');
        data.kpis.forEach(function(k) { p.push(k.label + ': ' + k.value); });
        p.push('');
    }
    if (data.topConsumers && data.topConsumers.length) {
        p.push('== Top Memory Consumers (' + data.topConsumers.length + '개) ==');
        data.topConsumers.forEach(function(c, i) {
            p.push((i+1) + '. ' + c.className + ' — 크기: ' + c.size + ', 객체수: ' + c.count + ' (' + c.pct + ')');
        });
        p.push('');
    }
    if (data.suspects && data.suspects.length) {
        p.push('== Leak Suspects ==');
        data.suspects.forEach(function(s, i) {
            p.push('Suspect ' + (i+1) + ': ' + s.title);
            if (s.desc) p.push('  ' + s.desc);
        });
        p.push('');
    }
    p.push('위 데이터를 기반으로 아래 JSON 형식으로만 응답하세요.');
    p.push('절대 마크다운 코드블록(```)을 사용하지 마세요. 순수 JSON만 반환하세요.');
    var schema = '{"summary":"전체 요약(2-3문장)","rootCause":"근본 원인 분석(상세)","recommendations":"최우선 조치 3개만 우선순위 순서로 (정확히 1. 2. 3. 형식, 4개 이상 금지)","severity":"Critical|High|Medium|Low 중 하나","severityDesc":"위험도 판단 근거"';
    if (data.jvmXms || data.jvmXmx) {
        schema += ',"jvmAdvice":"JVM 힙 설정 분석: 현재 설정 대비 사용량 평가, 힙 여유 공간 비율, Xmx 증설/축소 권고 및 권장 값"';
    }
    // 서버가 == GC 로그 요약 == 섹션을 주입하는 경우(연결된 GC 로그) — GC 관점 해석을 별도 키로 받는다
    if (typeof GC_LOG_MATCHED !== 'undefined' && GC_LOG_MATCHED) {
        schema += ',"gcAdvice":"연결된 GC 로그 관점: 덤프 시점 전후의 GC 추세(Full GC 빈도·처리량·힙 증가)와 힙 덤프 내용의 정합성, GC 튜닝 권고"';
    }
    schema += '}';
    p.push(schema);
    return p.join('\n');
}

// ── LLM 요청 ──────────────────────────────────────────────────
function requestAiAnalysis(data, prompt) {
    fetch('/api/llm/analyze', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ prompt: prompt, filename: data.filename, save: true })
    })
    .then(function(r) {
        if (!r.ok && r.status !== 400) throw new Error('HTTP ' + r.status + ' ' + r.statusText);
        return r.json();
    })
    .then(function(result) {
        // STEP 4: 결과 저장
        setAiStep(4);
        var progEl = document.getElementById('aiProgressBar');
        if (progEl) progEl.style.width = '100%';

        setTimeout(function() {
            stopElapsedTimer();
            _aiAnalysisInProgress = false;
            if (result.success) {
                // [1] 저장 경로 보관
                if (result.savedTo || result.savedPath) _aiSavedPath = result.savedTo || result.savedPath;
                showAiResult(result, !!result.saved);
                // 서버가 AI 응답의 개인정보를 가렸으면 안내(analyze 는 common.css 가 없어 LlmGuard 자체 토스트)
                if (window.LlmGuard) LlmGuard.noteOutput(result);
                // [5] 성공 로그
                var data_map = result.data || {};
                console.log('[AI-Insight] 분석 성공 — severity=' + data_map.severity +
                    ', saved=' + result.saved +
                    ', path=' + (result.savedPath || 'N/A') +
                    ', latency=' + result.latencyMs + 'ms');
            } else {
                showAiError(result.error || 'AI 분석 실패', result.errorCode);
                // [5] 실패 로그
                console.warn('[AI-Insight] 분석 실패 — errorCode=' + result.errorCode + ', error=' + result.error);
            }
        }, 500);
    })
    .catch(function(e) {
        stopElapsedTimer();
        _aiAnalysisInProgress = false;
        var msg = e.message || String(e);
        var code = 'CLIENT_ERROR';
        // [6] 네트워크 에러 분류
        if (msg.indexOf('Failed to fetch') !== -1 || msg.indexOf('NetworkError') !== -1 || msg.indexOf('ERR_') !== -1) {
            msg = '네트워크 오류: 서버에 연결할 수 없습니다. 서버가 실행 중인지 확인하세요.';
            code = 'NETWORK_ERROR';
        } else if (msg.indexOf('timeout') !== -1 || msg.indexOf('408') !== -1 || msg.indexOf('504') !== -1) {
            msg = '요청 타임아웃: LLM 응답 대기 시간이 초과되었습니다. Settings에서 타임아웃을 늘리거나 빠른 모델을 선택하세요.';
            code = 'TIMEOUT';
        } else if (msg.indexOf('HTTP 5') !== -1) {
            msg = '서버 오류: LLM 서버에서 오류가 발생했습니다. 잠시 후 다시 시도하세요. (' + msg + ')';
            code = 'SERVER_ERROR';
        }
        console.warn('[AI-Insight] 클라이언트 오류 — code=' + code + ', msg=' + msg);
        showAiError(msg, code);
    });
}

// ── [1] AI 인사이트 삭제 ───────────────────────────────────────
function deleteAiInsight() {
    if (!confirm('저장된 AI 인사이트를 삭제하시겠습니까?\n삭제 후 재분석 전까지 결과를 볼 수 없습니다.')) return;
    var fn = typeof FILENAME !== 'undefined' ? FILENAME : '';
    if (!fn) return;
    fetch('/api/llm/insight/' + encodeURIComponent(fn), { method: 'DELETE' })
    .then(function(r){ return r.json(); })
    .then(function(d) {
        if (d.success) {
            _aiSavedPath = null;
            setAiState('NotAnalyzed');
            updateAiBadges('none');
            renderOverviewInsight(null); // Overview 요약 카드 미생성 상태로 복귀
            console.log('[AI-Insight] 인사이트 삭제 완료');
        } else {
            alert('삭제에 실패했습니다. 파일이 이미 없거나 서버 오류입니다.');
        }
    }).catch(function(e){ console.warn('[AI-Insight] 삭제 실패:', e.message); });
}

// ── 결과 표시 ─────────────────────────────────────────────────
// 위험도 아이콘은 폰트(이모지) 의존성을 없애기 위해 인라인 SVG 원형 사용
function _sevSvg(fill, strokeAttr) {
    return '<svg xmlns="http://www.w3.org/2000/svg" width="1em" height="1em" viewBox="0 0 16 16" style="vertical-align:middle;display:inline-block">'
        + '<circle cx="8" cy="8" r="6.5" fill="' + fill + '"' + (strokeAttr || '') + '/></svg>';
}
var _SEV_CONFIG = {
    Critical: { bg:'linear-gradient(135deg,#FEF2F2,#FFE4E4)', border:'#FECACA', color:'#DC2626', icon: _sevSvg('#DC2626'), textColor:'#7F1D1D' },
    High:     { bg:'linear-gradient(135deg,#FEFCE8,#FEF9C3)', border:'#FDE047', color:'#CA8A04', icon: _sevSvg('#EAB308'), textColor:'#713F12' },
    Medium:   { bg:'linear-gradient(135deg,#F0FDF4,#DCFCE7)', border:'#86EFAC', color:'#16A34A', icon: _sevSvg('#22C55E'), textColor:'#14532D' },
    Low:      { bg:'linear-gradient(135deg,#EFF6FF,#DBEAFE)', border:'#93C5FD', color:'#2563EB', icon: _sevSvg('#3B82F6'), textColor:'#1E3A5F' },
    Unknown:  { bg:'linear-gradient(135deg,#F9FAFB,#F3F4F6)', border:'#E5E7EB', color:'#6B7280', icon: _sevSvg('#F3F4F6', ' stroke="#9CA3AF" stroke-width="1"'), textColor:'#374151' }
};

function showAiResult(result, isSaved) {
    setAiState('Result');
    updateAiBadges('done');

    var data = result.data || result;
    var severity = data.severity || 'Unknown';
    var sevCfg = _SEV_CONFIG[severity] || _SEV_CONFIG.Unknown;

    // 위험도 배너
    var banner = document.getElementById('aiSeverityBanner');
    if (banner) {
        banner.style.background = sevCfg.bg;
        banner.style.border = '1px solid ' + sevCfg.border;
        banner.style.color = sevCfg.textColor;
    }
    var iconEl = document.getElementById('aiSeverityIcon');
    if (iconEl) iconEl.innerHTML = sevCfg.icon;
    var sevEl = document.getElementById('aiSeverity');
    if (sevEl) { sevEl.textContent = severity; sevEl.style.color = sevCfg.color; }

    // 내용 카드
    setTextWithLineBreaks(document.getElementById('aiSummary'),         data.summary);
    setTextWithLineBreaks(document.getElementById('aiRootCause'),       data.rootCause);
    setNumberedList(document.getElementById('aiRecommendations'), data.recommendations);

    // 위험 요소 카드 (severityDesc가 있으면 항상 표시)
    var riskCard = document.getElementById('aiRiskCard');
    var riskDesc = document.getElementById('aiRiskDesc');
    if (riskCard && riskDesc && data.severityDesc && data.severityDesc.trim()) {
        riskCard.style.display = '';
        setTextWithLineBreaks(riskDesc, data.severityDesc);
    } else if (riskCard) {
        riskCard.style.display = 'none';
    }

    // JVM 힙 설정 분석 카드
    var jvmCard = document.getElementById('aiJvmAdviceCard');
    var jvmDesc = document.getElementById('aiJvmAdviceDesc');
    if (jvmCard && jvmDesc && data.jvmAdvice && data.jvmAdvice.trim()) {
        jvmCard.style.display = '';
        setTextWithLineBreaks(jvmDesc, data.jvmAdvice);
    } else if (jvmCard) {
        jvmCard.style.display = 'none';
    }

    // GC 로그 연계 분석 카드 (2026-09-14)
    var gcCard = document.getElementById('aiGcAdviceCard');
    var gcDesc = document.getElementById('aiGcAdviceDesc');
    if (gcCard && gcDesc && data.gcAdvice && String(data.gcAdvice).trim()) {
        gcCard.style.display = '';
        setTextWithLineBreaks(gcDesc, data.gcAdvice);
    } else if (gcCard) {
        gcCard.style.display = 'none';
    }

    // 메타 정보
    var modelEl = document.getElementById('aiModelInfo');
    if (modelEl) {
        var m = result.model || data.model;
        modelEl.textContent = m ? 'Model: ' + m : '';
    }
    var atEl = document.getElementById('aiAnalysedAt');
    if (atEl) {
        // 신규 완료 응답에 analysedAt 이 없을 때(저장 실패 등) 현재 시각으로 폴백 — 빈 값 방지
        var ts = result.analysedAt || data.analysedAt || Date.now();
        atEl.textContent = ts ? new Date(ts).toLocaleString('ko-KR', {month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit'}) + ' 분석' : '';
    }
    var latEl = document.getElementById('aiLatencyInfo');
    if (latEl) {
        var ms = result.latencyMs || data.latencyMs;
        latEl.textContent = ms ? '응답: ' + (ms/1000).toFixed(1) + 's' : '';
    }

    // Overview 의 AI 인사이트 요약 카드 동기화
    renderOverviewInsight(data);

    // [1] 저장 표시
    var savedEl = document.getElementById('aiSavedIndicator');
    var saveErrEl = document.getElementById('aiSaveError');
    if (savedEl) savedEl.style.display = isSaved ? '' : 'none';
    if (saveErrEl) saveErrEl.style.display = (!isSaved && result.saveError) ? '' : 'none';

    // [1] 저장 배너 표시
    var pathBanner = document.getElementById('aiSavedPathBanner');
    var saveErrBanner = document.getElementById('aiSaveErrorBanner');
    var saveErrText = document.getElementById('aiSaveErrorText');
    if (pathBanner) {
        var sp = result.savedTo || result.savedPath || (result.data && (result.data.savedTo || result.data.savedPath)) || _aiSavedPath;
        if (isSaved && sp) {
            _aiSavedPath = sp;
            pathBanner.style.display = 'flex';
        } else {
            pathBanner.style.display = 'none';
        }
    }
    if (saveErrBanner && saveErrText) {
        if (!isSaved && result.saveError) {
            saveErrText.textContent = '분석 결과는 정상 수신되었으나 DB 저장에 실패했습니다 ('
                + result.saveError + '). "저장 재시도" 를 누르거나, 페이지를 벗어나기 전에 재시도하세요.';
            saveErrBanner.style.display = 'flex';
            // 재시도용 payload 보관 — 서버가 retryPayload 를 안 주면 result 자체에서 재구성
            _aiUnsavedPayload = result.retryPayload || _buildRetryPayloadFromResult(result);
            var retryBtn = document.getElementById('aiSaveRetryBtn');
            if (retryBtn) { retryBtn.disabled = false; retryBtn.style.opacity = ''; }
        } else {
            saveErrBanner.style.display = 'none';
            if (isSaved) _aiUnsavedPayload = null;
        }
    }
}

// 컨트롤러가 retryPayload 를 안 보내준 경우(예: 구버전) 응답 자체에서 재조립
function _buildRetryPayloadFromResult(result) {
    var payload = {};
    if (result.model) payload.model = result.model;
    if (result.latencyMs != null) payload.latencyMs = result.latencyMs;
    var data = result.data || {};
    Object.keys(data).forEach(function(k){ payload[k] = data[k]; });
    return payload;
}

// 수동 재시도 — POST /api/llm/insight/save
function retrySaveAiInsight() {
    var fn = typeof FILENAME !== 'undefined' ? FILENAME : '';
    if (!fn) { alert('파일명을 확인할 수 없습니다.'); return; }
    if (!_aiUnsavedPayload) { alert('재시도할 인사이트 데이터가 없습니다. 재분석을 실행하세요.'); return; }

    var btn = document.getElementById('aiSaveRetryBtn');
    var originalText = btn ? btn.innerHTML : '';
    if (btn) {
        btn.disabled = true;
        btn.style.opacity = '.6';
        btn.innerHTML = '저장 중&hellip;';
    }

    fetch('/api/llm/insight/save', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ filename: fn, insightData: _aiUnsavedPayload })
    })
    .then(function(r){ return r.json().then(function(d){ return { ok: r.ok, body: d }; }); })
    .then(function(res) {
        if (res.ok && res.body && res.body.success) {
            console.log('[AI-Insight] 수동 저장 성공');
            _aiUnsavedPayload = null;
            // 배너/상태 전환
            var saveErrBanner = document.getElementById('aiSaveErrorBanner');
            if (saveErrBanner) saveErrBanner.style.display = 'none';
            var savedEl = document.getElementById('aiSavedIndicator');
            if (savedEl) savedEl.style.display = '';
            var saveErrEl = document.getElementById('aiSaveError');
            if (saveErrEl) saveErrEl.style.display = 'none';
            var pathBanner = document.getElementById('aiSavedPathBanner');
            if (pathBanner) pathBanner.style.display = 'flex';
            _aiSavedPath = res.body.savedTo || 'database';
        } else {
            var errMsg = (res.body && res.body.error) ? res.body.error : ('HTTP ' + (res.body && res.body.errorCode || 'ERROR'));
            console.warn('[AI-Insight] 수동 저장 실패:', errMsg);
            alert('저장에 실패했습니다: ' + errMsg + '\n서버 로그를 확인하세요.');
            if (btn) { btn.disabled = false; btn.style.opacity = ''; btn.innerHTML = originalText; }
        }
    })
    .catch(function(e) {
        console.warn('[AI-Insight] 수동 저장 중 네트워크 오류:', e);
        alert('네트워크 오류로 저장에 실패했습니다: ' + (e.message || e) + '\n네트워크 상태 확인 후 다시 시도하세요.');
        if (btn) { btn.disabled = false; btn.style.opacity = ''; btn.innerHTML = originalText; }
    });
}

// ── [6] 에러 표시 (개선: 에러 코드별 힌트) ────────────────────
var _ERROR_HINTS = {
    LLM_DISABLED:    'Settings → AI/LLM Configuration에서 LLM 기능을 활성화하세요.',
    NO_API_KEY:      'Settings → AI/LLM Configuration에서 API 키를 설정하세요.',
    NO_API_URL:      'Settings에서 API URL이 올바르게 설정되었는지 확인하세요.',
    EMPTY_PROMPT:    '힙 덤프 분석이 완료된 후 AI 인사이트를 실행하세요. 분석 결과 데이터가 없으면 프롬프트를 생성할 수 없습니다.',
    EMPTY_RESPONSE:  '다른 모델(claude-sonnet-4-5, gpt-5-mini)을 사용하거나 Settings에서 max_output_tokens를 4,000 이상으로 늘려보세요.',
    AUTH_ERROR:      'API 키가 유효한지 확인하세요. 키가 만료되었거나 잘못 입력되었을 수 있습니다.',
    NOT_FOUND:       'API URL 끝에 /chat/completions가 포함되어 있는지 확인하세요.',
    RATE_LIMIT:      '잠시 후 다시 시도하거나, 다른 API 키 또는 모델을 사용하세요.',
    SERVER_ERROR:    'LLM 서버에 일시적인 문제가 발생했습니다. 잠시 후 다시 시도하세요.',
    TIMEOUT:         'Settings에서 타임아웃(readTimeout)을 늘리거나, 응답 속도가 빠른 모델(gpt-5-mini, claude-haiku)을 선택하세요.',
    CONNECT_FAILED:  'API URL이 올바른지, 서버가 실행 중인지 확인하세요.',
    UNKNOWN_HOST:    'API URL의 호스트명을 확인하세요. DNS 해석에 실패했습니다.',
    JSON_PARSE_WARN: 'AI가 JSON 형식이 아닌 텍스트를 반환했습니다. 위 요약에서 분석 내용을 확인하세요.',
    NETWORK_ERROR:   '서버가 실행 중인지 확인하세요. 브라우저 네트워크 탭에서 상세 오류를 확인할 수 있습니다.',
    SAVE_FAILED:     '분석 결과는 수신되었습니다. 디스크 공간이 부족하거나 디렉토리 권한 문제일 수 있습니다.',
    BAD_REQUEST:     '요청 형식이 잘못되었습니다. 모델명이 허용 목록에 있는지 Settings에서 확인하세요.'
};

function showAiError(msg, errorCode) {
    setAiState('Error');
    updateAiBadges('error');
    setTextWithLineBreaks(document.getElementById('aiErrorMsg'), msg || 'AI 분석 실패');

    var codeEl = document.getElementById('aiErrorCode');
    if (codeEl) {
        if (errorCode) {
            codeEl.textContent = 'ERROR CODE: ' + errorCode;
            codeEl.style.display = '';
        } else {
            codeEl.style.display = 'none';
        }
    }

    // [6] 에러 코드별 힌트 표시
    var hintEl = document.getElementById('aiErrorHint');
    if (hintEl) {
        var hint = _ERROR_HINTS[errorCode];
        if (hint) {
            hintEl.innerHTML = '<strong>해결 방법:</strong> ' + escapeHtml(hint);
            hintEl.style.display = '';
        } else {
            hintEl.style.display = 'none';
        }
    }
}

// ── XSS-safe 텍스트 렌더링 ────────────────────────────────────
// escapeHtml → Common.escHtml (common.js). `&#39;` vs `&#039;` 차이는 양쪽 모두 동일한 ' 엔터티 표현이라 시맨틱 동일.
var escapeHtml = Common.escHtml;
function setTextWithLineBreaks(el, text) {
    if (!el) return;
    el.innerHTML = escapeHtml(text || '-').replace(/\n/g, '<br>');
    el.style.whiteSpace = 'pre-wrap';
}

/**
 * 번호 목록 텍스트를 정렬된 <ol> 리스트로 렌더링.
 * "1. xxx 2. yyy" 또는 "1. xxx\n2. yyy" 등 다양한 패턴 지원.
 * 번호 패턴이 감지되지 않으면 일반 텍스트로 폴백.
 */
function setNumberedList(el, text) {
    if (!el) return;
    if (!text || !text.trim()) { el.innerHTML = escapeHtml('-'); return; }

    // 줄바꿈으로 이미 분리된 경우와 한 줄에 연속된 경우 모두 처리
    // "1. xxx 2. yyy" → 번호 앞에 줄바꿈 삽입 후 분리
    var normalized = text.replace(/(\d+)\s*[.)]\s*/g, '\n$1. ').trim();
    // 줄 단위 분리 후 빈 줄 제거
    var lines = normalized.split('\n').map(function(l) { return l.trim(); }).filter(function(l) { return l.length > 0; });

    // 번호 패턴 감지: "숫자." 또는 "숫자)" 로 시작하는 항목이 2개 이상이면 리스트
    var numbered = [];
    var i;
    for (i = 0; i < lines.length; i++) {
        var m = lines[i].match(/^(\d+)\.\s*(.*)/);
        if (m) {
            numbered.push({ num: parseInt(m[1], 10), text: m[2] });
        } else if (numbered.length > 0) {
            // 번호 없는 이어지는 줄은 이전 항목에 병합
            numbered[numbered.length - 1].text += ' ' + lines[i];
        }
    }

    if (numbered.length >= 2) {
        // 권장 조치 정책: 최우선 조치 3개만 노출. LLM 이 4개 이상 반환했거나
        // 기존 저장된 인사이트가 더 많은 항목을 가진 경우에도 첫 3개로 truncate.
        if (numbered.length > 3) numbered = numbered.slice(0, 3);
        var html = '<ol style="margin:0;padding-left:22px;list-style:none;counter-reset:rec-counter">';
        for (i = 0; i < numbered.length; i++) {
            html += '<li style="margin-bottom:10px;padding-left:8px;position:relative">'
                  + '<span style="position:absolute;left:-22px;width:20px;height:20px;border-radius:50%;'
                  + 'background:#EEF2FF;color:#4F46E5;font-size:11px;font-weight:700;'
                  + 'display:inline-flex;align-items:center;justify-content:center;top:2px">'
                  + (i + 1) + '</span>'
                  + escapeHtml(numbered[i].text)
                  + '</li>';
        }
        html += '</ol>';
        el.innerHTML = html;
        el.style.whiteSpace = 'normal';
    } else {
        // 번호 목록이 아니면 일반 텍스트로 폴백
        setTextWithLineBreaks(el, text);
    }
}

// ══════════════════════════════════════════════════════════
// ── AI 플로팅 채팅 시스템 ─────────────────────────────────
// ══════════════════════════════════════════════════════════

var _aiChatMessages = [];
var _aiChatOpen = false;
var _aiChatSending = false;
var _aiChatContextBuilt = null;
var _aiChatModel = '';
var _aiChatExpanded = false;
var _aiChatSessionId = null;
var _aiChatRestoreAttempted = false;

// 스트리밍 렌더링 스로틀 — rAF 로 프레임당 최대 1회 DOM 갱신
var _streamRafId = null;
var _streamBubbleRef = null;
var _streamPendingText = '';

function toggleAiChat() {
    var panel = document.getElementById('aiChatPanel');
    _aiChatOpen = !_aiChatOpen;
    if (_aiChatOpen) {
        panel.classList.add('open');
        if (!_aiChatContextBuilt) {
            buildChatContext();
            restoreChatHistory();
        }
        // 모바일에서는 자동 포커스 생략 — 채팅 오픈만으로 가상 키보드가 뜨는 것을 방지.
        // (데스크톱은 바로 입력 가능하도록 기존대로 포커스)
        var input = document.getElementById('aiChatInput');
        if (input && !window.matchMedia('(max-width: 900px)').matches) {
            setTimeout(function(){ input.focus(); }, 200);
        }
    } else {
        panel.classList.remove('open');
    }
}

function buildChatContext() {
    var data = collectAnalysisData();
    var lines = [];
    lines.push('[분석 대상 파일: ' + data.filename + ']');
    lines.push('');
    if (data.kpis && data.kpis.length) {
        lines.push('== 힙 통계 ==');
        data.kpis.forEach(function(k) { lines.push(k.label + ': ' + k.value); });
        lines.push('');
    }
    if (data.topConsumers && data.topConsumers.length) {
        lines.push('== Top Memory Consumers ==');
        data.topConsumers.forEach(function(c, i) {
            lines.push((i+1) + '. ' + c.className + ' — 크기: ' + c.size + ', 객체수: ' + c.count + ' (' + c.pct + ')');
        });
        lines.push('');
    }
    if (data.suspects && data.suspects.length) {
        lines.push('== Leak Suspects ==');
        data.suspects.forEach(function(s, i) {
            lines.push('Suspect ' + (i+1) + ': ' + s.title);
            if (s.desc) lines.push('  ' + s.desc);
        });
        lines.push('');
    }
    // AI 인사이트 결과 포함
    var summaryEl = document.getElementById('aiSummary');
    var rootEl = document.getElementById('aiRootCause');
    var recsEl = document.getElementById('aiRecommendations');
    if (summaryEl && summaryEl.textContent.trim()) {
        lines.push('== AI 인사이트 요약 (이전 분석 결과) ==');
        var sevEl = document.getElementById('aiSeverity');
        if (sevEl) lines.push('위험도: ' + sevEl.textContent.trim());
        lines.push('요약: ' + summaryEl.textContent.trim());
        if (rootEl && rootEl.textContent.trim()) lines.push('근본 원인: ' + rootEl.textContent.trim());
        if (recsEl && recsEl.textContent.trim()) lines.push('권장 조치: ' + recsEl.textContent.trim());
        lines.push('');
    }
    _aiChatContextBuilt = lines.join('\n');
}

function showChatWelcome() {
    var container = getChatContainer();
    var div = document.createElement('div');
    div.className = 'ai-chat-msg ai-chat-msg-welcome';
    div.innerHTML = '<strong>AI 채팅</strong>에 오신 것을 환영합니다.<br>'
        + '현재 분석 결과를 기반으로 질문할 수 있습니다.<br>'
        + '<span style="font-size:11px;color:#6B7280;margin-top:4px;display:inline-block">'
        + '예: "메모리 누수의 근본 원인이 뭔가요?", "JVM 튜닝 방법을 알려주세요"</span>';
    container.appendChild(div);
    appendChatUsageNotice(null);
}

/**
 * 중요정보 입력 금지 안내(LlmGuard.usageNotice, 2026-12-08). 채팅을 열어 대화를 불러오거나 새 대화를 시작할 때 맨 아래에 붙는다.
 * 마지막 기록(lastAt)이 오늘과 다른 날이면 오늘 날짜 구분선을 먼저 긋는다 — 같은 날이면 안내만.
 * 화면 전용이라 _aiChatMessages(LLM 에 보내는 대화)·DB 에 넣지 않는다.
 */
function appendChatUsageNotice(lastAt) {
    if (!window.LlmGuard || typeof LlmGuard.usageNotice !== 'function') return;
    if (LlmGuard.isOtherDay(lastAt)) appendChatDateSep(LlmGuard.todayLabel());
    getChatContainer().appendChild(LlmGuard.usageNotice());
}

// ── 이전 대화 복원 ─────────────────────────────────────
function restoreChatHistory() {
    if (_aiChatRestoreAttempted) { showChatWelcome(); return; }
    _aiChatRestoreAttempted = true;

    var fn = typeof FILENAME !== 'undefined' ? FILENAME : '';
    if (!fn) { showChatWelcome(); return; }

    var container = getChatContainer();
    var loader = document.createElement('div');
    loader.className = 'ai-chat-msg ai-chat-msg-welcome';
    loader.id = 'aiChatRestoreLoader';
    loader.textContent = '이전 대화를 불러오는 중…';
    container.appendChild(loader);

    fetch('/api/ai-chat/sessions?filename=' + encodeURIComponent(fn), { credentials: 'same-origin' })
        .then(function(r) {
            if (r.redirected || r.status === 401 || r.status === 403 || r.status === 302) {
                throw new Error('auth');
            }
            var ct = r.headers.get('content-type') || '';
            if (ct.indexOf('application/json') < 0) throw new Error('auth');
            return r.json();
        })
        .then(function(sessions) {
            var ldr = document.getElementById('aiChatRestoreLoader');
            if (ldr && ldr.parentNode) ldr.parentNode.removeChild(ldr);
            if (!sessions || !sessions.length) {
                showChatWelcome();
                return;
            }
            // 가장 최근 updatedAt 세션 선택 (서버 쿼리 이미 desc 정렬)
            var s = sessions[0];
            _aiChatSessionId = s.id;
            if (s.model) {
                _aiChatModel = s.model;
                var badge = document.getElementById('aiChatModelBadge');
                if (badge) badge.textContent = s.model;
            }
            loadChatMessages(s.id);
        })
        .catch(function(e) {
            var ldr = document.getElementById('aiChatRestoreLoader');
            if (ldr && ldr.parentNode) ldr.parentNode.removeChild(ldr);
            showChatWelcome();
            if (e && e.message !== 'auth') {
                console.warn('[AI-Chat] 이전 대화 로드 실패:', e.message);
            }
        });
}

function loadChatMessages(sessionId) {
    var container = getChatContainer();
    fetch('/api/ai-chat/sessions/' + sessionId + '/messages', { credentials: 'same-origin' })
        .then(function(r) { return r.json(); })
        .then(function(messages) {
            if (!messages || !messages.length) {
                showChatWelcome();
                return;
            }
            // UI 렌더 (항상 수행)
            var lastDate = '';
            messages.forEach(function(m) {
                var d = extractChatDate(m.createdAt);
                if (d && d !== lastDate) {
                    appendChatDateSep(d);
                    lastDate = d;
                }
                renderRestoredMessage(m.role, m.content, m.createdAt);
            });

            if (LLM_CHAT_RESTORE_INCLUDE_HISTORY) {
                // Option 1: LLM 컨텍스트에 포함
                _aiChatMessages = messages.map(function(m) {
                    return { role: m.role, content: m.content || '' };
                });
                trimChatMessages();  // 24000자 컷오프
            } else {
                // Option 3: UI만 표시, LLM은 신규 대화로 인식
                _aiChatMessages = [];
                appendContextResetNotice();
            }
            appendChatUsageNotice(messages[messages.length - 1].createdAt);

            container.scrollTop = container.scrollHeight;
        })
        .catch(function(e) {
            console.warn('[AI-Chat] 메시지 로드 실패:', e && e.message);
            showChatWelcome();
        });
}

function renderRestoredMessage(role, content, createdAt) {
    var container = getChatContainer();
    var wrapper = document.createElement('div');
    wrapper.style.cssText = 'display:flex;flex-direction:column;' + (role === 'user' ? 'align-items:flex-end' : 'align-items:flex-start');

    var div = document.createElement('div');
    div.className = 'ai-chat-msg ai-chat-msg-' + role;
    if (role === 'assistant') {
        div.innerHTML = renderChatMarkdown(content || '');
    } else {
        div.textContent = content || '';
    }

    var timeDiv = document.createElement('div');
    timeDiv.className = 'ai-chat-msg-time';
    timeDiv.textContent = extractChatTime(createdAt);

    wrapper.appendChild(div);
    wrapper.appendChild(timeDiv);
    container.appendChild(wrapper);
}

function appendContextResetNotice() {
    var container = getChatContainer();
    var notice = document.createElement('div');
    notice.className = 'ai-chat-msg-context-reset';
    notice.style.cssText = 'text-align:center;font-size:11px;color:#9CA3AF;padding:8px 0;border-top:1px dashed #E5E7EB;margin:8px 0 4px';
    notice.textContent = '— 여기까지 이전 대화 (AI는 기억하지 않음) —';
    container.appendChild(notice);
}

/** 날짜 구분선 — 가운데 날짜 + 양옆 1px 선(.ai-chat-date-sep, AI Chat 화면의 .chat-date-sep 과 같은 모양). */
function appendChatDateSep(dateStr) {
    var container = getChatContainer();
    var sep = document.createElement('div');
    sep.className = 'ai-chat-date-sep';
    sep.textContent = dateStr;
    container.appendChild(sep);
}

function extractChatDate(dt) {
    if (!dt) return '';
    var d = _parseChatDateTime(dt);
    if (!d) return '';
    var today = new Date();
    var yday = new Date(); yday.setDate(today.getDate() - 1);
    var sameDay = function(a, b) {
        return a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate();
    };
    if (sameDay(d, today)) return '오늘';
    if (sameDay(d, yday)) return '어제';
    return d.getFullYear() + '년 ' + (d.getMonth() + 1) + '월 ' + d.getDate() + '일';
}

function extractChatTime(dt) {
    var d = _parseChatDateTime(dt);
    if (!d) {
        var now = new Date();
        return now.getHours().toString().padStart(2, '0') + ':' + now.getMinutes().toString().padStart(2, '0');
    }
    var h = d.getHours();
    var m = d.getMinutes();
    var ap = h < 12 ? '오전' : '오후';
    var h12 = h % 12 || 12;
    return ap + ' ' + h12 + ':' + (m < 10 ? '0' : '') + m;
}

function _parseChatDateTime(dt) {
    if (!dt) return null;
    try {
        // ISO 8601, LocalDateTime.toString(), epoch millis 등 다양한 포맷 수용
        var d;
        if (typeof dt === 'number') { d = new Date(dt); }
        else { d = new Date(dt); }
        if (isNaN(d.getTime())) return null;
        return d;
    } catch (e) { return null; }
}

var _aiChatAttachments = [];

// 첨부 허용 판정: 이미지(image) / 텍스트·로그(text) / 미지원(null)
function analyzeAttachKind(file) {
    var t = (file.type || '').toLowerCase();
    if (['image/jpeg', 'image/png', 'image/gif', 'image/webp'].indexOf(t) >= 0) return 'image';
    var n = (file.name || '').toLowerCase();
    var TEXT_EXT = ['.log', '.txt', '.text', '.csv', '.tsv', '.json', '.xml', '.md', '.markdown',
                    '.yaml', '.yml', '.properties', '.conf', '.ini', '.out', '.trace', '.gc', '.diff', '.patch'];
    var extOk = TEXT_EXT.some(function(e) { return n.endsWith(e); });
    var mimeOk = t.indexOf('text/') === 0 || t === 'application/json' || t === 'application/xml'
              || t === 'application/x-yaml' || t === 'application/yaml' || t === 'application/x-ndjson';
    return (extOk || mimeOk) ? 'text' : null;
}

function onAnalyzeChatFileSelect(input) {
    var files = Array.prototype.slice.call(input.files || []);
    var MAX_SIZE = 5 * 1024 * 1024;
    files.forEach(function(file) {
        if (!analyzeAttachKind(file)) {
            renderChatError('지원하지 않는 파일 형식: ' + file.name + ' (이미지 JPEG/PNG/GIF/WEBP 또는 텍스트/로그 파일)');
            return;
        }
        if (file.size > MAX_SIZE) {
            renderChatError('파일 크기 초과: ' + file.name + ' (최대 5MB)');
            return;
        }
        var reader = new FileReader();
        reader.onload = function(e) {
            var base64 = e.target.result.split(',')[1];
            _aiChatAttachments.push({ name: file.name, mediaType: file.type, data: base64, size: file.size });
            renderAnalyzeAttachBar();
        };
        reader.readAsDataURL(file);
    });
    input.value = '';
}

function renderAnalyzeAttachBar() {
    var bar = document.getElementById('aiChatAttachBar');
    var btn = document.getElementById('aiChatAttachBtn');
    if (!bar) return;
    if (_aiChatAttachments.length === 0) {
        bar.style.display = 'none';
        bar.innerHTML = '';
        if (btn) btn.classList.remove('has-files');
    } else {
        bar.style.display = 'flex';
        bar.innerHTML = '';
        _aiChatAttachments.forEach(function(att, idx) {
            var item = document.createElement('div');
            item.className = 'attach-preview-item';
            if (att.mediaType && att.mediaType.indexOf('image/') === 0) {
                var img = document.createElement('img');
                img.src = 'data:' + att.mediaType + ';base64,' + att.data;
                img.alt = att.name;
                item.appendChild(img);
            } else {
                var chip = document.createElement('span');
                chip.className = 'attach-preview-file';
                chip.style.cssText = 'display:inline-block;max-width:120px;padding:6px 8px;font-size:12px;line-height:1.3;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;';
                chip.textContent = '📄 ' + att.name;
                chip.title = att.name;
                item.appendChild(chip);
            }
            var removeBtn = document.createElement('button');
            removeBtn.className = 'attach-preview-remove';
            removeBtn.innerHTML = '&#10005;';
            removeBtn.title = '제거';
            removeBtn.onclick = (function(i) { return function() { removeAiAttachment(i); }; })(idx);
            item.appendChild(removeBtn);
            bar.appendChild(item);
        });
        if (btn) btn.classList.add('has-files');
    }
}

function removeAiAttachment(idx) {
    _aiChatAttachments.splice(idx, 1);
    renderAnalyzeAttachBar();
}

function sendChatMessage() {
    if (_aiChatSending) return;
    if (window.LlmGuard && LlmGuard.isOpen()) return;   // 민감정보 확인 창이 떠 있는 동안은 보내지 않는다
    var input = getChatInput();
    var text = input.value.trim();
    if (!text) return;

    var currentAttachments = _aiChatAttachments.slice();
    _aiChatAttachments = [];
    renderAnalyzeAttachBar();
    input.value = '';
    input.style.height = 'auto';
    _sendChatTurn(text, currentAttachments, null);
}

/**
 * 한 턴 보내기. ackToken 은 민감정보 '그래도 전송' 확인 토큰(서버가 문구에 묶어 발급 — 같은 문구·첨부로만 유효).
 * turn 은 입력 점검 거부 시 되돌릴 상태(user 말풍선·문구·첨부).
 */
function _sendChatTurn(text, currentAttachments, ackToken) {
    // user 메시지 추가
    _aiChatMessages.push({ role: 'user', content: text });
    var userWrapper = renderChatMessage('user', text, currentAttachments);

    // 토큰 관리: 오래된 메시지 제거
    trimChatMessages();

    // 타이핑 인디케이터
    _aiChatSending = true;
    getChatSendBtn().disabled = true;
    var typing = showChatTyping();
    var turn = { text: text, attachments: currentAttachments, wrapper: userWrapper };

    // 세션 자동 생성 후 스트리밍 시작
    ensureChatSession().then(function() {
        doStreamRequest(typing, currentAttachments, ackToken, turn);
    }).catch(function(e) {
        hideChatTyping(typing);
        renderChatError('세션 생성 실패: ' + e.message);
        _aiChatMessages.pop();
        _aiChatSending = false;
        getChatSendBtn().disabled = false;
    });
}

function ensureChatSession() {
    if (_aiChatSessionId) return Promise.resolve();
    return fetch('/api/ai-chat/sessions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
            filename: typeof FILENAME !== 'undefined' ? FILENAME : '',
            title: '새 채팅'
        })
    })
    .then(function(r) {
        if (r.redirected || r.status === 401 || r.status === 403 || r.status === 302) {
            throw new Error('로그인이 만료되었습니다. 페이지를 새로고침 해주세요.');
        }
        var ct = r.headers.get('content-type') || '';
        if (!ct.includes('application/json')) {
            throw new Error('로그인이 만료되었습니다. 페이지를 새로고침 해주세요.');
        }
        return r.json();
    })
    .then(function(d) {
        if (d.success) {
            _aiChatSessionId = d.sessionId;
        } else {
            throw new Error(d.error || 'Session creation failed');
        }
    });
}

function doStreamRequest(typing, attachments, ackToken, turn) {
    // 스트리밍 assistant 메시지 버블 미리 생성
    var streamBubble = createStreamBubble();
    var fullText = '';
    var pendingGuard = null;    // 입력 점검 거부(SENSITIVE_INPUT_*) — finishStream 뒤에 확인 창을 띄운다
    var outputGuard = null;     // done 의 출력 가림 결과 — 말풍선 아래 배지
    var psSignal = null;        // done 의 사내 Prompt Security 신호 — 가린 질문으로 이력 교체 + 배지
    var streamUrl = _aiChatSessionId
        ? '/api/ai-chat/sessions/' + _aiChatSessionId + '/stream'
        : '/api/llm/chat/stream';

    fetch(streamUrl, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
            messages: _aiChatMessages,
            context: _aiChatContextBuilt || '',
            filename: typeof FILENAME !== 'undefined' ? FILENAME : '',
            attachments: attachments || [],
            sensitiveAck: ackToken || undefined
        })
    })
    .then(function(response) {
        if (!response.ok) throw new Error('HTTP ' + response.status);
        hideChatTyping(typing);
        typing = null;

        var reader = response.body.getReader();
        var decoder = new TextDecoder();
        var buffer = '';

        function processStream() {
            return reader.read().then(function(result) {
                if (result.done) {
                    // 스트림 종료 — 남은 버퍼 처리
                    if (buffer.trim()) processSSEBuffer(buffer);
                    finishStream();
                    return;
                }
                buffer += decoder.decode(result.value, { stream: true });
                // SSE 이벤트 파싱 (줄바꿈 구분)
                var lines = buffer.split('\n');
                buffer = lines.pop(); // 마지막 미완성 라인은 버퍼에 유지
                for (var i = 0; i < lines.length; i++) {
                    processSSELine(lines[i]);
                }
                return processStream();
            });
        }

        var currentEvent = '';

        function processSSELine(line) {
            if (line.indexOf('event:') === 0) {
                currentEvent = line.substring(6).trim();
            } else if (line.indexOf('data:') === 0) {
                var data = line.substring(5).trim();
                handleSSEEvent(currentEvent, data);
                currentEvent = '';
            }
        }

        function processSSEBuffer(buf) {
            var lines = buf.split('\n');
            for (var i = 0; i < lines.length; i++) processSSELine(lines[i]);
        }

        function handleSSEEvent(event, data) {
            try {
                var parsed = JSON.parse(data);
                if (event === 'start') {
                    if (parsed.model) {
                        _aiChatModel = parsed.model;
                        var badge = document.getElementById('aiChatModelBadge');
                        if (badge) badge.textContent = parsed.model;
                    }
                } else if (event === 'chunk') {
                    if (parsed.text) {
                        fullText += parsed.text;
                        updateStreamBubble(streamBubble, fullText);
                    }
                } else if (event === 'done') {
                    // 완료 처리는 finishStream에서
                    if (parsed.outputGuard) outputGuard = parsed.outputGuard;
                    if (parsed.promptSecurity) {
                        psSignal = parsed.promptSecurity;
                        // 서버가 가린 질문으로 지역 이력·말풍선을 바꾼다 — 다음 턴에 원문이 다시 가지 않게
                        if (window.LlmGuard && LlmGuard.applyPsPrompt(_aiChatMessages, psSignal) && turn && turn.wrapper) {
                            var ub = turn.wrapper.querySelector('.ai-chat-msg-user');
                            if (ub && ub.firstChild && ub.firstChild.nodeType === 3) ub.firstChild.nodeValue = psSignal.prompt;
                        }
                    }
                } else if (event === 'error') {
                    // 민감정보 입력 점검 거부 — 맨 앞에서 기록만 하고 빠진다. 아래의 pop·오류 출력은 하지 않는다:
                    // 말풍선 제거와 user 턴 pop 은 finishStream 이 한 번만 한다(두 번 pop 하면 직전 assistant 턴이 지워진다).
                    if (window.LlmGuard && LlmGuard.isGuardCode(parsed.errorCode)) {
                        pendingGuard = parsed;
                        return;
                    }
                    removeStreamBubble(streamBubble);
                    streamBubble = null;
                    var errMsg = parsed.error || 'Unknown error';
                    var analyzeErrMap = {
                        'FILE_ATTACH_DISABLED': '파일 첨부 기능이 비활성화되어 있습니다. LLM 설정에서 활성화해 주세요.',
                        'FILE_ATTACH_UNSUPPORTED': '현재 LLM provider가 파일 첨부(Vision)를 지원하지 않습니다.',
                        'FILE_TYPE_INVALID': '이미지 파일(JPEG/PNG/GIF/WEBP)만 첨부 가능합니다.',
                        'FILE_TOO_LARGE': '파일 크기는 5MB 이하여야 합니다.'
                    };
                    if (parsed.errorCode && analyzeErrMap[parsed.errorCode]) errMsg = analyzeErrMap[parsed.errorCode];
                    renderChatError(errMsg);
                    _aiChatMessages.pop();
                }
            } catch (e) {
                // 여기서 삼키는 건 개별 SSE 프레임 하나뿐 — 스트림은 계속 읽는다.
                _azIgnored('AI 채팅 SSE 프레임 파싱 실패 — 해당 프레임만 건너뛴다', e);
            }
        }

        function finishStream() {
            // 스로틀 rAF 취소 — 여기서 직접 최종 렌더 담당
            if (_streamRafId) { cancelAnimationFrame(_streamRafId); _streamRafId = null; }
            _streamBubbleRef = null;
            if (fullText && streamBubble) {
                // 최종 마크다운 렌더링 (커서 제거)
                streamBubble.innerHTML = renderChatMarkdown(fullText);
                if (outputGuard && window.LlmGuard) LlmGuard.attachBadge(streamBubble.parentNode, outputGuard);
                if (psSignal && window.LlmGuard) LlmGuard.attachPsBadge(streamBubble.parentNode, psSignal);
                var fc = getChatContainer();
                if (fc) fc.scrollTop = fc.scrollHeight;
                _aiChatMessages.push({ role: 'assistant', content: fullText });
            } else if (!fullText && streamBubble) {
                removeStreamBubble(streamBubble);
                if (_aiChatMessages.length && _aiChatMessages[_aiChatMessages.length - 1].role === 'user') {
                    _aiChatMessages.pop();
                }
            }
            _aiChatSending = false;
            getChatSendBtn().disabled = false;
            var inp = getChatInput();
            if (inp) inp.focus();
            // 확인 창은 반드시 여기(전송 상태 해제·포커스 이동 뒤)에서 — 앞에서 띄우면 focus() 가 창의 포커스를 빼앗는다
            if (pendingGuard) _onChatGuardRejected(pendingGuard, turn);
        }

        return processStream();
    })
    .catch(function(e) {
        if (typing) hideChatTyping(typing);
        if (streamBubble) removeStreamBubble(streamBubble);
        renderChatError('네트워크 오류: ' + e.message);
        _aiChatMessages.pop();
        _aiChatSending = false;
        getChatSendBtn().disabled = false;
    });
}

/**
 * 민감정보 입력 점검 거부 처리 — user 말풍선을 지우고, 첨부를 되돌리고, 입력창이 비어 있으면 문구를 복원한 뒤
 * 확인 창을 띄운다. CONFIRM 에서 '그래도 전송' 을 고르면 같은 문구·첨부로 확인 토큰과 함께 다시 보낸다.
 * (_aiChatMessages 의 user 턴은 finishStream 이 이미 pop 했다.)
 */
function _onChatGuardRejected(parsed, turn) {
    var guard = parsed.guard || {};
    if (turn && turn.wrapper && turn.wrapper.parentNode) turn.wrapper.parentNode.removeChild(turn.wrapper);
    if (turn && turn.attachments && turn.attachments.length) {
        _aiChatAttachments = turn.attachments.concat(_aiChatAttachments);
        renderAnalyzeAttachBar();
    }
    var input = getChatInput();
    if (input && turn && !input.value.trim()) {
        input.value = turn.text;
        try { input.dispatchEvent(new Event('input')); } catch (e) { _azIgnored('입력창 높이 갱신 이벤트 실패', e); }
    }
    LlmGuard.confirmInput(guard).then(function(go) {
        if (!go || guard.verdict !== 'CONFIRM' || !guard.ackToken || !turn) return;
        if (_aiChatSending) return;
        var inp = getChatInput();
        if (inp && inp.value.trim() === turn.text) { inp.value = ''; inp.style.height = 'auto'; }
        _aiChatAttachments = _aiChatAttachments.filter(function(a) { return turn.attachments.indexOf(a) < 0; });
        renderAnalyzeAttachBar();
        _sendChatTurn(turn.text, turn.attachments, guard.ackToken);
    });
}

function createStreamBubble() {
    var container = getChatContainer();
    var wrapper = document.createElement('div');
    wrapper.style.cssText = 'display:flex;flex-direction:column;align-items:flex-start';
    wrapper.className = 'ai-chat-stream-wrapper';

    var div = document.createElement('div');
    div.className = 'ai-chat-msg ai-chat-msg-assistant';
    div.innerHTML = '<span class="ai-chat-cursor">&#9612;</span>';

    var timeDiv = document.createElement('div');
    timeDiv.className = 'ai-chat-msg-time';
    var now = new Date();
    timeDiv.textContent = now.getHours().toString().padStart(2, '0') + ':' + now.getMinutes().toString().padStart(2, '0');

    wrapper.appendChild(div);
    wrapper.appendChild(timeDiv);
    container.appendChild(wrapper);
    container.scrollTop = container.scrollHeight;
    return div;
}

// rAF 스로틀: 청크가 아무리 빠르게 와도 프레임당 최대 1회만 DOM 갱신
function updateStreamBubble(bubble, text) {
    if (!bubble) return;
    _streamBubbleRef = bubble;
    _streamPendingText = text;
    if (_streamRafId) return;   // 이미 이번 프레임에 갱신 예약됨
    _streamRafId = requestAnimationFrame(function() {
        _streamRafId = null;
        if (!_streamBubbleRef) return;
        _streamBubbleRef.innerHTML = renderChatMarkdown(_streamPendingText) + '<span class="ai-chat-cursor">&#9612;</span>';
        _smartScrollChat();
    });
}

// 사용자가 위로 스크롤 중일 때 강제 이동 방지 (120px 여유)
function _smartScrollChat() {
    var c = getChatContainer();
    if (!c) return;
    if (c.scrollHeight - c.scrollTop - c.clientHeight < 120) {
        c.scrollTop = c.scrollHeight;
    }
}

function removeStreamBubble(bubble) {
    if (bubble && bubble.parentNode && bubble.parentNode.parentNode) {
        bubble.parentNode.parentNode.removeChild(bubble.parentNode);
    }
}

function trimChatMessages() {
    var maxChars = 24000;
    var total = _aiChatMessages.reduce(function(s, m) { return s + (m.content ? m.content.length : 0); }, 0);
    while (total > maxChars && _aiChatMessages.length > 1) {
        var removed = _aiChatMessages.shift();
        total -= (removed.content ? removed.content.length : 0);
    }
}

function renderChatMessage(role, content, attachments) {
    var container = getChatContainer();
    var wrapper = document.createElement('div');
    wrapper.style.cssText = 'display:flex;flex-direction:column;' + (role === 'user' ? 'align-items:flex-end' : 'align-items:flex-start');

    var div = document.createElement('div');
    div.className = 'ai-chat-msg ai-chat-msg-' + role;

    if (role === 'assistant') {
        div.innerHTML = renderChatMarkdown(content);
    } else {
        div.textContent = content;
        if (attachments && attachments.length) {
            attachments.forEach(function(att) {
                if (att.mediaType && att.mediaType.indexOf('image/') === 0) {
                    var img = document.createElement('img');
                    img.className = 'chat-msg-image';
                    img.src = 'data:' + att.mediaType + ';base64,' + att.data;
                    img.alt = att.name || '첨부 이미지';
                    div.appendChild(img);
                } else {
                    var chip = document.createElement('div');
                    chip.className = 'chat-msg-file';
                    chip.style.cssText = 'margin-top:6px;padding:6px 10px;border-radius:8px;background:rgba(0,0,0,0.06);font-size:12px;display:inline-block;';
                    chip.textContent = '📄 ' + (att.name || '첨부 파일');
                    div.appendChild(chip);
                }
            });
        }
    }

    var timeDiv = document.createElement('div');
    timeDiv.className = 'ai-chat-msg-time';
    var now = new Date();
    timeDiv.textContent = now.getHours().toString().padStart(2, '0') + ':' + now.getMinutes().toString().padStart(2, '0');

    wrapper.appendChild(div);
    wrapper.appendChild(timeDiv);
    container.appendChild(wrapper);
    container.scrollTop = container.scrollHeight;
    return wrapper;   // 민감정보 입력 점검 거부 시 이 말풍선을 지운다
}

function renderChatError(msg) {
    var container = getChatContainer();
    var div = document.createElement('div');
    div.className = 'ai-chat-msg ai-chat-msg-error';
    div.textContent = msg;
    container.appendChild(div);
    container.scrollTop = container.scrollHeight;
}

function showChatTyping() {
    var container = getChatContainer();
    var div = document.createElement('div');
    div.className = 'ai-chat-typing';
    div.id = 'aiChatTypingIndicator';
    div.innerHTML = '<div class="ai-chat-typing-dot"></div><div class="ai-chat-typing-dot"></div><div class="ai-chat-typing-dot"></div>';
    container.appendChild(div);
    container.scrollTop = container.scrollHeight;
    return div;
}

function hideChatTyping(el) {
    if (el && el.parentNode) el.parentNode.removeChild(el);
}

function renderChatMarkdown(text) {
    if (!text) return '';
    // escapeHtml 먼저
    var s = text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    // 코드 블록 (```)
    s = s.replace(/```(\w*)\n?([\s\S]*?)```/g, function(m, lang, code) {
        return '<pre><code>' + code.trim() + '</code></pre>';
    });
    // 인라인 코드
    s = s.replace(/`([^`]+)`/g, '<code>$1</code>');
    // bold
    // 서버가 가린 값의 별표(900101-1******·ab***@corp.com·010-****-5678)가 굵게 표지로 먹히지 않게 먼저 엔티티로 바꾼다
    // (LLM Guard) — 3개 이상, 또는 '-'·'@' 옆의 2개(11-**-…, ab**@…)만 가림 표시로 본다.
    // 2개를 넓게 잡으면 '**굵게**가' 처럼 조사가 바로 붙는 한국어 굵게가 깨진다.
    s = s.replace(/\*{2,}/g, function(m, off, str) {
        var prev = off > 0 ? str.charAt(off - 1) : '';
        var next = str.charAt(off + m.length);
        var masked = m.length >= 3 || prev === '-' || next === '-' || next === '@';
        return masked ? m.replace(/\*/g, '&#42;') : m;
    });
    s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    // 줄바꿈
    s = s.replace(/\n/g, '<br>');
    // pre 태그 안의 <br> 제거
    s = s.replace(/<pre><code>([\s\S]*?)<\/code><\/pre>/g, function(m, c) {
        return '<pre><code>' + c.replace(/<br>/g, '\n') + '</code></pre>';
    });
    return s;
}

function resetAiChat() {
    _aiChatMessages = [];
    _aiChatContextBuilt = null;
    _aiChatSessionId = null;
    _aiChatRestoreAttempted = true;  // 리셋 후 재복원 차단 (사용자 의도 존중)
    var container = getChatContainer();
    container.innerHTML = '';
    buildChatContext();
    showChatWelcome();
    var badge = document.getElementById('aiChatModelBadge');
    if (badge) badge.textContent = _aiChatModel || '';
}

function confirmNewChat() {
    var m = document.getElementById('newChatModal');
    if (m) m.classList.add('open');
}
function closeNewChatModal() {
    var m = document.getElementById('newChatModal');
    if (m) m.classList.remove('open');
}
function doNewChat() {
    closeNewChatModal();
    resetAiChat();
}

function handleChatKeyDown(e) {
    if (e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        sendChatMessage();
    }
    if (e.key === 'Escape') {
        toggleAiChat();
    }
}

/** 현재 활성 메시지 컨테이너 반환 */
function getChatContainer() {
    return document.getElementById('aiChatMessages');
}
/** 현재 활성 입력 요소 반환 */
function getChatInput() {
    return document.getElementById('aiChatInput');
}
/** 현재 활성 전송 버튼 반환 */
function getChatSendBtn() {
    return document.getElementById('aiChatSendBtn');
}

// ── 플로팅 채팅 확대/축소 토글 ────────────────────────────

function toggleChatExpand() {
    var panel = document.getElementById('aiChatPanel');
    _aiChatExpanded = !_aiChatExpanded;
    var btn = document.getElementById('aiChatExpandBtn');
    if (_aiChatExpanded) {
        panel.classList.add('expanded');
        if (btn) btn.title = '축소';
        if (btn) btn.innerHTML = '<svg viewBox="0 0 24 24" style="width:14px;height:14px;stroke:currentColor;fill:none;stroke-width:2"><path d="M4 14h6v6M20 10h-6V4M14 10l7-7M3 21l7-7"/></svg>';
    } else {
        panel.classList.remove('expanded');
        if (btn) btn.title = '확대';
        if (btn) btn.innerHTML = '<svg viewBox="0 0 24 24" style="width:14px;height:14px;stroke:currentColor;fill:none;stroke-width:2"><path d="M15 3h6v6M9 21H3v-6M21 3l-7 7M3 21l7-7"/></svg>';
    }
    // 스크롤 하단 유지
    var container = getChatContainer();
    setTimeout(function() { container.scrollTop = container.scrollHeight; }, 350);
}

// textarea 자동 높이 조절
(function() {
    var intv = setInterval(function() {
        var ta = document.getElementById('aiChatInput');
        if (!ta) return;
        clearInterval(intv);
        ta.addEventListener('input', function() {
            this.style.height = 'auto';
            this.style.height = Math.min(this.scrollHeight, 100) + 'px';
        });
    }, 500);
})();

// ── 호스트명 칩 인라인 편집 ───────────────────────────────
// 덤프 출처 호스트명(analysis_history.server_name) 수동 편집.
// SSH 전송 시 자동 기록되지만 수동 업로드는 비어 있어 운영자가 직접 입력.
function startHostEdit() {
    var chip = document.querySelector('.host-chip');
    if (!chip || chip.querySelector('.host-chip-input')) return; // 이미 편집 중
    var nameEl = document.getElementById('hostChipName');
    var editBtn = document.getElementById('hostChipEdit');
    if (!nameEl || !editBtn) return;
    var current = nameEl.classList.contains('host-chip-empty') ? '' : nameEl.textContent.trim();

    nameEl.style.display = 'none';
    editBtn.style.display = 'none';

    var input = document.createElement('input');
    input.type = 'text';
    input.className = 'host-chip-input';
    input.value = current;
    input.maxLength = 100;
    input.placeholder = '호스트명 입력';

    var save = document.createElement('button');
    save.type = 'button';
    save.className = 'host-chip-save';
    save.textContent = '저장';

    var cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'host-chip-cancel';
    cancel.textContent = '취소';

    function cleanup() {
        input.remove(); save.remove(); cancel.remove();
        nameEl.style.display = '';
        editBtn.style.display = '';
    }
    cancel.onclick = cleanup;
    save.onclick = function() { saveHostEdit(input.value, cleanup); };
    input.addEventListener('keydown', function(e) {
        if (e.key === 'Enter') { e.preventDefault(); save.onclick(); }
        else if (e.key === 'Escape') { cleanup(); }
    });

    chip.appendChild(input);
    chip.appendChild(save);
    chip.appendChild(cancel);
    input.focus();
    input.select();
}

function saveHostEdit(value, done) {
    Common.fetchJSON('/api/history/' + encodeURIComponent(FILENAME) + '/hostname',
            { method: 'POST', body: JSON.stringify({ hostname: (value || '').trim() }) })
        .then(function(d) {
            var nameEl = document.getElementById('hostChipName');
            var hn = (d && d.hostname) ? d.hostname : '';
            if (hn) {
                nameEl.textContent = hn;
                nameEl.classList.remove('host-chip-empty');
            } else {
                nameEl.textContent = '미지정';
                nameEl.classList.add('host-chip-empty');
            }
            if (done) done();
        })
        .catch(function(e) {
            alert('호스트명 저장 실패: ' + (e && e.message ? e.message : e));
            if (done) done();
        });
}

// ── JVM Heap 칩 (-Xms/-Xmx) ─────────────────────────────────
// 원격 전송 시 ps+/proc 로 자동 수집(analysis_history.jvm_*), 수동 편집·후보 선택·재수집.
// 서버 렌더와 같은 구조를 renderJvmChip 이 다시 그리고, AI 모달 프리필·KPI 서브라벨도 여기서 함께 갱신한다.
function _jvmView() { return (typeof JVM_HEAP !== 'undefined' && JVM_HEAP) ? JVM_HEAP : {}; }

// ⓘ 툴팁 트리거 — 서버 렌더(analyze.html)와 같은 클래스·구조. 실제 팝오버는 krds-tooltip.js 가 [data-tip] 을
// document 위임으로 처리하므로 이렇게 나중에 만든 엘리먼트에도 핸들러 등록 없이 그대로 동작한다.
// 문구는 서버가 만든 v.tipText 를 setAttribute 로 그대로 심는다(줄바꿈·인용 이스케이프 불필요).
function _jvmInfoIcon(tip) {
    var el = document.createElement('span');
    el.className = 'info-icon';
    el.id = 'jvmChipInfo';
    el.tabIndex = 0;
    el.setAttribute('role', 'img');
    el.setAttribute('aria-label', 'JVM 힙 설정 상세 — 출처·신뢰도·수집 시각');
    el.setAttribute('data-tip', tip);
    el.innerHTML = '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="10"/>'
        + '<line x1="12" y1="16" x2="12" y2="12"/><line x1="12" y1="8" x2="12.01" y2="8"/></svg>';
    return el;
}

function renderJvmChip(view) {
    JVM_HEAP = view || {};
    var v = _jvmView();
    var nameEl = document.getElementById('jvmChipName');
    var flagsEl = document.getElementById('jvmChipFlags');
    if (nameEl) {
        if (v.hasValue) {
            nameEl.textContent = 'Xms ' + (v.xms || '-') + ' / Xmx ' + (v.xmx || '-');
            nameEl.classList.remove('host-chip-empty');
        } else {
            nameEl.textContent = '미지정';
            nameEl.classList.add('host-chip-empty');
        }
    }
    if (flagsEl) {
        // 출처(자동 수집)·신뢰도(재기동 후 등)·수집 시각은 ⓘ 툴팁 하나로 모았다 — 배지로 흩어 놓으면 칩이 길어지고
        // 수집 시각은 놓을 자리가 없었다. '후보 N' 만 배지로 남긴다(조치가 필요한 경고).
        flagsEl.innerHTML = '';
        if (v.tipText) flagsEl.appendChild(_jvmInfoIcon(v.tipText));
        if (v.ambiguous) {
            var warn = document.createElement('span');
            warn.className = 'jvm-flag jvm-flag-warn';
            warn.tabIndex = 0;
            warn.textContent = '후보 ' + v.candidateCount;
            warn.setAttribute('data-tip', 'java 프로세스가 여러 개라 자동 확정하지 못했습니다 — 목록(☰)에서 고르세요.');
            flagsEl.appendChild(warn);
        }
        // 마지막 수집에서 java 프로세스 0개(2026-09-16) — 이유를 배지로 남긴다(목록 제한 / java 없음 / 미지원 OS / ps 실행 불가)
        if (v.noCandidate) {
            var nc = document.createElement('span');
            nc.className = 'jvm-flag jvm-flag-warn';
            nc.id = 'jvmChipNoCand';
            nc.tabIndex = 0;
            nc.textContent = v.noCandidate.label;
            nc.setAttribute('data-tip', '마지막 수집' + (v.lastCaptureAt ? '(' + v.lastCaptureAt + ')' : '') + '에서 java 프로세스를 찾지 못했습니다.\n' + v.noCandidate.message);
            flagsEl.appendChild(nc);
        }
    }
    var pick = document.getElementById('jvmChipPick');
    if (pick) pick.style.display = (v.candidateCount > 1) ? '' : 'none';
    var rec = document.getElementById('jvmChipRecollect');
    if (rec) rec.style.display = v.recollectable ? '' : 'none';
    var sub = document.getElementById('kpiXmxSub');
    if (sub) {
        if (v.xmx) {
            sub.textContent = '/ Xmx ' + v.xmx + (v.usedPctOfXmx != null ? ' (' + v.usedPctOfXmx + '%)' : '');
            sub.style.display = '';
        } else {
            sub.style.display = 'none';
        }
    }
}

// AI 분석 모달의 Xms/Xmx 입력이 비어 있으면 수집값으로 채운다(사용자가 지우거나 고친 값은 건드리지 않는다).
function prefillAiJvm() {
    var v = _jvmView();
    var xmsEl = document.getElementById('aiJvmXms');
    var xmxEl = document.getElementById('aiJvmXmx');
    var hint = document.getElementById('aiJvmHint');
    if (!xmsEl || !xmxEl) return;
    var filled = false;
    if (v.xms && !xmsEl.value.trim()) { xmsEl.value = v.xms; filled = true; }
    if (v.xmx && !xmxEl.value.trim()) { xmxEl.value = v.xmx; filled = true; }
    if (hint) {
        if (v.hasValue) {
            var tags = [];
            if (v.sourceLabel) tags.push(v.sourceLabel);
            (v.flagLabels || []).forEach(function(f) { tags.push(f.label); });
            hint.textContent = (filled ? '위 값은 ' : '저장된 값: ') + 'Xms ' + (v.xms || '-') + ' / Xmx ' + (v.xmx || '-')
                + (tags.length ? ' (' + tags.join(' · ') + ')' : '')
                + (v.pid ? ' · pid ' + v.pid : '') + (v.capturedAtShort ? ' · ' + v.capturedAtShort + ' 수집' : '')
                + ' — 다르면 고쳐서 분석하세요.';
            hint.style.display = '';
        } else {
            hint.style.display = 'none';
        }
    }
}

function startJvmEdit() {
    var chip = document.getElementById('jvmChip');
    if (!chip || chip.querySelector('.host-chip-input')) return; // 이미 편집 중
    var v = _jvmView();
    var nameEl = document.getElementById('jvmChipName');
    var flagsEl = document.getElementById('jvmChipFlags');
    var btns = ['jvmChipEdit', 'jvmChipPick', 'jvmChipRecollect'].map(function(id) { return document.getElementById(id); });
    if (!nameEl) return;
    nameEl.style.display = 'none';
    if (flagsEl) flagsEl.style.display = 'none';
    btns.forEach(function(b) { if (b) b.dataset.prevDisplay = b.style.display; if (b) b.style.display = 'none'; });

    function mk(ph, val) {
        var i = document.createElement('input');
        i.type = 'text'; i.className = 'host-chip-input jvm-chip-input'; i.maxLength = 16;
        i.placeholder = ph; i.value = val || '';
        return i;
    }
    var xms = mk('Xms 예: 2g', v.xms);
    var sep = document.createElement('span'); sep.className = 'jvm-chip-sep'; sep.textContent = '/';
    var xmx = mk('Xmx 예: 8g', v.xmx);
    var save = document.createElement('button'); save.type = 'button'; save.className = 'host-chip-save'; save.textContent = '저장';
    var cancel = document.createElement('button'); cancel.type = 'button'; cancel.className = 'host-chip-cancel'; cancel.textContent = '취소';

    function cleanup() {
        [xms, sep, xmx, save, cancel].forEach(function(el) { el.remove(); });
        nameEl.style.display = '';
        if (flagsEl) flagsEl.style.display = '';
        btns.forEach(function(b) { if (b) b.style.display = b.dataset.prevDisplay || ''; });
    }
    cancel.onclick = cleanup;
    save.onclick = function() { saveJvmEdit(xms.value, xmx.value, cleanup); };
    [xms, xmx].forEach(function(i) {
        i.addEventListener('keydown', function(e) {
            if (e.key === 'Enter') { e.preventDefault(); save.onclick(); }
            else if (e.key === 'Escape') { cleanup(); }
        });
    });
    chip.appendChild(xms); chip.appendChild(sep); chip.appendChild(xmx); chip.appendChild(save); chip.appendChild(cancel);
    xms.focus(); xms.select();
}

// 400/404 응답의 {success,error} 를 사람이 읽을 문구로 (함정 14 — fetchJSON 은 JSON 원문을 메시지에 그대로 담는다)
function _jvmErrMsg(e, fallback) {
    try {
        if (e && e.body) { var d = JSON.parse(e.body); if (d && d.error) return d.error; }
    } catch (pe) { _azIgnored('JVM 오류 본문 파싱 실패 — 원문 메시지 사용', pe); }
    return (e && e.message) ? e.message : fallback;
}

function saveJvmEdit(xms, xmx, done) {
    Common.fetchJSON('/api/history/' + encodeURIComponent(FILENAME) + '/jvm-heap',
            { method: 'POST', body: JSON.stringify({ xms: (xms || '').trim(), xmx: (xmx || '').trim() }) })
        .then(function(d) {
            if (d && d.success && d.view) renderJvmChip(d.view);
            if (done) done();
        })
        .catch(function(e) {
            alert('JVM 힙 설정 저장 실패: ' + _jvmErrMsg(e, '알 수 없는 오류'));
            if (done) done();
        });
}

var _jvmPickIndex = null;
function openJvmCandidateModal(candidates) {
    var modal = document.getElementById('jvmPickModal');
    var list = document.getElementById('jvmPickList');
    if (!modal || !list) return;
    _jvmPickIndex = null;
    var confirm = document.getElementById('jvmPickConfirm');
    if (confirm) confirm.disabled = true;
    function render(cs) {
        var esc = window.Common ? Common.escHtml : function(x) { return String(x); };
        if (!cs || !cs.length) { list.innerHTML = '<div style="color:#94a3b8;padding:8px 0">수집된 후보가 없습니다. 재수집(⟳) 하거나 직접 입력하세요.</div>'; return; }
        var h = '';
        cs.forEach(function(c) {
            var tags = '';
            if (c.matched) tags += '<span class="jvm-pick-tag hit">자동 매칭</span>';
            if (c.restarted) tags += '<span class="jvm-pick-tag warn">덤프 이후 기동</span>';
            (c.flagLabels || []).forEach(function(f) { tags += '<span class="jvm-pick-tag">' + esc(f) + '</span>'; });
            var markers = '';
            if (c.markers) Object.keys(c.markers).forEach(function(k) { markers += '<span>' + esc(k) + '=<b>' + esc(c.markers[k]) + '</b></span>'; });
            h += '<label class="jvm-pick-row" data-index="' + esc(c.index) + '">'
               + '<input type="radio" name="jvmPick" value="' + esc(c.index) + '">'
               + '<div style="min-width:0;flex:1">'
               + '<div class="jvm-pick-main">pid ' + esc(c.pid) + ' · ' + esc(c.user || '?') + ' · ' + esc(c.mainClass || '(main 미확인)') + '</div>'
               + '<div class="jvm-pick-meta"><span>Xms <b>' + esc(c.xms || '-') + '</b></span><span>Xmx <b>' + esc(c.xmx || '-') + '</b></span>'
               + (c.startedAt ? '<span>기동 <b>' + esc(c.startedAt) + '</b></span>' : '') + markers + '</div>'
               + (tags ? '<div class="jvm-pick-meta">' + tags + '</div>' : '')
               + '</div></label>';
        });
        list.innerHTML = h;
        list.querySelectorAll('.jvm-pick-row').forEach(function(row) {
            row.addEventListener('change', function() {
                _jvmPickIndex = parseInt(row.dataset.index, 10);
                list.querySelectorAll('.jvm-pick-row').forEach(function(r) { r.classList.toggle('selected', r === row); });
                if (confirm) confirm.disabled = false;
            });
        });
    }
    if (candidates) {
        render(candidates);
        modal.classList.add('open');
        return;
    }
    list.innerHTML = '<div style="color:#94a3b8;padding:8px 0">후보를 불러오는 중…</div>';
    modal.classList.add('open');
    Common.fetchJSON('/api/history/' + encodeURIComponent(FILENAME) + '/jvm-heap')
        .then(function(d) { render(d && d.candidates ? d.candidates : []); })
        .catch(function(e) { list.innerHTML = '<div style="color:#dc2626;padding:8px 0">후보 조회 실패: ' + (window.Common ? Common.escHtml(_jvmErrMsg(e, '')) : '') + '</div>'; });
}

function closeJvmPickModal() {
    var modal = document.getElementById('jvmPickModal');
    if (modal) modal.classList.remove('open');
}

function confirmJvmPick() {
    if (_jvmPickIndex === null) return;
    var btn = document.getElementById('jvmPickConfirm');
    if (btn) btn.disabled = true;
    Common.fetchJSON('/api/history/' + encodeURIComponent(FILENAME) + '/jvm-heap',
            { method: 'POST', body: JSON.stringify({ select: _jvmPickIndex }) })
        .then(function(d) {
            if (d && d.success && d.view) renderJvmChip(d.view);
            closeJvmPickModal();
        })
        .catch(function(e) {
            alert('후보 선택 실패: ' + _jvmErrMsg(e, '알 수 없는 오류'));
            if (btn) btn.disabled = false;
        });
}

function recollectJvm() {
    var btn = document.getElementById('jvmChipRecollect');
    if (btn && btn.disabled) return;
    if (btn) { btn.disabled = true; btn.textContent = '…'; }
    function restore() { if (btn) { btn.disabled = false; btn.innerHTML = '&#8635;'; } }
    Common.fetchJSON('/api/history/' + encodeURIComponent(FILENAME) + '/jvm-heap/recollect', { method: 'POST' })
        .then(function(d) {
            restore();
            if (!d) return;
            if (d.view) renderJvmChip(d.view);
            if (!d.success) { alert('재수집 실패: ' + (d.error || d.code || '')); return; }
            if (d.needsSelection) { openJvmCandidateModal(d.candidates || []); return; }
            // 수집은 끝났지만 java 프로세스를 못 찾음 — 종전엔 아무 반응이 없어 성공인지 실패인지 알 수 없었다(2026-09-16)
            if (d.notice && d.notice.message) { alert('재수집 완료 — JVM 힙 설정을 찾지 못했습니다 [' + (d.notice.label || d.notice.code) + ']\n\n' + d.notice.message); return; }
            if (d.view && d.view.hasValue) alert('재수집 완료 — Xms ' + (d.view.xms || '-') + ' / Xmx ' + (d.view.xmx || '-'));
        })
        .catch(function(e) {
            restore();
            alert('재수집 실패: ' + _jvmErrMsg(e, '알 수 없는 오류'));
        });
}

// ── JEUS Instance/Domain 칩 인라인 편집 ───────────────────
// Instance(jeus.server.name → weblogic.Name) / Domain(jeus.domain.name) 을 System Properties 에서 자동 식별(서버 WasInstanceName).
// 미식별이거나 수동 업로드 덤프는 운영자가 직접 입력(analysis_history.jeus_instance/jeus_domain 영속화).
// 수동값이 비면 자동 식별값(JEUS_*_AUTO)으로 폴백 표시.
function startJeusEdit(field) {
    var chip = document.getElementById('jeusChip-' + field);
    if (!chip || chip.querySelector('.host-chip-input')) return; // 이미 편집 중
    var nameEl = document.getElementById(field === 'instance' ? 'jeusInstanceName' : 'jeusDomainName');
    var editBtn = chip.querySelector('.host-chip-edit');
    if (!nameEl || !editBtn) return;
    var current = nameEl.classList.contains('host-chip-empty') ? '' : nameEl.textContent.trim();

    nameEl.style.display = 'none';
    editBtn.style.display = 'none';

    var input = document.createElement('input');
    input.type = 'text';
    input.className = 'host-chip-input';
    input.value = current;
    input.maxLength = 100;
    input.placeholder = (field === 'instance' ? 'Instance' : 'Domain') + ' 입력';

    var save = document.createElement('button');
    save.type = 'button';
    save.className = 'host-chip-save';
    save.textContent = '저장';

    var cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'host-chip-cancel';
    cancel.textContent = '취소';

    function cleanup() {
        input.remove(); save.remove(); cancel.remove();
        nameEl.style.display = '';
        editBtn.style.display = '';
    }
    cancel.onclick = cleanup;
    save.onclick = function() { saveJeusEdit(field, input.value, cleanup); };
    input.addEventListener('keydown', function(e) {
        if (e.key === 'Enter') { e.preventDefault(); save.onclick(); }
        else if (e.key === 'Escape') { cleanup(); }
    });

    chip.appendChild(input);
    chip.appendChild(save);
    chip.appendChild(cancel);
    input.focus();
    input.select();
}

function saveJeusEdit(field, value, done) {
    var body = {};
    body[field] = (value || '').trim();
    Common.fetchJSON('/api/history/' + encodeURIComponent(FILENAME) + '/jeus',
            { method: 'POST', body: JSON.stringify(body) })
        .then(function(d) {
            applyJeusChip('instance', d ? d.instance : '');
            applyJeusChip('domain', d ? d.domain : '');
            if (done) done();
        })
        .catch(function(e) {
            alert('JEUS 정보 저장 실패: ' + (e && e.message ? e.message : e));
            if (done) done();
        });
}

// 수동값이 있으면 그 값, 없으면 자동 식별값(JEUS_*_AUTO), 둘 다 없으면 '미지정' 표시.
function applyJeusChip(field, manual) {
    var nameEl = document.getElementById(field === 'instance' ? 'jeusInstanceName' : 'jeusDomainName');
    if (!nameEl) return;
    var auto = field === 'instance'
        ? (typeof JEUS_INSTANCE_AUTO !== 'undefined' ? JEUS_INSTANCE_AUTO : '')
        : (typeof JEUS_DOMAIN_AUTO !== 'undefined' ? JEUS_DOMAIN_AUTO : '');
    var eff = (manual && manual.length) ? manual : (auto || '');
    if (eff) {
        nameEl.textContent = eff;
        nameEl.classList.remove('host-chip-empty');
    } else {
        nameEl.textContent = '미지정';
        nameEl.classList.add('host-chip-empty');
    }
}

// ── 초기화 실행 ─────────────────────────────────────────
// Dominator Tree / Histogram 그리드 (패널이 없으면 각자 no-op)
initDomGrid();
initHistGrid();
if (typeof FILENAME !== 'undefined') {
    initAiPanel();
    // 재분석 직후 백그라운드 사전계산이 돌고 있으면 진행 표시를 띄운다
    _domPrecomputeWatch();
}

// ESC 키로 스택트레이스 모달 닫기
document.addEventListener('keydown', function(e) {
    if (e.key === 'Escape') {
        var modal = document.getElementById('stacktraceModal');
        if (modal && modal.classList.contains('open')) {
            closeStacktraceModal();
        }
    }
});


// ═══════════════════════════════════════════════════════════════
// GC 로그 연결 칩 + 패널 (2026-09-14)
//   칩: 이 덤프에 매칭된 GC 로그(자동/수동) · 후보 N · 열기/선택/해제.
//   패널: /api/gc-log/{logfn}/summary?dump={fn} 를 첫 진입 시 1회 조회 → KPI 6장 + 미니 라인 차트(덤프 시각 점선) + 소견 3.
//   사이드바 배지는 배너 탭 클론 때문에 class(.gclog-nav-badge)로만 갱신(함정 8).
// ═══════════════════════════════════════════════════════════════
var _gcLogPanelLoaded = false;
var _gcLogView = null;
var _gcLogChart = null;

function _gcApi(path) { return '/api/history/' + encodeURIComponent(FILENAME) + '/gc-log' + (path || ''); }

function renderGcLogChip(view) {
    _gcLogView = view || { matched: [], candidates: [], count: 0, candidateCount: 0, hasMatch: false };
    var v = _gcLogView;
    var nameEl = document.getElementById('gcLogChipName');
    var flagsEl = document.getElementById('gcLogChipFlags');
    var openBtn = document.getElementById('gcLogChipOpen');
    var unlinkBtn = document.getElementById('gcLogChipUnlink');
    if (nameEl) {
        if (v.hasMatch) {
            nameEl.textContent = v.matched[0].filename + (v.count > 1 ? ' 외 ' + (v.count - 1) : '');
            nameEl.classList.remove('host-chip-empty');
        } else {
            nameEl.textContent = '미연결';
            nameEl.classList.add('host-chip-empty');
        }
    }
    if (flagsEl) {
        flagsEl.innerHTML = '';
        if (v.hasMatch) {
            var f = document.createElement('span'); f.className = 'jvm-flag'; f.textContent = v.matched[0].source === 'auto' ? '자동' : '수동'; flagsEl.appendChild(f);
        } else if (v.candidateCount > 0) {
            var w = document.createElement('span'); w.className = 'jvm-flag jvm-flag-warn'; w.tabIndex = 0; w.textContent = '후보 ' + v.candidateCount;
            w.setAttribute('data-tip', '자동 매칭이 확정하지 못한 GC 로그 후보가 있습니다 — 목록(☰)에서 고르세요.');
            flagsEl.appendChild(w);
        }
    }
    if (openBtn) openBtn.style.display = v.hasMatch ? '' : 'none';
    if (unlinkBtn) unlinkBtn.style.display = v.hasMatch ? '' : 'none';
    document.querySelectorAll('.gclog-nav-badge').forEach(function(b) { b.textContent = v.count; b.style.display = v.count > 0 ? '' : 'none'; });
    if (typeof GC_LOG_MATCHED !== 'undefined') GC_LOG_MATCHED = !!v.hasMatch;
    _gcLogPanelLoaded = false;   // 연결이 바뀌면 패널을 다시 채운다
    var panel = document.getElementById('panel-gc-log');
    if (panel && panel.classList.contains('active')) { _gcLogPanelLoaded = true; loadGcLogPanel(); }
}

function openGcLogPage() {
    if (_gcLogView && _gcLogView.hasMatch) window.location.href = '/gc-log/analyze/' + encodeURIComponent(_gcLogView.matched[0].filename);
}

function unlinkGcLog() {
    if (!confirm('GC 로그 연결을 해제할까요? 해제 후에는 자동 매칭이 다시 연결하지 않습니다.')) return;
    Common.fetchJSON(_gcApi(), { method: 'POST', body: JSON.stringify({ gcLogFilename: null }) })
        .then(function(v) { renderGcLogChip(v); })
        .catch(function(e) { alert('해제 실패: ' + _jvmErrMsg(e, '알 수 없는 오류')); });
}

var _gcLogPick = null, _gcLogPickOptions = [];
function openGcLogPickModal() {
    var modal = document.getElementById('gcLogPickModal');
    var list = document.getElementById('gcLogPickList');
    if (!modal || !list) return;
    _gcLogPick = null;
    var confirmBtn = document.getElementById('gcLogPickConfirm');
    if (confirmBtn) confirmBtn.disabled = true;
    list.innerHTML = '<div style="color:#94a3b8;padding:8px 0">GC 로그 목록을 불러오는 중…</div>';
    modal.classList.add('open');
    var search = document.getElementById('gcLogPickSearch');
    if (search && !search._wired) { search._wired = true; search.addEventListener('input', function() { _renderGcLogPick(search.value); }); }
    Common.fetchJSON(_gcApi('/options')).then(function(d) { _gcLogPickOptions = d.options || []; _renderGcLogPick(search ? search.value : ''); })
        .catch(function(e) { list.innerHTML = '<div style="color:#dc2626;padding:8px 0">조회 실패: ' + Common.escHtml(_jvmErrMsg(e, '')) + '</div>'; });
}
function _renderGcLogPick(q) {
    var list = document.getElementById('gcLogPickList');
    var esc = Common.escHtml;
    q = (q || '').toLowerCase();
    var rows = _gcLogPickOptions.filter(function(o) { return !q || o.filename.toLowerCase().indexOf(q) >= 0 || (o.serverName || '').toLowerCase().indexOf(q) >= 0; });
    if (!rows.length) { list.innerHTML = '<div style="color:#94a3b8;padding:8px 0">GC 로그가 없습니다. <a href="/gc-log">GC 로그 페이지</a>에서 업로드하거나 Servers 에서 전송하세요.</div>'; return; }
    list.innerHTML = rows.map(function(o) {
        var tags = '';
        if (o.linkedHere) tags += '<span class="jvm-pick-tag hit">현재 연결</span>';
        else if (o.matchedDumpFilename) tags += '<span class="jvm-pick-tag warn">다른 덤프에 연결됨: ' + esc(o.matchedDumpFilename) + '</span>';
        if (o.status !== 'SUCCESS') tags += '<span class="jvm-pick-tag">' + esc(o.status) + '</span>';
        return '<label class="jvm-pick-row" data-fn="' + esc(o.filename) + '"><input type="radio" name="gcLogPick" value="' + esc(o.filename) + '">'
            + '<div style="min-width:0;flex:1"><div class="jvm-pick-main">' + esc(o.filename) + '</div>'
            + '<div class="jvm-pick-meta"><span>서버 <b>' + esc(o.serverName || '-') + '</b></span><span>수집기 <b>' + esc(o.collector || '-') + '</b></span>'
            + (o.logStart ? '<span>기간 <b>' + esc(o.logStart) + ' ~ ' + esc(o.logEnd || '') + '</b></span>' : '') + '</div>'
            + (tags ? '<div class="jvm-pick-meta">' + tags + '</div>' : '') + '</div></label>';
    }).join('');
    list.querySelectorAll('.jvm-pick-row').forEach(function(row) {
        row.addEventListener('change', function() {
            _gcLogPick = row.dataset.fn;
            list.querySelectorAll('.jvm-pick-row').forEach(function(r) { r.classList.toggle('selected', r === row); });
            var c = document.getElementById('gcLogPickConfirm'); if (c) c.disabled = false;
        });
    });
}
function closeGcLogPickModal() {
    var modal = document.getElementById('gcLogPickModal');
    if (modal) modal.classList.remove('open');
}
function confirmGcLogPick() {
    if (!_gcLogPick) return;
    var btn = document.getElementById('gcLogPickConfirm');
    if (btn) btn.disabled = true;
    Common.fetchJSON(_gcApi(), { method: 'POST', body: JSON.stringify({ gcLogFilename: _gcLogPick }) })
        .then(function(v) { renderGcLogChip(v); closeGcLogPickModal(); })
        .catch(function(e) { alert('연결 실패: ' + _jvmErrMsg(e, '알 수 없는 오류')); if (btn) btn.disabled = false; });
}

function loadGcLogPanel() {
    var body = document.getElementById('gcLogPanelBody');
    if (!body) return;
    var esc = Common.escHtml;
    var v = _gcLogView;
    function render(view) {
        if (!view || !view.hasMatch) {
            var cands = (view && view.candidates) || [];
            body.innerHTML = '<div class="gcl-panel-empty">이 덤프에 연결된 GC 로그가 없습니다.'
                + (cands.length ? '<br>자동 매칭 후보 <b>' + cands.length + '건</b>이 있습니다 — 목록에서 고르세요.' : '<br>GC 로그를 Servers 에서 전송하거나 GC 로그 페이지에서 업로드한 뒤 연결하세요.')
                + '<div class="btn-row"><button type="button" class="gcl-panel-btn primary" onclick="openGcLogPickModal()">GC 로그 연결</button>'
                + '<a class="gcl-panel-btn" href="/gc-log">GC 로그 페이지</a></div></div>';
            return;
        }
        var logfn = view.matched[0].filename;
        body.innerHTML = '<div class="gcl-panel-empty">요약을 불러오는 중…</div>';
        Common.fetchJSON('/api/gc-log/' + encodeURIComponent(logfn) + '/summary?dump=' + encodeURIComponent(FILENAME))
            .then(function(s) { _renderGcLogPanel(view, s); })
            .catch(function(e) {
                _azFailed('GC 로그 요약 조회 실패', e);
                body.innerHTML = '<div class="gcl-panel-empty">요약을 불러오지 못했습니다: ' + esc(_jvmErrMsg(e, '')) + '<div class="btn-row"><a class="gcl-panel-btn" href="/gc-log/analyze/' + encodeURIComponent(logfn) + '">GC 로그 결과 열기</a></div></div>';
            });
    }
    if (v) render(v);
    else Common.fetchJSON(_gcApi()).then(function(view) { _gcLogView = view; render(view); }).catch(function(e) { _azFailed('GC 로그 연결 조회 실패', e); render(null); });
}

function _renderGcLogPanel(view, s) {
    var body = document.getElementById('gcLogPanelBody');
    var esc = Common.escHtml;
    var m = view.matched[0];
    var link = '/gc-log/analyze/' + encodeURIComponent(m.filename);
    if (!s || !s.available) {
        body.innerHTML = '<div class="gcl-panel-empty">연결된 GC 로그 <b>' + esc(m.filename) + '</b> 는 아직 분석되지 않았습니다(' + esc(m.status || '') + ').'
            + '<div class="btn-row"><a class="gcl-panel-btn primary" href="' + link + '">GC 로그 분석 열기</a></div></div>';
        return;
    }
    var k = s.kpi, meta = s.meta, ps = s.pauseStats, t = s.trend, pos = s.dumpPosition || {};
    var fb = Common.formatBytes;
    function ms(v) { return v == null ? '–' : (v >= 1000 ? (v / 1000).toFixed(2) + ' s' : v.toFixed(1) + ' ms'); }
    function dur(sec) { if (sec == null) return '–'; var x = Math.round(sec); if (x >= 3600) return Math.floor(x / 3600) + 'h ' + ('0' + Math.floor((x % 3600) / 60)).slice(-2) + 'm'; if (x >= 60) return Math.floor(x / 60) + 'm ' + ('0' + (x % 60)).slice(-2) + 's'; return sec.toFixed(1) + 's'; }
    function card(l, val, sub, cls) { return '<div class="gcl-pk ' + (cls || '') + '"><div class="gcl-pk-l">' + esc(l) + '</div><div class="gcl-pk-v" title="' + esc(val) + '">' + esc(val) + '</div>' + (sub ? '<div class="gcl-pk-s">' + esc(sub) + '</div>' : '') + '</div>'; }
    var h = '<div class="gcl-panel-head"><div><div class="gcl-panel-title">' + esc(m.filename) + ' <span class="jvm-flag">' + (m.source === 'auto' ? '자동 매칭' : '수동 연결') + '</span></div>'
        + '<div class="gcl-panel-sub">' + esc(meta.collector) + (meta.jdkVersion ? ' · JDK ' + esc(meta.jdkVersion) : '') + ' · 기간 ' + esc(dur(meta.durationSec))
        + (meta.timeSource !== 'absolute' ? ' · 절대 시각 없음' : '') + (view.count > 1 ? ' · 외 ' + (view.count - 1) + '건 연결' : '') + '</div></div>'
        + '<div style="display:flex;gap:8px"><a class="gcl-panel-btn primary" href="' + link + '">전체 결과 열기</a><button type="button" class="gcl-panel-btn" onclick="openGcLogPickModal()">연결 변경</button></div></div>';
    h += '<div class="gcl-panel-kpis">';
    h += card('처리량', k.throughputPct == null ? '–' : k.throughputPct.toFixed(2) + '%', 'GC 일시정지 합 ' + ms(ps.totalMs), k.throughputPct != null && k.throughputPct < 90 ? 'bad' : k.throughputPct != null && k.throughputPct < 95 ? 'warn' : '');
    h += card('일시정지 p99 · 최대', ms(ps.p99Ms) + ' · ' + ms(ps.maxMs), ps.count + '회', ps.maxMs > 5000 ? 'bad' : ps.maxMs > 1000 ? 'warn' : '');
    var fullRate = k.pressureFullGcPerHour != null ? k.pressureFullGcPerHour : k.fullGcPerHour;   // 명시적 호출 제외 기준(2026-09-15)
    h += card('Full GC', String(k.fullCount), k.fullGcPerHour != null ? '시간당 ' + k.fullGcPerHour.toFixed(2) + '회' + (k.explicitFullCount ? ' · 명시적 ' + k.explicitFullCount + '회' : '') + (d.fullGcSummary ? ' · 압박 ' + d.fullGcSummary.heapPressureCount + '회' : '') : '', fullRate > 6 ? 'bad' : fullRate > 1 ? 'warn' : '');
    var basis = t.basis === 'full' ? 'Full GC' : t.basis === 'remark' ? 'Remark' : t.basis === 'mixed' ? 'Mixed' : '';
    var trendWarn = t.significant != null ? t.significant === true : (t.slopeMbPerHour > 0 && t.r2 > 0.5);
    h += card((basis || '힙') + ' 직후 추세', t.slopeMbPerHour == null ? '–' : (t.slopeMbPerHour >= 0 ? '+' : '') + (Math.abs(t.slopeMbPerHour) < 1 ? t.slopeMbPerHour.toFixed(2) : t.slopeMbPerHour.toFixed(1)) + ' MB/h',
        t.r2 != null ? (t.significant === false ? '누수 신호 아님 · R² ' + t.r2.toFixed(2) : 'R² ' + t.r2.toFixed(2) + (t.excludedWarmup ? ' · 기동 직후 ' + t.excludedWarmup + '점 제외' : '')) : (t.note ? '추세 계산 안 함' : ''), trendWarn ? 'warn' : '');
    h += card('최대 힙 · 마지막 GC 후', fb(k.maxHeapTotalBytes) + ' · ' + fb(k.lastHeapAfterBytes), k.maxHeapTotalBytes && k.lastHeapAfterBytes ? Math.round(100 * k.lastHeapAfterBytes / k.maxHeapTotalBytes) + '% 점유' : '');
    var posTxt = pos.offsetSec == null ? '시각 대조 불가' : (pos.inside ? '로그 시작 후 ' + dur(pos.offsetSec) : (pos.offsetSec < 0 ? '로그 시작 ' + dur(-pos.offsetSec) + ' 전' : '로그 끝 이후'));
    h += card('덤프 시점', posTxt, pos.offsetSec == null ? '절대 시각 없음' : (pos.inside ? '로그 범위 안' : '로그 범위 밖'), pos.offsetSec != null && !pos.inside ? 'warn' : '');
    h += '</div>';
    h += '<div class="gcl-panel-chart"><div style="font-size:13px;font-weight:700;color:#1F2937;margin-bottom:6px">GC 직후 힙 사용량 <span style="font-size:11px;color:#9CA3AF;font-weight:400">x = 기동 후 경과 · 빨간 점선 = 덤프 생성 시점</span></div><div class="gcl-panel-chart-box"><canvas id="gcLogPanelChart"></canvas></div></div>';
    var fs = s.findings || [];
    if (fs.length) {
        h += '<div class="gcl-panel-findings">' + fs.map(function(f) { return '<div class="gcl-pf sev-' + esc(f.severity) + '"><b>[' + esc(f.severity) + '] ' + esc(f.title) + '</b> — ' + esc(f.detail || '') + '</div>'; }).join('')
            + (s.findingsTotal > fs.length ? '<div style="font-size:12px;color:#6B7280">외 ' + (s.findingsTotal - fs.length) + '건 — 전체 결과에서 확인</div>' : '') + '</div>';
    } else {
        h += '<div style="font-size:12px;color:#6B7280;margin-bottom:14px">규칙 기반 이상 징후가 없습니다.</div>';
    }
    body.innerHTML = h;
    _renderGcLogPanelChart(s, pos);
}

function _renderGcLogPanelChart(s, pos) {
    if (typeof Chart === 'undefined') return;
    var ctx = document.getElementById('gcLogPanelChart');
    if (!ctx || !s.series) return;
    if (_gcLogChart) { try { _gcLogChart.destroy(); } catch (e) { _azIgnored('GC 패널 차트 정리', e); } _gcLogChart = null; }
    var sr = s.series;
    var after = [], total = [];
    for (var i = 0; i < sr.uptimeSec.length; i++) {
        after.push({ x: sr.uptimeSec[i], y: sr.heapAfter[i] });
        if (sr.heapTotal[i] != null) total.push({ x: sr.uptimeSec[i], y: sr.heapTotal[i] });
    }
    var datasets = [
        { label: 'GC 직후 사용량', data: after, borderColor: '#2563EB', backgroundColor: 'rgba(37,99,235,.10)', fill: true, borderWidth: 1.5, pointRadius: 0, tension: 0.1 }
    ];
    if (total.length) datasets.push({ label: '총 용량', data: total, borderColor: '#6B7280', borderWidth: 1, pointRadius: 0, stepped: true });
    var yMax = null;
    for (var j = 0; j < total.length; j++) if (yMax == null || total[j].y > yMax) yMax = total[j].y;
    if (yMax == null) for (var q = 0; q < after.length; q++) if (yMax == null || after[q].y > yMax) yMax = after[q].y;
    if (pos && pos.uptimeSec != null && pos.inside) {
        // 덤프 생성 시점 — annotation 플러그인 없이 수직 점선을 dataset 하나로 그린다
        datasets.push({ label: '덤프 생성 시점', data: [{ x: pos.uptimeSec, y: 0 }, { x: pos.uptimeSec, y: yMax || 0 }], borderColor: '#DC2626', borderWidth: 1.5, borderDash: [5, 4], pointRadius: 0, showLine: true });
    }
    function xTick(v) { var x = Math.round(v); if (x >= 3600) return Math.floor(x / 3600) + 'h' + ('0' + Math.floor((x % 3600) / 60)).slice(-2); if (x >= 60) return Math.floor(x / 60) + 'm' + ('0' + (x % 60)).slice(-2); return x + 's'; }
    _gcLogChart = new Chart(ctx, { type: 'line', data: { datasets: datasets }, options: {
        responsive: true, maintainAspectRatio: false, animation: false, interaction: { mode: 'nearest', intersect: false },
        scales: { x: { type: 'linear', ticks: { callback: xTick, maxTicksLimit: 10, font: { size: 10 } }, grid: { color: '#F3F4F6' } },
                  y: { beginAtZero: true, ticks: { callback: function(v) { return (v / 1048576).toFixed(0) + ' MB'; }, font: { size: 10 } }, grid: { color: '#F3F4F6' } } },
        plugins: { legend: { labels: { boxWidth: 12, font: { size: 11 } } },
                   tooltip: { callbacks: { title: function(it) { return it.length ? 'uptime ' + xTick(it[0].parsed.x) : ''; }, label: function(it) { return it.dataset.label + ': ' + Common.formatBytes(it.parsed.y); } } } }
    } });
}
