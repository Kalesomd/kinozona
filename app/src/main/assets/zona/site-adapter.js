/*
 * KINO site-adapter.js
 * Интеграционный слой страницы Zona (и локальной контрольной страницы):
 * классификация экрана, фокус/курсор, диалоги, контекст списка и управление плеером.
 * Не содержит сетевых секретов и не логирует cookies/адреса медиасегментов.
 */
(function () {
    'use strict';
    if (window.__kino) return;

    var FOCUSABLE = 'a[href],button,input:not([type=hidden]),select,textarea,' +
        '[tabindex]:not([tabindex="-1"]),[role="button"],[contenteditable="true"],summary';
    var AD_HOSTS = ['xvacdn77.pupibujisareni.com', 'pupibujisareni.com'];

    // Отношение CSS-пикселя к пикселю View: при adaptive initialScale
    // devicePixelRatio умножается на масштаб visualViewport.
    function pixelRatio() {
        var dpr = window.devicePixelRatio || 1;
        var vv = window.visualViewport;
        if (vv && vv.scale) return dpr * vv.scale;
        return dpr;
    }

    // Видимый фокус для пульта; в режимах курсора и касаний не навязываем обводку.
    try {
        var focusStyle = document.createElement('style');
        focusStyle.id = 'kino-focus-style';
        focusStyle.textContent =
            'html.kino-mode-focus :focus{outline:3px solid #FFD54F !important;outline-offset:2px !important;}' +
            'html.kino-mode-focus video:focus,html.kino-mode-focus body:focus{outline:none !important;}' +
            'html.kino-mode-cursor :focus,html.kino-mode-touch :focus{outline:none !important;}';
        (document.head || document.documentElement).appendChild(focusStyle);
    } catch (e0) { /* ignore */ }

    var state = {
        inputMode: 'focus',
        lastPageKey: '',
        lastPlayerKey: '',
        lastContextKey: '',
        searchTimer: null,
        searchSettledFor: null,
        started: false,
        drivingRestricted: false,
        unavailableFlag: false,
        pendingResume: null,
        lastFocusEl: null
    };

    function bridge(method, payload) {
        try {
            if (window.KinoHost && typeof window.KinoHost[method] === 'function') {
                window.KinoHost[method](typeof payload === 'string' ? payload : JSON.stringify(payload));
            }
        } catch (e) { /* ignore */ }
    }

    function isElement(n) { return !!n && n.nodeType === 1; }

    function allowTextFocus(ms) {
        try {
            if (window.__kinoEarly && typeof window.__kinoEarly.allowTextFocus === 'function') {
                window.__kinoEarly.allowTextFocus(ms || 1800);
            }
        } catch (e) { /* ignore */ }
    }

    function isVisible(el) {
        if (!isElement(el) || !el.getBoundingClientRect) return false;
        if (el.closest && el.closest('.kino-ad-hidden')) return false;
        var r = el.getBoundingClientRect();
        if (r.width < 1 || r.height < 1) return false;
        var s = window.getComputedStyle(el);
        if (!s) return true;
        if (s.display === 'none' || s.visibility === 'hidden' || parseFloat(s.opacity) === 0) return false;
        return true;
    }

    function matchesFocusable(el) {
        try { return !!(el && el.matches && el.matches(FOCUSABLE)); } catch (e) { return false; }
    }

    function isDisabled(el) {
        if (!el) return true;
        if (el.disabled) return true;
        if (el.getAttribute && el.getAttribute('aria-disabled') === 'true') return true;
        return false;
    }

    function focusables() {
        var list = [];
        try {
            var all = document.querySelectorAll(FOCUSABLE);
            for (var i = 0; i < all.length; i++) {
                var el = all[i];
                if (!isVisible(el) || isDisabled(el)) continue;
                if (el.tabIndex < 0) continue;
                if (el.closest && el.closest('[data-kino-no-focus], .kino-ad-hidden')) continue;
                list.push(el);
            }
        } catch (e) { /* ignore */ }
        return list;
    }

    function center(el) {
        var r = el.getBoundingClientRect();
        return { x: r.left + r.width / 2, y: r.top + r.height / 2, r: r };
    }

    function focusElement(el) {
        if (!el) return false;
        if (isTextEntry(el)) allowTextFocus(2000);
        try { el.focus({ preventScroll: true }); } catch (e) { try { el.focus(); } catch (e2) { /* ignore */ } }
        state.lastFocusEl = el;
        try { el.scrollIntoView({ block: 'nearest', inline: 'nearest' }); } catch (e3) { /* ignore */ }
        reportContextSoon();
        return true;
    }

    function moveFocus(direction) {
        var cands = focusables();
        if (!cands.length) return false;
        var active = document.activeElement;
        var idx = cands.indexOf(active);
        var current = idx >= 0 ? center(active) : null;
        var i, el, c;

        if (!current) {
            // Без активного элемента входим в список с ближайшего к начальному краю:
            // вниз/вправо — сверху слева, вверх/влево — снизу справа.
            var best = null;
            var bestScore = Infinity;
            for (i = 0; i < cands.length; i++) {
                el = cands[i];
                c = center(el);
                var score = direction === 'up' || direction === 'left'
                    ? -(direction === 'up' ? c.y : c.x)
                    : (direction === 'down' ? c.y : c.x);
                if (score < bestScore) { best = el; bestScore = score; }
            }
            return focusElement(best);
        }

        var bestNext = null;
        var bestCost = Infinity;
        var cx = current.x, cy = current.y;
        for (i = 0; i < cands.length; i++) {
            el = cands[i];
            if (el === active) continue;
            c = center(el);
            var dx = c.x - cx, dy = c.y - cy;
            var primary, secondary;
            if (direction === 'right') {
                if (dx <= 4) continue;
                primary = dx; secondary = Math.abs(dy);
            } else if (direction === 'left') {
                if (dx >= -4) continue;
                primary = -dx; secondary = Math.abs(dy);
            } else if (direction === 'down') {
                if (dy <= 4) continue;
                primary = dy; secondary = Math.abs(dx);
            } else {
                if (dy >= -4) continue;
                primary = -dy; secondary = Math.abs(dx);
            }
            if (secondary > primary * 8 + 300) continue;
            var cost = primary + secondary * 2.5;
            if (cost < bestCost) { bestCost = cost; bestNext = el; }
        }
        if (!bestNext) return false;
        return focusElement(bestNext);
    }

    function ensureFocus() {
        if (state.inputMode !== 'focus') return false;
        var active = document.activeElement;
        if (active && active !== document.body && active !== document.documentElement &&
            matchesFocusable(active) && isVisible(active) && !isDisabled(active) &&
            !isTextEntry(active)) {
            state.lastFocusEl = active;
            return true;
        }
        if (state.lastFocusEl && document.contains(state.lastFocusEl) && isVisible(state.lastFocusEl) &&
            matchesFocusable(state.lastFocusEl) && !isDisabled(state.lastFocusEl)) {
            return focusElement(state.lastFocusEl);
        }
        var cands = focusables();
        if (!cands.length) return false;
        var best = cands[0];
        var bestScore = Infinity;
        for (var i = 0; i < cands.length; i++) {
            var r = cands[i].getBoundingClientRect();
            if (r.bottom < 0) continue;
            // При первой установке фокуса не выбираем текстовое поле, чтобы
            // экранная клавиатура не открывалась без действия OK.
            var score = Math.abs(r.top) + (r.top < 0 ? 2000 : 0) + Math.abs(r.left) * 0.01 +
                (isTextEntry(cands[i]) ? 1000000 : 0);
            if (score < bestScore) { bestScore = score; best = cands[i]; }
        }
        return focusElement(best);
    }

    function isTextEntry(el) {
        if (!el) return false;
        if (el.isContentEditable) return true;
        if (el.tagName === 'TEXTAREA') return true;
        if (el.tagName === 'INPUT') {
            var t = (el.getAttribute('type') || 'text').toLowerCase();
            return ['text', 'search', 'email', 'url', 'tel', 'password', 'number'].indexOf(t) !== -1;
        }
        return false;
    }

    function viewportPoint(el) {
        var r = el.getBoundingClientRect();
        var dpr = pixelRatio();
        var x = Math.round((r.left + r.width / 2) * dpr);
        var y = Math.round((r.top + r.height / 2) * dpr);
        return x + ',' + y;
    }

    function activateFocus() {
        var el = document.activeElement;
        if (el && el !== document.body && el !== document.documentElement &&
            matchesFocusable(el) && isVisible(el) && !isDisabled(el)) {
            if (isTextEntry(el)) {
                allowTextFocus(2000);
                try { el.focus(); } catch (e) { /* ignore */ }
                return 'ime';
            }
            return 'tap:' + viewportPoint(el);
        }
        // Скрытые элементы управления плеера: OK переключает паузу/воспроизведение.
        var v = getMainVideo();
        if (v && isVisible(v)) {
            if (state.drivingRestricted) return 'restricted';
            try {
                if (v.paused || v.ended) {
                    var p = v.play();
                    if (p && p.catch) p.catch(function () { bridge('onPlayBlocked', 'focus_ok'); });
                } else {
                    v.pause();
                }
                schedulePlayerReport();
                return 'ok';
            } catch (e) { return 'none'; }
        }
        return 'none';
    }

    function blurActive() {
        try {
            var el = document.activeElement;
            if (el && el !== document.body && el.blur) el.blur();
        } catch (e) { /* ignore */ }
        return true;
    }

    function setInputMode(mode) {
        state.inputMode = mode === 'cursor' || mode === 'touch' ? mode : 'focus';
        var root = document.documentElement;
        if (root && root.classList) {
            root.classList.remove('kino-mode-focus', 'kino-mode-cursor', 'kino-mode-touch');
            root.classList.add('kino-mode-' + state.inputMode);
        }
        return state.inputMode;
    }

    // ---------- Диалоги и поиск ----------

    function visibleDialog() {
        var explicit = document.querySelector('.search-dialog, [data-kino-search-dialog]');
        if (explicit && isVisible(explicit)) return explicit;
        var nodes = document.querySelectorAll('[role="dialog"], dialog[open], [class*="modal"], [class*="popup"], [class*="search"]');
        for (var i = 0; i < nodes.length; i++) {
            var el = nodes[i];
            if (!isVisible(el)) continue;
            if (el.getAttribute('role') === 'dialog' || el.tagName === 'DIALOG' || el.querySelector('input')) return el;
        }
        return null;
    }

    function closeTopLayer() {
        var dlg = visibleDialog();
        if (!dlg) return false;
        var closeSel = '[data-kino-close], [aria-label*="Закрыть" i], [title*="Закрыть" i], [class*="close"]';
        var btn = null;
        try { btn = dlg.querySelector(closeSel); } catch (e) { btn = null; }
        function dialogGone() {
            if (!isVisible(dlg)) return true;
            if (dlg.tagName === 'DIALOG' && !dlg.open) return true;
            if (dlg.getAttribute && dlg.getAttribute('aria-hidden') === 'true') return true;
            return false;
        }
        if (btn && isVisible(btn)) {
            try { btn.click(); } catch (e2) { /* ignore */ }
            if (dialogGone()) {
                if (state.inputMode === 'focus') setTimeout(ensureFocus, 0);
                return true;
            }
        }
        var buttons = dlg.querySelectorAll('button, [role="button"]');
        for (var i = 0; i < buttons.length; i++) {
            var b = buttons[i];
            if (!isVisible(b)) continue;
            var t = (b.textContent || '').replace(/\s+/g, ' ').trim();
            if (/^(×|✕|✖|x|закрыть|отмена)$/i.test(t)) {
                try { b.click(); } catch (e3) { /* ignore */ }
                if (dialogGone()) {
                    if (state.inputMode === 'focus') setTimeout(ensureFocus, 0);
                    return true;
                }
            }
        }
        try {
            var ev = new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true });
            dlg.dispatchEvent(ev);
            document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true }));
        } catch (e4) { /* ignore */ }
        var closed = dialogGone();
        if (closed) {
            try {
                if (window.localStorage && localStorage.getItem('mary-spotlight-modal') === 'true') {
                    localStorage.setItem('mary-spotlight-modal', 'false');
                }
            } catch (e5) { /* ignore */ }
            if (state.inputMode === 'focus') setTimeout(ensureFocus, 0);
        }
        return closed;
    }

    function queryInput(dlg) {
        if (!dlg) return null;
        return dlg.querySelector('input[type="search"], input[type="text"], input:not([type])');
    }

    function checkEmptySearch() {
        var dlg = visibleDialog();
        if (!dlg) return false;
        var explicit = dlg.querySelector('[data-kino-empty]');
        if (explicit && isVisible(explicit)) return true;
        var input = queryInput(dlg);
        var q = input && input.value ? input.value.trim() : '';
        if (q.length < 2) return false;
        if (state.searchSettledFor !== q) return false;
        var loading = dlg.querySelector('[class*="loading"], [class*="spinner"], [aria-busy="true"]');
        if (loading && isVisible(loading)) return false;
        var results = dlg.querySelectorAll('a[href*=".html"], [data-kino-result], [class*="result"] a, [class*="card"] a, [class*="result-item"]');
        var visibleResults = 0;
        for (var i = 0; i < results.length; i++) {
            if (isVisible(results[i])) visibleResults++;
        }
        if (visibleResults > 0) return false;
        var txt = (dlg.textContent || '').toLowerCase();
        if (/(ничего не найдено|не найдено|нет результатов|результатов не найдено|ничего не нашлось)/.test(txt)) return true;
        var container = dlg.querySelector('[class*="result"], [class*="list"]');
        return !!(container && isVisible(container));
    }

    // ---------- Классификация страницы ----------

    function detectPageKind() {
        var marked = '';
        try {
            marked = (document.body && document.body.getAttribute('data-kino-page')) ||
                document.documentElement.getAttribute('data-kino-page') || '';
        } catch (e) { marked = ''; }
        if (marked === 'catalog' || marked === 'card' || marked === 'other') return marked;
        var host = (location.hostname || '').toLowerCase();
        if (host === 'ru7.zona-tv.link') {
            var p = location.pathname || '/';
            if (/^\/\d+-[^/]+\.html?$/i.test(p)) return 'card';
            if (p === '/' || p === '' || /compilations|genre|filter|favorite|izbrannoe|podborki/i.test(p)) return 'catalog';
            return 'other';
        }
        return 'other';
    }

    function reportPage(force) {
        var kind = detectPageKind();
        var empty = checkEmptySearch();
        var dlgOpen = !!visibleDialog();
        var title = (document.title || '').replace(/\s+/g, ' ').trim().slice(0, 120);
        var key = kind + '|' + empty + '|' + dlgOpen + '|' + title;
        if (!force && key === state.lastPageKey) return;
        state.lastPageKey = key;
        bridge('onPageState', { kind: kind, emptySearch: empty, dialogOpen: dlgOpen, title: title });
    }

    // ---------- Плеер ----------

    function getMainVideo() {
        var videos = [];
        try {
            var own = document.querySelectorAll('video');
            for (var i = 0; i < own.length; i++) videos.push(own[i]);
            var frames = document.querySelectorAll('iframe');
            for (var f = 0; f < frames.length; f++) {
                try {
                    var doc = frames[f].contentDocument;
                    if (!doc) continue;
                    var inner = doc.querySelectorAll('video');
                    for (var j = 0; j < inner.length; j++) videos.push(inner[j]);
                } catch (e) { /* cross-origin iframe */ }
            }
        } catch (e2) { /* ignore */ }
        var best = null, bestScore = -1;
        for (var k = 0; k < videos.length; k++) {
            var v = videos[k];
            try {
                if (v.closest && v.closest('.kino-ad-hidden, .preroll-overlay, [data-kino-ad]')) continue;
                var src = (v.currentSrc || v.src || '').toLowerCase();
                if (src && AD_HOSTS.some(function (h) { return src.indexOf(h) !== -1; })) continue;
                if (!isVisible(v)) continue;
                var r = v.getBoundingClientRect();
                var score = r.width * r.height + (v.paused ? 0 : 1000000) + (v.currentTime > 0 ? 100000 : 0);
                if (score > bestScore) { bestScore = score; best = v; }
            } catch (e3) { /* ignore */ }
        }
        return best;
    }

    function canSeekVideo(v) {
        if (!v) return false;
        try {
            if (!isFinite(v.duration) || v.duration <= 0) return false;
            return !!(v.seekable && v.seekable.length > 0);
        } catch (e) { return false; }
    }

    function playerMarkedUnavailable() {
        try {
            if (document.body && document.body.getAttribute('data-kino-player-unavailable') === 'true') return true;
        } catch (e) { /* ignore */ }
        return false;
    }

    function computePlayer() {
        if (playerMarkedUnavailable()) {
            return { state: 'unavailable', canSeek: false, controllable: false, position: null, duration: null };
        }
        var v = getMainVideo();
        if (!v) return { state: 'idle', canSeek: false, controllable: false, position: null, duration: null };
        if (state.unavailableFlag || v.error) {
            return { state: 'unavailable', canSeek: false, controllable: false, position: null, duration: null };
        }
        var st;
        try {
            if (!v.paused && !v.ended) st = v.readyState >= 3 ? 'playing' : 'loading';
            else st = 'paused';
        } catch (e) { st = 'loading'; }
        var pos = null, dur = null;
        try { if (isFinite(v.currentTime) && v.currentTime >= 0) pos = Math.round(v.currentTime * 10) / 10; } catch (e2) { /* ignore */ }
        try { if (isFinite(v.duration) && v.duration > 0) dur = Math.round(v.duration * 10) / 10; } catch (e3) { /* ignore */ }
        return { state: st, canSeek: canSeekVideo(v), controllable: true, position: pos, duration: dur };
    }

    function reportPlayer(force) {
        var p = computePlayer();
        var key = p.state + '|' + p.canSeek + '|' + p.controllable + '|' +
            (p.state === 'playing' || p.state === 'paused' ? Math.round(p.position || 0) : '') + '|' + (p.duration || '');
        if (!force && key === state.lastPlayerKey) return;
        state.lastPlayerKey = key;
        bridge('onPlayerState', {
            state: p.state,
            canSeek: p.canSeek,
            controllable: p.controllable,
            position: p.position === null ? -1 : p.position,
            duration: p.duration === null ? -1 : p.duration
        });
    }

    var playerReportTimer = null;
    function schedulePlayerReport() {
        if (playerReportTimer) return;
        playerReportTimer = setTimeout(function () { playerReportTimer = null; reportPlayer(false); }, 60);
    }

    function seekBy(delta) {
        if (state.drivingRestricted) return false;
        var v = getMainVideo();
        if (!v || !canSeekVideo(v)) return false;
        try {
            var t = Math.max(0, Math.min(v.duration, v.currentTime + delta));
            v.currentTime = t;
            state.started = true;
            schedulePlayerReport();
            return true;
        } catch (e) { return false; }
    }

    function playVideo() {
        if (state.drivingRestricted) return 'restricted';
        var v = getMainVideo();
        if (!v) return 'no';
        try {
            var p = v.play();
            state.started = true;
            if (p && p.then) {
                p.then(function () { schedulePlayerReport(); }).catch(function () { bridge('onPlayBlocked', 'play'); });
            }
            schedulePlayerReport();
            return 'ok';
        } catch (e) { return 'blocked'; }
    }

    function pauseVideo() {
        var v = getMainVideo();
        if (!v) return false;
        try { v.pause(); } catch (e) { /* ignore */ }
        schedulePlayerReport();
        return true;
    }

    function togglePlay() {
        if (state.drivingRestricted) return 'restricted';
        var v = getMainVideo();
        if (!v) return 'no';
        try {
            if (v.paused || v.ended) return playVideo();
            v.pause();
            schedulePlayerReport();
            return 'paused';
        } catch (e) { return 'no'; }
    }

    function pauseForBackground() {
        var v = getMainVideo();
        if (v) {
            try { v.pause(); } catch (e) { /* ignore */ }
        }
        reportPlayer(true);
        return true;
    }

    function applyResume(seconds) {
        if (!isFinite(seconds) || seconds <= 5) return false;
        state.pendingResume = seconds;
        return tryApplyResume();
    }

    function tryApplyResume() {
        var sec = state.pendingResume;
        if (sec === null) return false;
        var v = getMainVideo();
        if (!v || !canSeekVideo(v) || !isFinite(v.duration) || sec >= v.duration - 2) return false;
        if (Math.abs(v.currentTime - sec) >= 3) {
            try { v.currentTime = sec; } catch (e) { return false; }
        }
        state.pendingResume = null;
        schedulePlayerReport();
        return true;
    }

    function getPlayerCenter() {
        var v = getMainVideo();
        if (!v) return '';
        return viewportPoint(v);
    }

    // ---------- Классификация курсорного нажатия и полноэкранный режим ----------

    /**
     * Возвращает 'immediate' для обычных интерактивных элементов (ссылки,
     * кнопки, поля), чтобы клик курсором срабатывал без задержки, и 'defer'
     * для поверхности видео/фона — там короткое ожидание позволяет отличить
     * одиночный клик от двойного нажатия для переключения полного экрана.
     */
    function classifyTap(px, py, widthPx, heightPx) {
        var w = Number(widthPx) || 0;
        var h = Number(heightPx) || 0;
        if (w <= 0 || h <= 0) return 'immediate';
        var x = Number(px) * (window.innerWidth / w);
        var y = Number(py) * (window.innerHeight / h);
        var el = null;
        try { el = document.elementFromPoint(x, y); } catch (e) { el = null; }
        if (!el) return 'defer';
        try {
            // Поверхность плеера (включая iframe и перекрывающие её контролы)
            // всегда откладывает клик, чтобы двойное нажатие переключало полный
            // экран на всех плеерах, а не только там, где видео без оверлея.
            if (el.closest && el.closest(
                'video,#oframeplayer,[data-kino-player],[data-kino-video-surface],[class*="pjs"],iframe'
            )) {
                return 'defer';
            }
            if (el.closest && el.closest(
                'a[href],button,input:not([type="hidden"]),select,textarea,label,summary,' +
                '[role="button"],[contenteditable="true"],[onclick]'
            )) {
                allowTextFocus(1800);
                return 'immediate';
            }
        } catch (e2) { /* ignore */ }
        return 'defer';
    }

    function playerFrame() {
        var wrap = document.querySelector('#oframeplayer');
        if (wrap) return wrap;
        var frames = document.querySelectorAll('iframe');
        var best = null, bestArea = 0;
        for (var i = 0; i < frames.length; i++) {
            try {
                var f = frames[i];
                if (!isVisible(f)) continue;
                var r = f.getBoundingClientRect();
                // Только крупный плеерный iframe, не рекламные баннеры.
                if (r.width < 300 || r.height < 150) continue;
                var area = r.width * r.height;
                if (area > bestArea) { bestArea = area; best = f; }
            } catch (e) { /* ignore */ }
        }
        return best;
    }

    function fullscreenTarget() {
        var v = getMainVideo();
        if (!v) {
            // Плеер в cross-origin iframe: видео недоступно из оболочки, но
            // сам iframe можно перевести в полный экран — плеер растянется.
            var f = playerFrame();
            if (f && (typeof f.requestFullscreen === 'function' ||
                typeof f.webkitRequestFullscreen === 'function')) return f;
            return null;
        }
        var target = null;
        try {
            target = v.closest('#oframeplayer') ||
                v.closest('[data-kino-player],#player,.player');
        } catch (e) { target = null; }
        if (!target) target = v;
        if (typeof target.requestFullscreen !== 'function' &&
            typeof target.webkitRequestFullscreen !== 'function') {
            target = v;
        }
        try {
            if (typeof target.requestFullscreen !== 'function' &&
                typeof target.webkitRequestFullscreen !== 'function') return null;
        } catch (e2) { return null; }
        return target;
    }

    var fullscreenProxy = null;
    function removeFullscreenProxy() {
        if (fullscreenProxy && fullscreenProxy.parentNode) {
            fullscreenProxy.parentNode.removeChild(fullscreenProxy);
        }
        fullscreenProxy = null;
        try {
            var stale = document.getElementById('kino-fullscreen-tap-proxy');
            if (stale && stale.parentNode) stale.parentNode.removeChild(stale);
        } catch (e) { /* ignore */ }
    }

    /**
     * Временная прозрачная площадка, принимающая синтетическое касание от
     * оболочки: оно даёт странице пользовательскую активацию для
     * requestFullscreen(), не запуская элементы управления сайта.
     */
    function armFullscreenGesture() {
        if (document.fullscreenElement) return 'already';
        var target = fullscreenTarget();
        if (!target) return 'none';
        removeFullscreenProxy();
        var host = document.body || document.documentElement;
        if (!host) return 'none';
        var p = document.createElement('div');
        p.id = 'kino-fullscreen-tap-proxy';
        p.setAttribute('aria-hidden', 'true');
        p.style.cssText =
            'position:fixed!important;inset:0!important;left:0!important;top:0!important;' +
            'width:100vw!important;height:100vh!important;z-index:2147483647!important;' +
            'background:transparent!important;pointer-events:auto!important;';
        ['pointerdown', 'pointerup', 'touchstart', 'touchend',
            'mousedown', 'mouseup', 'click'].forEach(function (name) {
            p.addEventListener(name, function (ev) {
                try { ev.stopPropagation(); } catch (e0) { /* ignore */ }
            }, false);
        });
        host.appendChild(p);
        fullscreenProxy = p;
        return 'video';
    }

    function completeFullscreenGesture() {
        removeFullscreenProxy();
        if (document.fullscreenElement) return 'already';
        var target = fullscreenTarget();
        if (!target) return 'none';
        try {
            if (typeof target.requestFullscreen === 'function') {
                var p = target.requestFullscreen();
                if (p && typeof p.catch === 'function') {
                    p.catch(function () {
                        try {
                            if (window.KinoHost && typeof window.KinoHost.onGesture === 'function') {
                                window.KinoHost.onGesture('fullscreen_failed');
                            }
                        } catch (e1) { /* ignore */ }
                    });
                }
                return 'ok';
            }
            if (typeof target.webkitRequestFullscreen === 'function') {
                target.webkitRequestFullscreen();
                return 'ok';
            }
        } catch (e) { return 'err'; }
        return 'none';
    }

    // Ограничение движения: блокируем любой запуск медиа, включая кнопки самого сайта.
    try {
        if (window.HTMLMediaElement && HTMLMediaElement.prototype && HTMLMediaElement.prototype.play) {
            var nativeMediaPlay = HTMLMediaElement.prototype.play;
            HTMLMediaElement.prototype.play = function () {
                if (state.drivingRestricted) {
                    try { this.pause(); } catch (e) { /* ignore */ }
                    try { return Promise.reject(new Error('driving_restriction')); }
                    catch (e2) { return undefined; }
                }
                return nativeMediaPlay.apply(this, arguments);
            };
        }
    } catch (ePlay) { /* ignore */ }

    function setDrivingRestricted(flag) {
        state.drivingRestricted = flag === '1' || flag === 'true' || flag === true;
        if (state.drivingRestricted) {
            try {
                var allVideos = document.querySelectorAll('video');
                for (var i = 0; i < allVideos.length; i++) allVideos[i].pause();
            } catch (e) { /* ignore */ }
            pauseVideo();
        }
        schedulePlayerReport();
        return true;
    }

    // ---------- Прокрутка и контекст ----------

    function scrollAt(px, py, dxPx, dyPx) {
        var dpr = pixelRatio();
        var x = px / dpr, y = py / dpr;
        var dx = dxPx / dpr, dy = dyPx / dpr;
        var el = null;
        try { el = document.elementFromPoint(x, y); } catch (e) { el = null; }
        var node = el;
        while (node && node !== document.body && node !== document.documentElement) {
            var s = window.getComputedStyle(node);
            var canY = s && /(auto|scroll)/.test(s.overflowY) && node.scrollHeight > node.clientHeight + 4;
            var canX = s && /(auto|scroll)/.test(s.overflowX) && node.scrollWidth > node.clientWidth + 4;
            if ((Math.abs(dy) > 0 && canY) || (Math.abs(dx) > 0 && canX)) {
                if (Math.abs(dx) > 0 && canX) node.scrollLeft += dx;
                if (Math.abs(dy) > 0 && canY) node.scrollTop += dy;
                return true;
            }
            node = node.parentElement;
        }
        window.scrollBy(dx, dy);
        return true;
    }

    function cssEscape(value) {
        if (window.CSS && CSS.escape) return CSS.escape(value);
        return String(value).replace(/[^a-zA-Z0-9_-]/g, function (c) { return '\\' + c; });
    }

    function anchorFor(el) {
        if (!isElement(el) || el === document.body || el === document.documentElement) return '';
        try {
            if (el.id) return '#' + cssEscape(el.id);
            var attrs = ['data-kino-id', 'data-testid', 'data-id', 'name', 'aria-label'];
            for (var i = 0; i < attrs.length; i++) {
                var v = el.getAttribute(attrs[i]);
                if (v && v.length <= 80) {
                    return el.tagName.toLowerCase() + '[' + attrs[i] + '="' + v.replace(/"/g, '\\"') + '"]';
                }
            }
            var parts = [];
            var node = el;
            var depth = 0;
            while (node && node.nodeType === 1 && node !== document.body && depth < 4) {
                var part = node.tagName.toLowerCase();
                if (node.id) { parts.unshift('#' + cssEscape(node.id)); break; }
                var parent = node.parentElement;
                if (parent) {
                    var same = 0, index = 0;
                    for (var c = 0; c < parent.children.length; c++) {
                        if (parent.children[c].tagName === node.tagName) {
                            same++;
                            if (parent.children[c] === node) index = same;
                        }
                    }
                    if (same > 1) part += ':nth-of-type(' + index + ')';
                }
                parts.unshift(part);
                node = node.parentElement;
                depth++;
            }
            var sel = parts.join(' > ');
            return sel.length <= 140 ? sel : '';
        } catch (e) { return ''; }
    }

    function currentScroll() {
        return Math.round(window.scrollY || window.pageYOffset || (document.documentElement && document.documentElement.scrollTop) || 0);
    }

    var contextTimer = null;
    function reportContext() {
        contextTimer = null;
        var anchor = anchorFor(state.lastFocusEl || document.activeElement);
        var url = location.href;
        var scroll = currentScroll();
        var key = url + '|' + scroll + '|' + anchor;
        if (key === state.lastContextKey) return;
        state.lastContextKey = key;
        bridge('onScroll', { url: url, scroll: scroll, anchor: anchor });
    }
    function reportContextSoon(delay) {
        if (contextTimer) return;
        contextTimer = setTimeout(reportContext, delay || 250);
    }

    function restoreContext(scroll, anchor) {
        var max = 0;
        try {
            max = Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0) - window.innerHeight;
        } catch (e) { max = 0; }
        var target = Math.max(0, Math.min(scroll || 0, Math.max(0, max)));
        try { window.scrollTo(0, target); } catch (e2) { /* ignore */ }
        if (anchor) {
            var el = null;
            try { el = document.querySelector(anchor); } catch (e3) { el = null; }
            if (el) {
                if (state.inputMode === 'focus' && matchesFocusable(el) && isVisible(el) && !isDisabled(el)) {
                    focusElement(el);
                } else {
                    var r = el.getBoundingClientRect();
                    if (r.top < 0 || r.bottom > window.innerHeight) {
                        try { el.scrollIntoView({ block: 'nearest' }); } catch (e4) { /* ignore */ }
                    }
                }
            }
        }
        return true;
    }

    // ---------- Наблюдение за страницей ----------

    var pageTimer = null;
    function schedulePageReport(delay) {
        if (pageTimer) return;
        pageTimer = setTimeout(function () { pageTimer = null; reportPage(false); }, delay || 250);
    }

    function installObservers() {
        try {
            var obs = new MutationObserver(function () { schedulePageReport(300); });
            if (document.body) {
                obs.observe(document.body, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['data-kino-page', 'data-kino-player-unavailable', 'hidden', 'class', 'open']
                });
            }
        } catch (e) { /* ignore */ }

        document.addEventListener('input', function (ev) {
            var t = ev.target;
            if (!t || !t.closest) return;
            var dlg = visibleDialog();
            if (!dlg || !dlg.contains(t)) return;
            schedulePageReport(150);
            var q = (t.value || '').trim();
            if (state.searchTimer) clearTimeout(state.searchTimer);
            state.searchSettledFor = null;
            state.searchTimer = setTimeout(function () {
                state.searchTimer = null;
                state.searchSettledFor = q;
                reportPage(true);
            }, 1200);
        }, true);

        document.addEventListener('focusin', function () {
            state.lastFocusEl = document.activeElement;
            reportContextSoon(300);
        }, true);

        window.addEventListener('scroll', function () { reportContextSoon(250); }, { passive: true });
        window.addEventListener('resize', function () { reportContextSoon(300); }, { passive: true });
        window.addEventListener('popstate', function () { schedulePageReport(100); });
        window.addEventListener('hashchange', function () { schedulePageReport(100); });
        window.addEventListener('pagehide', function () { reportContext(); });

        // Медиасобытия плеера (не всплывают — используем capture).
        ['play', 'playing', 'pause', 'ended', 'waiting', 'stalled', 'seeking', 'seeked',
            'loadedmetadata', 'durationchange', 'error', 'canplay', 'timeupdate'].forEach(function (name) {
            document.addEventListener(name, function (ev) {
                var t = ev.target;
                if (!t || t.tagName !== 'VIDEO') return;
                if (name === 'play' || name === 'playing') {
                    state.started = true;
                    state.unavailableFlag = false;
                }
                if (name === 'error') {
                    // Ошибка рекламного видео не должна помечать основной плеер недоступным.
                    var v = getMainVideo();
                    if (v && v === t) state.unavailableFlag = true;
                }
                if (name === 'loadedmetadata') tryApplyResume();
                if (name === 'timeupdate') schedulePlayerReport();
                else schedulePlayerReport();
            }, true);
        });

        try {
            new MutationObserver(function (mutations) {
                for (var i = 0; i < mutations.length; i++) {
                    if (mutations[i].addedNodes.length > 0 || mutations[i].removedNodes.length > 0) {
                        schedulePlayerReport();
                        break;
                    }
                }
            }).observe(document.documentElement, { childList: true, subtree: true });
        } catch (e2) { /* ignore */ }

        setInterval(function () {
            reportPage(false);
            reportPlayer(false);
        }, 1000);
    }

    function refresh() {
        reportPage(true);
        reportPlayer(true);
        return true;
    }

    window.__kino = {
        moveFocus: moveFocus,
        ensureFocus: ensureFocus,
        activateFocus: activateFocus,
        blurActive: blurActive,
        setInputMode: setInputMode,
        closeTopLayer: closeTopLayer,
        refresh: refresh,
        scrollAt: scrollAt,
        restoreContext: restoreContext,
        togglePlay: togglePlay,
        playVideo: playVideo,
        pauseVideo: pauseVideo,
        pauseForBackground: pauseForBackground,
        seekBy: seekBy,
        applyResume: applyResume,
        getPlayerCenter: getPlayerCenter,
        classifyTap: classifyTap,
        armFullscreenGesture: armFullscreenGesture,
        completeFullscreenGesture: completeFullscreenGesture,
        allowTextFocus: function (ms) { allowTextFocus(ms); return true; },
        setDrivingRestricted: setDrivingRestricted,
        reportPage: function () { reportPage(true); return true; }
    };

    installObservers();
    setInputMode('focus');
    setTimeout(function () {
        reportPage(true);
        reportPlayer(true);
    }, 50);
})();
