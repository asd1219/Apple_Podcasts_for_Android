(function () {
    'use strict';

    if (window.__applePodcastsBridgeInstalled) {
        if (window.__applePodcastsBridge && typeof window.__applePodcastsBridge.requestSync === 'function') {
            window.__applePodcastsBridge.requestSync();
        }
        return;
    }
    window.__applePodcastsBridgeInstalled = true;

    const siteActionHandlers = Object.create(null);
    const trackedElements = new WeakSet();

    const mediaSessionMeta = {
        title: '',
        artist: '',
        album: '',
        artworkUrl: ''
    };
    let mediaSessionPlaybackState = 'none';
    const mediaSessionPosition = {
        duration: 0,
        position: 0,
        playbackRate: 1.0,
        updatedAt: 0
    };

    let activeMedia = null;
    let fadedByTimer = false;
    let savedVolume = 1.0;
    let delayedVolumeRestoreTimer = null;
    let stopAtEpisodeEnd = false;
    let lockedEpisode = { title: '', src: '' };
    let cachedArtworkForTitle = { title: '', url: '' };
    let suppressAutoplayUntilMs = 0;
    let lastUserActivateAtMs = 0;
    let lastSyncSentAtMs = 0;
    let pendingSyncTimer = null;
    let pendingPlayAttempt = null;
    let playAttemptSeq = 0;
    let lastFailureSentAtMs = 0;
    let lastFailureKey = '';
    let lastDrmFailure = null;
    let lastDrmSuccessAtMs = 0;
    let lastApiAuthError = null;
    let pointerDownClient = { x: -1, y: -1 };

    function normalizeArtworkUrl(rawUrl) {
        if (typeof rawUrl !== 'string') {
            return '';
        }
        let url = rawUrl.trim();
        if (!url) {
            return '';
        }
        if (url.startsWith('//')) {
            url = 'https:' + url;
        }
        try {
            url = new URL(url, window.location.href).href;
        } catch (_) {
            // Keep raw URL if resolution fails
        }
        if (url.indexOf('mzstatic.com') !== -1) {
            url = url
                .replace(/\{w\}/g, '600')
                .replace(/\{h\}/g, '600')
                .replace(/\{c\}/g, 'bb')
                .replace(/\{f\}/g, 'jpg')
                .replace(/\.avif(\?.*)?$/i, '.jpg$1');
        }
        return url;
    }

    function selectLargestArtwork(artworkList) {
        if (!artworkList || typeof artworkList.length !== 'number' || artworkList.length === 0) {
            return '';
        }
        let bestUrl = '';
        let bestArea = -1;
        for (let i = 0; i < artworkList.length; i++) {
            const item = artworkList[i];
            if (!item || typeof item.src !== 'string' || !item.src) {
                continue;
            }
            const resolvedSrc = normalizeArtworkUrl(item.src);
            if (!resolvedSrc) {
                continue;
            }
            let area = 0;
            if (typeof item.sizes === 'string') {
                const match = item.sizes.match(/(\d+)\s*[xX]\s*(\d+)/);
                if (match) {
                    area = parseInt(match[1], 10) * parseInt(match[2], 10);
                }
            }
            if (area > bestArea || (area === 0 && bestArea <= 0)) {
                bestArea = area;
                bestUrl = resolvedSrc;
            }
        }
        return bestUrl;
    }

    function walkDomAndShadow(root, visitor) {
        if (!root) {
            return;
        }
        try {
            visitor(root);
            const allNodes = root.querySelectorAll('*');
            for (let i = 0; i < allNodes.length; i++) {
                const shadow = allNodes[i].shadowRoot;
                if (shadow) {
                    walkDomAndShadow(shadow, visitor);
                }
            }
        } catch (_) {
            // Ignore cross-origin or detached tree issues
        }
    }

    function collectMediaElements(root, result) {
        walkDomAndShadow(root, function (scope) {
            const direct = scope.querySelectorAll('audio, video');
            for (let i = 0; i < direct.length; i++) {
                result.push(direct[i]);
            }
        });
    }

    function pickSrcFromSrcset(srcset) {
        if (typeof srcset !== 'string' || !srcset.trim()) {
            return '';
        }
        const parts = srcset.split(',');
        let bestUrl = '';
        let bestWidth = -1;
        for (let i = 0; i < parts.length; i++) {
            const tokens = parts[i].trim().split(/\s+/);
            if (!tokens[0]) {
                continue;
            }
            const widthMatch = tokens[1] ? tokens[1].match(/(\d+)w/i) : null;
            const width = widthMatch ? parseInt(widthMatch[1], 10) : 0;
            if (width > bestWidth || (width === 0 && bestWidth <= 0)) {
                bestWidth = width;
                bestUrl = tokens[0];
            }
        }
        return bestUrl;
    }

    function isValidPlayerContainer(el) {
        if (!el || el === document.body || el === document.documentElement) {
            return false;
        }
        const tag = el.tagName ? el.tagName.toLowerCase() : '';
        if (tag === 'main' || tag === 'header' || tag === 'nav') {
            return false;
        }
        try {
            if (el.closest && (el.closest('nav') || el.closest('main li') || el.closest('main article'))) {
                return false;
            }
            if (el.querySelector && el.querySelector('main')) {
                return false;
            }
        } catch (_) {
            // Ignore selector errors on detached or shadow roots
        }
        const rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
        if (rect && rect.height > 0 && window.innerHeight > 0) {
            const isDialog =
                (el.getAttribute && el.getAttribute('role') === 'dialog') ||
                (el.closest && Boolean(el.closest('[role="dialog"]')));
            if (!isDialog && rect.height > Math.max(320, window.innerHeight * 0.55)) {
                return false;
            }
        }
        return true;
    }

    function findPlayerContainers() {
        const containers = [];
        const seen = new WeakSet();
        const selector =
            'amp-chrome-player, amp-lcd, amp-ambient-player, ' +
            '[class*="chrome-player" i], [class*="mini-player" i], [class*="now-playing" i], ' +
            '[class*="player-bar" i], [class*="audio-player" i], [class*="lcd" i], ' +
            '[data-testid*="chrome-player" i], [data-testid*="mini-player" i], ' +
            '[data-testid*="player-bar" i], [data-testid*="now-playing" i], [data-testid*="lcd" i]';

        walkDomAndShadow(document, function (scope) {
            const matched = scope.querySelectorAll(selector);
            for (let i = 0; i < matched.length; i++) {
                const el = matched[i];
                if (!seen.has(el) && isValidPlayerContainer(el)) {
                    seen.add(el);
                    containers.push(el);
                }
            }

            // Fallback for obfuscated/hashed class names (e.g., Svelte): locate active
            // playback sliders or pause controls outside <main> episode lists.
            const anchors = scope.querySelectorAll(
                'input[type="range"], [role="slider"], ' +
                'button[aria-label*="Pause" i], button[aria-label*="暂停"]'
            );
            for (let i = 0; i < anchors.length; i++) {
                const anchor = anchors[i];
                if (anchor.closest && anchor.closest('main')) {
                    const isSlider =
                        anchor.matches && anchor.matches('input[type="range"], [role="slider"]');
                    if (!isSlider) {
                        continue;
                    }
                }
                let node = anchor.parentElement;
                let depth = 0;
                while (node && depth < 6 && node !== document.body && node !== document.documentElement) {
                    if (isValidPlayerContainer(node)) {
                        const rect = node.getBoundingClientRect ? node.getBoundingClientRect() : null;
                        if (!rect || rect.height === 0 || (rect.height >= 36 && rect.height <= 300 && rect.width >= 160)) {
                            if (!seen.has(node)) {
                                seen.add(node);
                                containers.push(node);
                            }
                        }
                    }
                    node = node.parentElement;
                    depth++;
                }
            }
        });
        return containers;
    }

    function isLikelyPlayerNoiseText(text) {
        if (!text || text.length < 2) {
            return true;
        }
        // Filter timestamps (12:34, -1:02:15), speeds (1.5x, 1.25×), seek offsets, durations
        if (/^[+-]?\d{1,2}:\d{2}(:\d{2})?$/.test(text)) {
            return true;
        }
        if (/^\d+(\.\d+)?[x×]$/i.test(text) || /^[+-]?(10|15|30|45|60)s?$/i.test(text)) {
            return true;
        }
        if (/^(\d+\s*(小时|分钟|秒|hr|hrs|min|mins|sec|secs)\s*)+$/i.test(text)) {
            return true;
        }
        if (
            /^(play|pause|playing|paused|home|browse|search|library|listen now|top charts|sign in|open|more|up next|apple podcasts|播放|暂停|快进|快退|上一集|下一集|待播列表|主页|首页|浏览|搜索|资料库|广播|立即收听|为你推荐|排行榜|热门节目|热门单集|登录|退出登录|打开|打开应用|在“播客”中打开|更多|倍速|睡眠定时|字幕|简介)$/i.test(
                text
            )
        ) {
            return true;
        }
        return false;
    }

    function extractTitleFromActiveControl() {
        let extracted = '';
        walkDomAndShadow(document, function (scope) {
            if (extracted) {
                return;
            }
            const buttons = scope.querySelectorAll(
                'button[aria-label*="暂停"], button[aria-label*="Pause" i]'
            );
            for (let i = 0; i < buttons.length; i++) {
                const raw = (buttons[i].getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                const match = raw.match(/^(?:暂停|pause)\s*[,:：\-—·]?\s*(.+)$/i);
                if (match && match[1]) {
                    const candidate = match[1]
                        .replace(/^[“"《「『]+|[”"》」』]+$/g, '')
                        .trim();
                    if (candidate && !isLikelyPlayerNoiseText(candidate)) {
                        extracted = candidate;
                        return;
                    }
                }
            }
        });
        return extracted;
    }

    function extractTextMetaFromPlayerDom() {
        const containers = findPlayerContainers();
        const texts = [];
        const seenText = Object.create(null);

        for (let c = 0; c < containers.length && texts.length < 2; c++) {
            walkDomAndShadow(containers[c], function (scope) {
                if (texts.length >= 2) {
                    return;
                }
                const nodes = scope.querySelectorAll(
                    'a, span, p, div, h1, h2, h3, h4, [class*="title" i], [class*="subtitle" i]'
                );
                for (let i = 0; i < nodes.length; i++) {
                    const el = nodes[i];
                    if (el.closest && el.closest('button')) {
                        continue;
                    }
                    if (el.children && el.children.length > 0) {
                        continue;
                    }
                    const text = (el.textContent || '').replace(/\s+/g, ' ').trim();
                    if (isLikelyPlayerNoiseText(text) || seenText[text]) {
                        continue;
                    }
                    seenText[text] = true;
                    texts.push(text);
                    if (texts.length >= 2) {
                        return;
                    }
                }
            });
        }
        return {
            title: texts[0] || '',
            artist: texts[1] || ''
        };
    }

    function findArtworkInScope(scope, requirePlayerParent) {
        const roots = requirePlayerParent ? findPlayerContainers() : [scope];
        let found = '';
        for (let r = 0; r < roots.length && !found; r++) {
            walkDomAndShadow(roots[r], function (innerScope) {
                if (found) {
                    return;
                }
                const imgs = innerScope.querySelectorAll('img');
                for (let i = 0; i < imgs.length; i++) {
                    const img = imgs[i];
                    const candidate = normalizeArtworkUrl(img.currentSrc || img.src || '');
                    if (candidate && candidate.indexOf('mzstatic.com/image/thumb/') !== -1) {
                        found = candidate;
                        return;
                    }
                }
                const sources = innerScope.querySelectorAll('picture source[srcset]');
                for (let i = 0; i < sources.length; i++) {
                    const candidate = normalizeArtworkUrl(pickSrcFromSrcset(sources[i].getAttribute('srcset')));
                    if (candidate && candidate.indexOf('mzstatic.com/image/thumb/') !== -1) {
                        found = candidate;
                        return;
                    }
                }
            });
        }
        return found;
    }

    function pageMatchesPlayingMetadata(title, artist) {
        if (!document) {
            return false;
        }
        const docTitle = (document.title || '').trim().toLowerCase();
        if (!docTitle) {
            return false;
        }
        const normTitle = (title || '').trim().toLowerCase();
        const normArtist = (artist || '').trim().toLowerCase();
        if (normTitle && docTitle.indexOf(normTitle) !== -1) {
            return true;
        }
        if (normArtist && docTitle.indexOf(normArtist) !== -1) {
            return true;
        }
        return !normTitle && !normArtist;
    }

    function extractArtworkFromDom(title, artist) {
        const foundInPlayer = findArtworkInScope(document, true);
        if (foundInPlayer) {
            return foundInPlayer;
        }

        // Do not borrow another page's og:image or body artwork while browsing a different podcast
        if (!pageMatchesPlayingMetadata(title, artist)) {
            return '';
        }

        if (document) {
            const ogImage = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]');
            if (ogImage) {
                const metaUrl = normalizeArtworkUrl(ogImage.getAttribute('content'));
                if (metaUrl) {
                    return metaUrl;
                }
            }
        }

        let fallbackArtwork = '';
        walkDomAndShadow(document, function (scope) {
            if (!fallbackArtwork) {
                fallbackArtwork = findArtworkInScope(scope, false);
            }
        });
        return fallbackArtwork;
    }

    function isDirectAudioFileUrl(url) {
        if (typeof url !== 'string' || !/^https?:\/\//i.test(url)) {
            return false;
        }
        try {
            const path = new URL(url).pathname.toLowerCase();
            return /\.(mp3|m4a|aac|ogg|opus|wav)$/.test(path);
        } catch (_) {
            return false;
        }
    }

    function extractAudioUrl(media) {
        const candidates = [];
        if (media) {
            if (media.currentSrc) {
                candidates.push(media.currentSrc);
            }
            if (media.src) {
                candidates.push(media.src);
            }
            try {
                const sources = media.querySelectorAll('source');
                for (let i = 0; i < sources.length; i++) {
                    if (sources[i].src) {
                        candidates.push(sources[i].src);
                    }
                }
            } catch (_) {
                // Ignore
            }
        }

        for (let i = 0; i < candidates.length; i++) {
            if (/^https?:\/\//i.test(candidates[i])) {
                return candidates[i];
            }
        }

        if (window.performance && typeof window.performance.getEntriesByType === 'function') {
            try {
                const entries = window.performance.getEntriesByType('resource');
                for (let i = entries.length - 1; i >= 0; i--) {
                    if (isDirectAudioFileUrl(entries[i].name)) {
                        return entries[i].name;
                    }
                }
            } catch (_) {
                // Ignore
            }
        }

        for (let i = 0; i < candidates.length; i++) {
            if (candidates[i]) {
                return candidates[i];
            }
        }
        return '';
    }

    function findAllMediaElements() {
        const list = [];
        if (document) {
            collectMediaElements(document, list);
        }
        if (activeMedia && list.indexOf(activeMedia) === -1) {
            list.unshift(activeMedia);
        }
        return list;
    }

    function getActiveMedia() {
        const all = findAllMediaElements();
        for (let i = 0; i < all.length; i++) {
            trackMediaElement(all[i]);
            if (!all[i].paused && !all[i].ended) {
                activeMedia = all[i];
                return activeMedia;
            }
        }
        if (activeMedia) {
            return activeMedia;
        }
        for (let i = 0; i < all.length; i++) {
            if (all[i].currentSrc || all[i].src || all[i].readyState > 0) {
                activeMedia = all[i];
                return activeMedia;
            }
        }
        return null;
    }

    function setActiveMedia(el) {
        if (el && el instanceof HTMLMediaElement) {
            activeMedia = el;
        }
    }

    function captureEpisodeIdentity(media) {
        const liveMeta = (navigator.mediaSession && navigator.mediaSession.metadata) || null;
        const liveTitle = (liveMeta && typeof liveMeta.title === 'string') ? liveMeta.title.trim() : '';
        const title = liveTitle || (mediaSessionMeta.title || '').trim();
        const src = media ? (media.currentSrc || media.src || '').trim() : '';
        return { title: title, src: src };
    }

    function buildSnapshot() {
        const media = getActiveMedia();
        let isPlaying = false;
        if (media) {
            isPlaying = !media.paused && !media.ended;
        } else {
            isPlaying = mediaSessionPlaybackState === 'playing';
        }

        let durationMs = 0;
        if (media && Number.isFinite(media.duration) && media.duration > 0) {
            durationMs = Math.round(media.duration * 1000);
        } else if (Number.isFinite(mediaSessionPosition.duration) && mediaSessionPosition.duration > 0) {
            durationMs = Math.round(mediaSessionPosition.duration * 1000);
        }

        let positionMs = 0;
        if (media && Number.isFinite(media.currentTime) && media.currentTime >= 0) {
            positionMs = Math.round(media.currentTime * 1000);
        } else if (Number.isFinite(mediaSessionPosition.position) && mediaSessionPosition.position >= 0) {
            let estimated = mediaSessionPosition.position;
            if (isPlaying && mediaSessionPosition.updatedAt > 0) {
                const elapsedSec = (Date.now() - mediaSessionPosition.updatedAt) / 1000;
                estimated += elapsedSec * (mediaSessionPosition.playbackRate || 1.0);
            }
            positionMs = Math.max(0, Math.round(estimated * 1000));
        }
        if (durationMs > 0 && positionMs > durationMs) {
            positionMs = durationMs;
        }

        let playbackSpeed = 1.0;
        if (media && Number.isFinite(media.playbackRate) && media.playbackRate > 0) {
            playbackSpeed = media.playbackRate;
        } else if (Number.isFinite(mediaSessionPosition.playbackRate) && mediaSessionPosition.playbackRate > 0) {
            playbackSpeed = mediaSessionPosition.playbackRate;
        }

        const liveMeta = (navigator.mediaSession && navigator.mediaSession.metadata) || null;
        let title = (liveMeta && typeof liveMeta.title === 'string' && liveMeta.title.trim())
            ? liveMeta.title.trim()
            : (mediaSessionMeta.title || '');
        let artist = (liveMeta && typeof liveMeta.artist === 'string' && liveMeta.artist.trim())
            ? liveMeta.artist.trim()
            : (mediaSessionMeta.artist || '');
        const album = (liveMeta && typeof liveMeta.album === 'string' && liveMeta.album.trim())
            ? liveMeta.album.trim()
            : (mediaSessionMeta.album || '');

        if ((!title || !artist) && (isPlaying || media)) {
            const domMeta = extractTextMetaFromPlayerDom();
            if (!title && domMeta.title) {
                title = domMeta.title;
            }
            if (!artist && domMeta.artist) {
                artist = domMeta.artist;
            }
            if (!title) {
                title = extractTitleFromActiveControl();
            }
        }

        let artworkUrl = '';
        if (liveMeta && liveMeta.artwork) {
            artworkUrl = selectLargestArtwork(liveMeta.artwork);
        }
        if (!artworkUrl) {
            artworkUrl = normalizeArtworkUrl(mediaSessionMeta.artworkUrl);
        }
        if (!artworkUrl && (title || isPlaying || media)) {
            artworkUrl = extractArtworkFromDom(title, artist);
        }
        if (!artworkUrl && title && cachedArtworkForTitle.title === title) {
            artworkUrl = cachedArtworkForTitle.url;
        } else if (artworkUrl && title) {
            cachedArtworkForTitle = { title: title, url: artworkUrl };
        }

        return {
            isPlaying: isPlaying,
            title: title,
            artist: artist,
            album: album,
            artworkUrl: artworkUrl,
            audioUrl: extractAudioUrl(media),
            durationMs: durationMs,
            positionMs: positionMs,
            playbackSpeed: playbackSpeed
        };
    }

    function sendSnapshotNow() {
        lastSyncSentAtMs = Date.now();
        if (pendingSyncTimer) {
            clearTimeout(pendingSyncTimer);
            pendingSyncTimer = null;
        }
        const bridge = window.AndroidPodcastBridge;
        if (!bridge || typeof bridge.onPlaybackStateChanged !== 'function') {
            return;
        }
        try {
            bridge.onPlaybackStateChanged(JSON.stringify(buildSnapshot()));
        } catch (_) {
            // Ignore bridge serialization errors
        }
    }

    function emitSnapshot(immediate) {
        const now = Date.now();
        const elapsed = now - lastSyncSentAtMs;
        if (immediate || elapsed >= 950) {
            sendSnapshotNow();
        } else if (!pendingSyncTimer) {
            pendingSyncTimer = setTimeout(sendSnapshotNow, 950 - elapsed);
        }
    }

    function cancelDelayedVolumeRestore() {
        if (delayedVolumeRestoreTimer) {
            clearTimeout(delayedVolumeRestoreTimer);
            delayedVolumeRestoreTimer = null;
        }
    }

    function restoreVolumeInternal() {
        cancelDelayedVolumeRestore();
        const target = (Number.isFinite(savedVolume) && savedVolume > 0.05) ? savedVolume : 1.0;
        fadedByTimer = false;
        const all = findAllMediaElements();
        for (let i = 0; i < all.length; i++) {
            try {
                all[i].volume = target;
            } catch (_) {
                // Ignore read-only volume errors
            }
        }
    }

    function setVolumeInternal(level) {
        cancelDelayedVolumeRestore();
        const clamped = Math.max(0, Math.min(1, Number(level)));
        if (!Number.isFinite(clamped)) {
            return;
        }
        const media = getActiveMedia();
        if (!fadedByTimer) {
            const currentVol = media && Number.isFinite(media.volume) ? media.volume : 1.0;
            savedVolume = currentVol > 0.05 ? currentVol : 1.0;
            fadedByTimer = true;
        }
        const all = findAllMediaElements();
        for (let i = 0; i < all.length; i++) {
            try {
                all[i].volume = clamped;
            } catch (_) {
                // Ignore
            }
        }
    }

    function finishTimerFadeAndPauseInternal() {
        setVolumeInternal(0);
        pauseInternal();
        cancelDelayedVolumeRestore();
        delayedVolumeRestoreTimer = setTimeout(function () {
            delayedVolumeRestoreTimer = null;
            const all = findAllMediaElements();
            for (let i = 0; i < all.length; i++) {
                if (!all[i].paused) {
                    return;
                }
            }
            restoreVolumeInternal();
        }, 350);
    }

    function pauseInternal() {
        clearPendingPlayAttempt();
        if (typeof siteActionHandlers.pause === 'function') {
            try {
                siteActionHandlers.pause({ action: 'pause' });
            } catch (_) {
                // Fallback to direct pause below
            }
        }
        const all = findAllMediaElements();
        for (let i = 0; i < all.length; i++) {
            try {
                if (!all[i].paused) {
                    all[i].pause();
                }
            } catch (_) {
                // Ignore
            }
        }
        emitSnapshot(true);
    }

    function playInternal() {
        suppressAutoplayUntilMs = 0;
        if (fadedByTimer) {
            restoreVolumeInternal();
        }
        let handledBySite = false;
        if (typeof siteActionHandlers.play === 'function') {
            try {
                siteActionHandlers.play({ action: 'play' });
                handledBySite = true;
            } catch (_) {
                handledBySite = false;
            }
        }
        if (!handledBySite) {
            const media = getActiveMedia();
            if (media && media.paused) {
                try {
                    const promise = media.play();
                    if (promise && typeof promise.catch === 'function') {
                        promise.catch(function () {});
                    }
                } catch (_) {
                    // Ignore autoplay promise rejection
                }
            }
        }
        emitSnapshot(true);
    }

    function notifyEpisodeEnded() {
        suppressAutoplayUntilMs = Date.now() + 2500;
        stopAtEpisodeEnd = false;
        lockedEpisode = { title: '', src: '' };
        pauseInternal();
        const bridge = window.AndroidPodcastBridge;
        if (bridge && typeof bridge.onEpisodeEnded === 'function') {
            try {
                bridge.onEpisodeEnded();
            } catch (_) {
                // Ignore
            }
        }
        emitSnapshot(true);
    }

    function checkEpisodeTransition(media) {
        if (!stopAtEpisodeEnd) {
            return;
        }
        const current = captureEpisodeIdentity(media);
        const isManualSwitch = (Date.now() - lastUserActivateAtMs) < 3000;

        if (!lockedEpisode.title && current.title) {
            lockedEpisode.title = current.title;
        }
        if (!lockedEpisode.src && current.src) {
            lockedEpisode.src = current.src;
        }

        if (lockedEpisode.title && current.title) {
            if (current.title !== lockedEpisode.title) {
                if (isManualSwitch) {
                    lockedEpisode = { title: current.title, src: current.src };
                } else {
                    notifyEpisodeEnded();
                }
            }
            return;
        }

        if (lockedEpisode.src && current.src && current.src !== lockedEpisode.src) {
            if (isManualSwitch) {
                lockedEpisode = { title: current.title, src: current.src };
            } else {
                notifyEpisodeEnded();
            }
        }
    }

    function trackMediaElement(el) {
        if (!el || trackedElements.has(el)) {
            return;
        }
        trackedElements.add(el);

        el.addEventListener('play', function () {
            markPendingPlayLoading();
            setActiveMedia(el);
            if (fadedByTimer) {
                restoreVolumeInternal();
            }
            if (stopAtEpisodeEnd) {
                checkEpisodeTransition(el);
            }
            emitSnapshot(true);
        });

        el.addEventListener('playing', function () {
            clearPendingPlayAttempt();
            setActiveMedia(el);
            emitSnapshot(true);
        });

        el.addEventListener('loadstart', function () {
            markPendingPlayLoading();
        });

        el.addEventListener('canplay', function () {
            markPendingPlayLoading();
        });

        el.addEventListener('pause', function () {
            if (!activeMedia || activeMedia === el) {
                setActiveMedia(el);
                emitSnapshot(true);
            }
        });

        el.addEventListener('waiting', function () {
            markPendingPlayLoading();
            if (!activeMedia || activeMedia === el) {
                emitSnapshot(true);
            }
        });

        el.addEventListener('error', function () {
            handleMediaElementError(el);
        });

        el.addEventListener('ended', function () {
            setActiveMedia(el);
            if (stopAtEpisodeEnd) {
                notifyEpisodeEnded();
            } else {
                emitSnapshot(true);
            }
        });

        el.addEventListener('timeupdate', function () {
            if (!el.paused && !el.ended && el.currentTime > 0 && pendingPlayAttempt) {
                if (hasAttemptPlaybackStarted(pendingPlayAttempt, el)) {
                    clearPendingPlayAttempt();
                }
            }
            if (!activeMedia || activeMedia === el || !el.paused) {
                setActiveMedia(el);
                emitSnapshot(false);
            }
        });

        const immediateEvents = ['durationchange', 'ratechange', 'loadedmetadata', 'seeked'];
        for (let i = 0; i < immediateEvents.length; i++) {
            el.addEventListener(immediateEvents[i], function () {
                if (!activeMedia || activeMedia === el || !el.paused) {
                    setActiveMedia(el);
                    emitSnapshot(true);
                }
            });
        }
    }

    function clearPendingPlayAttempt() {
        if (!pendingPlayAttempt) {
            return;
        }
        if (pendingPlayAttempt.timer) {
            clearTimeout(pendingPlayAttempt.timer);
        }
        if (pendingPlayAttempt.stalledTimer) {
            clearTimeout(pendingPlayAttempt.stalledTimer);
        }
        pendingPlayAttempt = null;
    }

    function markPendingPlayLoading() {
        if (pendingPlayAttempt) {
            pendingPlayAttempt.mediaLoadingStarted = true;
        }
    }

    function isPageSignedOut() {
        let foundSignIn = false;
        walkDomAndShadow(document, function (scope) {
            if (foundSignIn) {
                return;
            }
            const els = scope.querySelectorAll('button, a, [role="button"]');
            for (let i = 0; i < els.length; i++) {
                const txt = (els[i].textContent || '').replace(/\s+/g, ' ').trim();
                const aria = (els[i].getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                if (/^(登录|登入|sign\s*in)$/i.test(txt) || /^(登录|登入|sign\s*in)$/i.test(aria)) {
                    const rect = els[i].getBoundingClientRect ? els[i].getBoundingClientRect() : null;
                    if (!rect || (rect.width > 0 && rect.height > 0)) {
                        foundSignIn = true;
                        return;
                    }
                }
            }
        });
        return foundSignIn;
    }

    function countNonPlayerDialogs() {
        let count = 0;
        walkDomAndShadow(document, function (scope) {
            const dialogs = scope.querySelectorAll('dialog[open], [role="dialog"], [aria-modal="true"]');
            for (let i = 0; i < dialogs.length; i++) {
                const d = dialogs[i];
                const rect = d.getBoundingClientRect ? d.getBoundingClientRect() : null;
                if (rect && rect.width >= 120 && rect.height >= 80) {
                    const cls = String(d.className || '');
                    const tid = String(d.getAttribute('data-testid') || '');
                    if (!/player|mini-player|lcd/i.test(cls + ' ' + tid)) {
                        count++;
                    }
                }
            }
        });
        return count;
    }

    function emitPlaybackFailure(payload) {
        const bridge = window.AndroidPodcastBridge;
        if (!bridge || typeof bridge.onPlaybackFailure !== 'function' || !payload || !payload.type) {
            return;
        }
        const now = Date.now();
        const sig = payload.type + '|' + (payload.audioUrl || '') + '|' + (payload.episodeUrl || '');
        if (sig === lastFailureKey && (now - lastFailureSentAtMs) < 2500) {
            return;
        }
        lastFailureKey = sig;
        lastFailureSentAtMs = now;

        const recentDrm = (lastDrmFailure &&
            (now - lastDrmFailure.at < 8000) &&
            lastDrmSuccessAtMs < lastDrmFailure.at)
            ? lastDrmFailure.keySystem
            : '';
        const recentApiStatus = (lastApiAuthError && (now - lastApiAuthError.at < 8000))
            ? lastApiAuthError.status
            : 0;

        try {
            bridge.onPlaybackFailure(JSON.stringify({
                type: String(payload.type || ''),
                blockedUrl: String(payload.blockedUrl || ''),
                audioUrl: String(payload.audioUrl || ''),
                episodeUrl: String(payload.episodeUrl || window.location.href || ''),
                episodeTitle: String(payload.episodeTitle || ''),
                mediaErrorCode: Number(payload.mediaErrorCode) || 0,
                mediaErrorMessage: String(payload.mediaErrorMessage || ''),
                isSubscriberOnly: Boolean(payload.isSubscriberOnly),
                isExplicit: Boolean(payload.isExplicit),
                isSignedOut: typeof payload.isSignedOut === 'boolean' ? payload.isSignedOut : isPageSignedOut(),
                drmKeySystem: String(payload.drmKeySystem || recentDrm || ''),
                apiErrorStatus: Number(payload.apiErrorStatus || recentApiStatus) || 0
            }));
        } catch (_) {
            // Ignore serialization errors
        }
    }

    function handleMediaElementError(el) {
        if (!el) {
            return;
        }
        const err = el.error;
        if (err && err.code === 1) {
            // MEDIA_ERR_ABORTED during normal track switching
            return;
        }
        const failedSrc = String(el.currentSrc || el.src || '').trim();
        const errMsg = (err && err.message) ? String(err.message) : '';
        if ((!failedSrc || failedSrc === String(window.location.href || '')) &&
            (!pendingPlayAttempt || /empty src/i.test(errMsg))
        ) {
            return;
        }
        if (!pendingPlayAttempt && (Date.now() - lastUserActivateAtMs) > 15000) {
            return;
        }
        const attempt = pendingPlayAttempt;
        clearPendingPlayAttempt();
        emitPlaybackFailure({
            type: 'media_error',
            audioUrl: failedSrc,
            episodeUrl: (attempt && attempt.episodeUrl) || String(window.location.href || ''),
            episodeTitle: (attempt && attempt.episodeTitle) || '',
            mediaErrorCode: err ? err.code : 0,
            mediaErrorMessage: errMsg,
            isSubscriberOnly: Boolean(attempt && attempt.isSubscriberOnly),
            isExplicit: Boolean(attempt && attempt.isExplicit)
        });
    }

    function findEpisodeContext(targetEl, path) {
        let container = null;
        const list = Array.isArray(path) ? path : [];
        for (let i = 0; i < list.length; i++) {
            const node = list[i];
            if (!node || !node.tagName || node === document.body || node === document.documentElement) {
                continue;
            }
            const tag = node.tagName.toLowerCase();
            if (tag === 'main' || tag === 'nav') {
                break;
            }
            const role = (node.getAttribute && node.getAttribute('role')) || '';
            const tid = (node.getAttribute && node.getAttribute('data-testid')) || '';
            const cls = typeof node.className === 'string' ? node.className : '';
            if (tag === 'li' ||
                tag === 'article' ||
                role === 'listitem' ||
                role === 'row' ||
                /episode|track|lockup|hero|header/i.test(tid + ' ' + cls)
            ) {
                const rect = node.getBoundingClientRect ? node.getBoundingClientRect() : null;
                if (!rect || rect.height <= 420) {
                    container = node;
                    break;
                }
            }
        }

        let episodeUrl = '';
        let isSubscriberOnly = false;
        let isExplicit = false;
        const scopeEl = container || targetEl;

        if (scopeEl && scopeEl.querySelectorAll) {
            const links = scopeEl.querySelectorAll('a[href]');
            for (let i = 0; i < links.length; i++) {
                const rawHref = links[i].getAttribute('href') || '';
                if (rawHref.indexOf('i=') !== -1 || rawHref.indexOf('/episode/') !== -1) {
                    try {
                        episodeUrl = new URL(rawHref, window.location.href).href;
                        break;
                    } catch (_) {
                        episodeUrl = rawHref;
                        break;
                    }
                }
            }

            const scopeText = (scopeEl.textContent || '').replace(/\s+/g, ' ');
            if (/订阅者专享|订阅专享|仅限订阅者|需要订阅|会员专享|subscriber\s*only|subscribers\s*only|subscriber\s*edition|requires\s*subscription/i.test(scopeText)) {
                isSubscriberOnly = true;
            }
            if (/儿童不宜|🅴/.test(scopeText)) {
                isExplicit = true;
            }

            const subBadges = scopeEl.querySelectorAll(
                '[data-testid*="lock" i], [data-testid*="subscriber" i], ' +
                '[aria-label*="订阅者"], [aria-label*="锁定"], [aria-label*="Subscriber" i], [aria-label*="Locked" i]'
            );
            if (subBadges.length > 0) {
                isSubscriberOnly = true;
            }

            const expBadges = scopeEl.querySelectorAll(
                '[aria-label*="儿童不宜"], [aria-label*="Explicit" i], ' +
                '[title*="儿童不宜"], [title*="Explicit" i], ' +
                '[data-testid*="explicit" i], [class*="explicit" i]'
            );
            if (expBadges.length > 0) {
                isExplicit = true;
            }
        }

        if (!episodeUrl) {
            episodeUrl = String(window.location.href || '');
        }

        return {
            episodeUrl: episodeUrl,
            isSubscriberOnly: isSubscriberOnly,
            isExplicit: isExplicit
        };
    }

    function hasAttemptPlaybackStarted(attempt, media) {
        if (!attempt) {
            return false;
        }
        const m = media || getActiveMedia();
        const isMediaPlaying = Boolean(m && !m.paused && !m.ended);
        const isSessionPlaying = mediaSessionPlaybackState === 'playing';
        if (!isMediaPlaying && !isSessionPlaying) {
            return false;
        }
        if (!attempt.wasPlayingAtStart) {
            return true;
        }
        const curSrc = m ? String(m.currentSrc || m.src || '').trim() : '';
        const curTitle = captureEpisodeIdentity(m).title;
        if (curSrc && curSrc !== attempt.initialSrc) {
            return true;
        }
        if (curTitle && curTitle !== attempt.initialTitle) {
            return true;
        }
        return false;
    }

    function startPlayAttemptWatchdog(ctx, episodeTitle) {
        clearPendingPlayAttempt();
        const initMedia = getActiveMedia();
        const initPlaying = Boolean(initMedia && !initMedia.paused && !initMedia.ended) ||
            mediaSessionPlaybackState === 'playing';
        const initIdentity = captureEpisodeIdentity(initMedia);
        const attempt = {
            id: ++playAttemptSeq,
            startedAt: Date.now(),
            episodeUrl: ctx.episodeUrl || String(window.location.href || ''),
            episodeTitle: episodeTitle || '',
            isSubscriberOnly: Boolean(ctx.isSubscriberOnly),
            isExplicit: Boolean(ctx.isExplicit),
            wasPlayingAtStart: initPlaying,
            initialSrc: initIdentity.src,
            initialTitle: initIdentity.title,
            dialogCountAtStart: countNonPlayerDialogs(),
            mediaLoadingStarted: false,
            timer: null,
            stalledTimer: null
        };

        attempt.timer = setTimeout(function () {
            if (pendingPlayAttempt !== attempt) {
                return;
            }
            if (hasAttemptPlaybackStarted(attempt, getActiveMedia())) {
                clearPendingPlayAttempt();
                return;
            }
            if (countNonPlayerDialogs() > attempt.dialogCountAtStart) {
                clearPendingPlayAttempt();
                return;
            }
            if (attempt.mediaLoadingStarted) {
                // Media started loading over network; allow extra buffering time before declaring stalled
                attempt.stalledTimer = setTimeout(function () {
                    if (pendingPlayAttempt !== attempt) {
                        return;
                    }
                    const current = getActiveMedia();
                    if (hasAttemptPlaybackStarted(attempt, current) &&
                        (!current || current.readyState >= 3)
                    ) {
                        clearPendingPlayAttempt();
                        return;
                    }
                    if (current && current.networkState === 2 && current.readyState >= 1) {
                        clearPendingPlayAttempt();
                        return;
                    }
                    const stalledSrc = current ? String(current.currentSrc || current.src || '') : '';
                    clearPendingPlayAttempt();
                    emitPlaybackFailure({
                        type: 'media_error',
                        audioUrl: stalledSrc,
                        episodeUrl: attempt.episodeUrl,
                        episodeTitle: attempt.episodeTitle,
                        isSubscriberOnly: attempt.isSubscriberOnly,
                        isExplicit: attempt.isExplicit
                    });
                }, 9500);
                return;
            }

            clearPendingPlayAttempt();
            emitPlaybackFailure({
                type: 'play_no_response',
                episodeUrl: attempt.episodeUrl,
                episodeTitle: attempt.episodeTitle,
                isSubscriberOnly: attempt.isSubscriberOnly,
                isExplicit: attempt.isExplicit
            });
        }, 3200);

        pendingPlayAttempt = attempt;
    }

    function inspectInteractiveActivation(event, onlyDisabledButtons) {
        if (!event) {
            return;
        }
        const path = typeof event.composedPath === 'function'
            ? event.composedPath()
            : (event.target ? [event.target] : []);
        let control = null;
        for (let i = 0; i < path.length; i++) {
            const node = path[i];
            if (!node || !node.tagName || node === document.body || node === document.documentElement) {
                continue;
            }
            const tag = node.tagName.toLowerCase();
            const role = (node.getAttribute && node.getAttribute('role')) || '';
            if (tag === 'button' || tag === 'a' || role === 'button' || role === 'menuitem') {
                control = node;
                break;
            }
        }
        if (!control) {
            return;
        }

        const tag = control.tagName.toLowerCase();
        const isDisabled = Boolean(control.disabled || control.getAttribute('aria-disabled') === 'true');
        if (onlyDisabledButtons && !(tag === 'button' && control.disabled)) {
            return;
        }

        const aria = (control.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
        const titleAttr = (control.getAttribute('title') || '').replace(/\s+/g, ' ').trim();
        const testId = (control.getAttribute('data-testid') || '').trim().toLowerCase();
        const rawText = (control.textContent || '').replace(/\s+/g, ' ').trim();
        const shortText = rawText.length <= 42 ? rawText : '';
        const href = tag === 'a' ? (control.getAttribute('href') || '').trim() : '';
        const combined = (aria + ' ' + titleAttr + ' ' + shortText).trim();

        if (/^(暂停|pause)\b/i.test(aria) || /^(暂停|pause)$/i.test(shortText)) {
            clearPendingPlayAttempt();
            return;
        }
        if (/倍速|速度|speed|睡眠|timer|待播|queue|下一|上一|快进|快退|forward|rewind|skip|分享|share|更多|more|搜索|search|登录|登入|sign\s*in|关注|已关注|follow/i.test(combined)) {
            return;
        }

        // 1. "Open in Podcasts" app button/link whose navigation might be suppressed in JS
        if (/在.?播客.?中打开|open\s+in\s+podcasts|在\s*app\s*中打开|open\s+in\s+app/i.test(combined)) {
            const startUrl = String(window.location.href || '');
            setTimeout(function () {
                if (String(window.location.href || '') === startUrl) {
                    emitPlaybackFailure({
                        type: 'open_in_app_blocked',
                        blockedUrl: href || 'podcasts://',
                        episodeUrl: startUrl
                    });
                }
            }, 700);
            return;
        }

        // 2. Paid subscription upsell CTA (Apple Podcasts Subscriptions)
        if (/免费试用|订阅者专享|订阅专享|需要订阅|付费订阅|订阅频道|try\s+free|subscriber\s+only|subscribers\s+only|requires\s+subscription/i.test(combined) ||
            /subscribe-button|subscription-offer|upsell/i.test(testId)
        ) {
            const dialogsBefore = countNonPlayerDialogs();
            setTimeout(function () {
                if (countNonPlayerDialogs() <= dialogsBefore) {
                    emitPlaybackFailure({
                        type: 'subscriber_upsell',
                        isSubscriberOnly: true,
                        episodeUrl: String(window.location.href || '')
                    });
                }
            }, 850);
            return;
        }

        // Normal <a href="..."> navigation links (episode title, show card) are not play buttons
        if (tag === 'a' && href && !/^javascript:/i.test(href) && !/^podcasts?:/i.test(href)) {
            return;
        }

        const labelPrimary = aria || titleAttr;
        const isPlayAction =
            /^(播放|继续播放|播放单集|播放最新单集|最新单集|试听|播放预告|预告片|play|resume|play episode|latest episode|play latest|play trailer|preview)(\b|[,:：\-—·\s])/i.test(labelPrimary) ||
            /^(播放|继续播放|播放单集|播放最新单集|最新单集|试听|预告片|play|resume|play episode|latest episode|trailer)$/i.test(shortText) ||
            (/(^|[-_])(play|inline-play|artwork-play|episode-play)([-_]|$)/i.test(testId) &&
                !/pause|暂停/i.test(combined));

        const ctx = findEpisodeContext(control, path);
        if (!isPlayAction && !(isDisabled && (ctx.isSubscriberOnly || ctx.isExplicit))) {
            return;
        }

        let epTitle = '';
        const titleMatch = labelPrimary.match(/^(?:播放|继续播放|play|resume)\s*[,:：\-—·]\s*(.+)$/i);
        if (titleMatch && titleMatch[1]) {
            epTitle = titleMatch[1].trim();
        }

        if (isDisabled) {
            const dialogsBefore = countNonPlayerDialogs();
            setTimeout(function () {
                if (countNonPlayerDialogs() <= dialogsBefore) {
                    emitPlaybackFailure({
                        type: 'disabled_play_button',
                        episodeUrl: ctx.episodeUrl,
                        episodeTitle: epTitle,
                        isSubscriberOnly: ctx.isSubscriberOnly,
                        isExplicit: ctx.isExplicit
                    });
                }
            }, 500);
            return;
        }

        startPlayAttemptWatchdog(ctx, epTitle);
    }

    function installFailureDiagnosticHooks() {
        if (navigator && typeof navigator.requestMediaKeySystemAccess === 'function') {
            try {
                const origRmk = navigator.requestMediaKeySystemAccess.bind(navigator);
                navigator.requestMediaKeySystemAccess = function (keySystem, configs) {
                    const ks = String(keySystem || '');
                    const p = origRmk(keySystem, configs);
                    if (p && typeof p.then === 'function') {
                        p.then(
                            function () {
                                lastDrmSuccessAtMs = Date.now();
                                lastDrmFailure = null;
                            },
                            function (err) {
                                const failEntry = {
                                    keySystem: ks,
                                    message: String((err && err.message) || ''),
                                    at: Date.now()
                                };
                                lastDrmFailure = failEntry;
                                if (pendingPlayAttempt || (Date.now() - lastUserActivateAtMs) < 6000) {
                                    setTimeout(function () {
                                        const media = getActiveMedia();
                                        const playingNow = (media && !media.paused && !media.ended) ||
                                            mediaSessionPlaybackState === 'playing';
                                        if (!playingNow &&
                                            lastDrmFailure === failEntry &&
                                            lastDrmSuccessAtMs < failEntry.at
                                        ) {
                                            const attempt = pendingPlayAttempt;
                                            clearPendingPlayAttempt();
                                            emitPlaybackFailure({
                                                type: 'drm_unsupported',
                                                drmKeySystem: ks,
                                                episodeUrl: (attempt && attempt.episodeUrl) || String(window.location.href || ''),
                                                isSubscriberOnly: Boolean(attempt && attempt.isSubscriberOnly)
                                            });
                                        }
                                    }, 1400);
                                }
                            }
                        );
                    }
                    return p;
                };
            } catch (_) {
                // Ignore if non-writable
            }
        }

        if (typeof window.fetch === 'function') {
            try {
                const origFetch = window.fetch.bind(window);
                window.fetch = function (input, init) {
                    let urlStr = '';
                    try {
                        urlStr = typeof input === 'string' ? input : (input && input.url ? String(input.url) : '');
                    } catch (_) {
                        urlStr = '';
                    }
                    const p = origFetch(input, init);
                    if (urlStr && /amp-api|podcasts\.apple\.com/i.test(urlStr) && p && typeof p.then === 'function') {
                        p.then(function (res) {
                            if (res && (res.status === 401 || res.status === 402 || res.status === 403)) {
                                lastApiAuthError = { status: res.status, url: urlStr, at: Date.now() };
                            }
                        }, function () {});
                    }
                    return p;
                };
            } catch (_) {
                // Ignore
            }
        }

        document.addEventListener('error', function (e) {
            const target = e && e.target;
            if (!target || !target.tagName) {
                return;
            }
            const tag = target.tagName.toLowerCase();
            if (tag === 'audio' || tag === 'video') {
                handleMediaElementError(target);
            } else if (tag === 'source' && target.parentElement instanceof HTMLMediaElement) {
                if (!pendingPlayAttempt && (Date.now() - lastUserActivateAtMs) > 15000) {
                    return;
                }
                const attempt = pendingPlayAttempt;
                clearPendingPlayAttempt();
                emitPlaybackFailure({
                    type: 'media_error',
                    audioUrl: String(target.src || target.parentElement.currentSrc || ''),
                    episodeUrl: (attempt && attempt.episodeUrl) || String(window.location.href || ''),
                    episodeTitle: (attempt && attempt.episodeTitle) || '',
                    isSubscriberOnly: Boolean(attempt && attempt.isSubscriberOnly),
                    isExplicit: Boolean(attempt && attempt.isExplicit)
                });
            }
        }, true);
    }

    function installMediaElementHooks() {
        const origPlay = HTMLMediaElement.prototype.play;
        HTMLMediaElement.prototype.play = function () {
            if (Date.now() < suppressAutoplayUntilMs) {
                return Promise.resolve();
            }
            markPendingPlayLoading();
            trackMediaElement(this);
            setActiveMedia(this);
            const mediaEl = this;
            const result = origPlay.apply(this, arguments);
            if (result && typeof result.then === 'function') {
                result.then(null, function (err) {
                    const name = (err && err.name) ? String(err.name) : '';
                    if (name === 'AbortError') {
                        return;
                    }
                    if ((name === 'NotSupportedError' || name === 'NotAllowedError') &&
                        (pendingPlayAttempt || (Date.now() - lastUserActivateAtMs) < 10000)
                    ) {
                        setTimeout(function () {
                            if (mediaEl.paused && !mediaEl.error) {
                                const attempt = pendingPlayAttempt;
                                clearPendingPlayAttempt();
                                emitPlaybackFailure({
                                    type: 'media_error',
                                    audioUrl: String(mediaEl.currentSrc || mediaEl.src || ''),
                                    episodeUrl: (attempt && attempt.episodeUrl) || String(window.location.href || ''),
                                    mediaErrorMessage: String((err && err.message) || name),
                                    isSubscriberOnly: Boolean(attempt && attempt.isSubscriberOnly),
                                    isExplicit: Boolean(attempt && attempt.isExplicit)
                                });
                            }
                        }, 450);
                    }
                });
            }
            return result;
        };

        if (document && typeof document.createElement === 'function') {
            const origCreateElement = document.createElement.bind(document);
            document.createElement = function (tagName) {
                const el = origCreateElement.apply(document, arguments);
                if (typeof tagName === 'string') {
                    const lower = tagName.toLowerCase();
                    if (lower === 'audio' || lower === 'video') {
                        trackMediaElement(el);
                    }
                }
                return el;
            };
        }

        if (typeof window.Audio === 'function') {
            try {
                const OrigAudio = window.Audio;
                window.Audio = new Proxy(OrigAudio, {
                    construct: function (target, args, newTarget) {
                        const instance = Reflect.construct(target, args, newTarget);
                        trackMediaElement(instance);
                        return instance;
                    }
                });
            } catch (_) {
                // Ignore if window.Audio is non-configurable
            }
        }

        // Clear autoplay suppression on genuine user gesture; record explicit activations
        const clearSuppression = function (e) {
            suppressAutoplayUntilMs = 0;
            if (e && typeof e.clientX === 'number' && typeof e.clientY === 'number') {
                pointerDownClient = { x: e.clientX, y: e.clientY };
            }
        };
        const recordActivation = function (e) {
            suppressAutoplayUntilMs = 0;
            lastUserActivateAtMs = Date.now();
            if (e && e.type === 'click') {
                inspectInteractiveActivation(e, false);
            }
        };
        const handlePointerUpForDisabled = function (e) {
            if (!e || typeof e.clientX !== 'number' || pointerDownClient.x < 0) {
                return;
            }
            const dist = Math.hypot(e.clientX - pointerDownClient.x, e.clientY - pointerDownClient.y);
            if (dist <= 12) {
                lastUserActivateAtMs = Date.now();
                inspectInteractiveActivation(e, true);
            }
        };
        document.addEventListener('pointerdown', clearSuppression, true);
        document.addEventListener('pointerup', handlePointerUpForDisabled, true);
        document.addEventListener('touchstart', clearSuppression, true);
        document.addEventListener('click', recordActivation, true);
        document.addEventListener('keydown', recordActivation, true);
    }

    function updateMetadataFromObject(meta) {
        if (!meta) {
            return;
        }
        mediaSessionMeta.title = typeof meta.title === 'string' ? meta.title.trim() : '';
        mediaSessionMeta.artist = typeof meta.artist === 'string' ? meta.artist.trim() : '';
        mediaSessionMeta.album = typeof meta.album === 'string' ? meta.album.trim() : '';
        mediaSessionMeta.artworkUrl = selectLargestArtwork(meta.artwork);
        checkEpisodeTransition(getActiveMedia());
        emitSnapshot(true);
    }

    function hookMediaMetadataPrototype() {
        if (typeof window.MediaMetadata !== 'function' || !window.MediaMetadata.prototype) {
            return;
        }
        const proto = window.MediaMetadata.prototype;
        const fields = ['title', 'artist', 'album', 'artwork'];
        for (let i = 0; i < fields.length; i++) {
            const field = fields[i];
            const desc = Object.getOwnPropertyDescriptor(proto, field);
            if (!desc || desc.configurable === false || !desc.get || !desc.set) {
                continue;
            }
            try {
                Object.defineProperty(proto, field, {
                    configurable: true,
                    enumerable: desc.enumerable !== false,
                    get: function () {
                        return desc.get.call(this);
                    },
                    set: function (val) {
                        desc.set.call(this, val);
                        if (navigator && navigator.mediaSession && navigator.mediaSession.metadata === this) {
                            updateMetadataFromObject(this);
                        }
                    }
                });
            } catch (_) {
                // Ignore non-writable prototype properties
            }
        }
    }

    function installMediaSessionPolyfillIfMissing() {
        if (typeof window.MediaMetadata !== 'function') {
            window.MediaMetadata = function MediaMetadata(init) {
                const data = init && typeof init === 'object' ? init : {};
                this._title = typeof data.title === 'string' ? data.title : '';
                this._artist = typeof data.artist === 'string' ? data.artist : '';
                this._album = typeof data.album === 'string' ? data.album : '';
                this._artwork = Array.isArray(data.artwork) ? data.artwork.slice() : [];
            };
            const normalizePolyfillArtwork = function (list) {
                return Array.isArray(list)
                    ? list.map(function (item) {
                          return item && typeof item === 'object'
                              ? {
                                    src: typeof item.src === 'string' ? item.src : '',
                                    sizes: typeof item.sizes === 'string' ? item.sizes : '',
                                    type: typeof item.type === 'string' ? item.type : ''
                                }
                              : { src: '', sizes: '', type: '' };
                      })
                    : [];
            };
            Object.defineProperties(window.MediaMetadata.prototype, {
                title: {
                    configurable: true,
                    enumerable: true,
                    get: function () { return this._title || ''; },
                    set: function (v) { this._title = typeof v === 'string' ? v : String(v || ''); }
                },
                artist: {
                    configurable: true,
                    enumerable: true,
                    get: function () { return this._artist || ''; },
                    set: function (v) { this._artist = typeof v === 'string' ? v : String(v || ''); }
                },
                album: {
                    configurable: true,
                    enumerable: true,
                    get: function () { return this._album || ''; },
                    set: function (v) { this._album = typeof v === 'string' ? v : String(v || ''); }
                },
                artwork: {
                    configurable: true,
                    enumerable: true,
                    get: function () { return normalizePolyfillArtwork(this._artwork); },
                    set: function (v) { this._artwork = Array.isArray(v) ? v.slice() : []; }
                }
            });
        }
        hookMediaMetadataPrototype();

        if (navigator && navigator.mediaSession) {
            return;
        }

        let storedMetadata = null;
        let storedPlaybackState = 'none';

        const polyfillSession = {
            get metadata() {
                return storedMetadata;
            },
            set metadata(value) {
                storedMetadata = value || null;
                if (storedMetadata) {
                    updateMetadataFromObject(storedMetadata);
                }
            },
            get playbackState() {
                return storedPlaybackState;
            },
            set playbackState(value) {
                storedPlaybackState = typeof value === 'string' ? value : 'none';
                mediaSessionPlaybackState = storedPlaybackState;
                if (mediaSessionPlaybackState === 'playing') {
                    clearPendingPlayAttempt();
                }
                emitSnapshot(true);
            },
            setActionHandler: function (action, handler) {
                if (typeof action !== 'string') {
                    return;
                }
                if (typeof handler === 'function') {
                    siteActionHandlers[action] = handler;
                } else {
                    delete siteActionHandlers[action];
                }
            },
            setPositionState: function (state) {
                if (state && typeof state === 'object') {
                    const dur = Number(state.duration);
                    const pos = Number(state.position);
                    const rate = Number(state.playbackRate);
                    if (Number.isFinite(dur) && dur >= 0) {
                        mediaSessionPosition.duration = dur;
                    }
                    if (Number.isFinite(pos) && pos >= 0) {
                        mediaSessionPosition.position = pos;
                    }
                    if (Number.isFinite(rate) && rate > 0) {
                        mediaSessionPosition.playbackRate = rate;
                    }
                    mediaSessionPosition.updatedAt = Date.now();
                    emitSnapshot(false);
                }
            },
            setMicrophoneActive: function () {},
            setCameraActive: function () {}
        };

        const targets = [navigator, Object.getPrototypeOf(navigator)];
        for (let i = 0; i < targets.length; i++) {
            const target = targets[i];
            if (!target) continue;
            try {
                Object.defineProperty(target, 'mediaSession', {
                    configurable: true,
                    enumerable: true,
                    get: function () {
                        return polyfillSession;
                    }
                });
                if (navigator.mediaSession === polyfillSession) {
                    return;
                }
            } catch (_) {
                // Try next target
            }
        }
    }

    function installMediaSessionHooks() {
        installMediaSessionPolyfillIfMissing();
        const ms = navigator.mediaSession;
        if (!ms) {
            return;
        }
        const proto = Object.getPrototypeOf(ms);

        if (ms.metadata) {
            updateMetadataFromObject(ms.metadata);
        }
        if (typeof ms.playbackState === 'string') {
            mediaSessionPlaybackState = ms.playbackState;
        }

        // Skip re-wrapping if our polyfill is already active directly on navigator.mediaSession
        const ownMetaDesc = Object.getOwnPropertyDescriptor(ms, 'metadata');
        const protoMetaDesc = proto ? Object.getOwnPropertyDescriptor(proto, 'metadata') : null;
        if (!ownMetaDesc && protoMetaDesc && protoMetaDesc.configurable !== false) {
            try {
                Object.defineProperty(ms, 'metadata', {
                    configurable: true,
                    enumerable: true,
                    get: function () {
                        return protoMetaDesc.get ? protoMetaDesc.get.call(ms) : null;
                    },
                    set: function (value) {
                        if (protoMetaDesc.set) {
                            protoMetaDesc.set.call(ms, value);
                        }
                        updateMetadataFromObject(value);
                    }
                });
            } catch (_) {
                // Fallback if defineProperty fails
            }
        }

        const ownStateDesc = Object.getOwnPropertyDescriptor(ms, 'playbackState');
        const protoStateDesc = proto ? Object.getOwnPropertyDescriptor(proto, 'playbackState') : null;
        if (!ownStateDesc && protoStateDesc && protoStateDesc.configurable !== false) {
            try {
                Object.defineProperty(ms, 'playbackState', {
                    configurable: true,
                    enumerable: true,
                    get: function () {
                        return protoStateDesc.get ? protoStateDesc.get.call(ms) : mediaSessionPlaybackState;
                    },
                    set: function (value) {
                        if (protoStateDesc.set) {
                            protoStateDesc.set.call(ms, value);
                        }
                        mediaSessionPlaybackState = typeof value === 'string' ? value : 'none';
                        if (mediaSessionPlaybackState === 'playing') {
                            clearPendingPlayAttempt();
                        }
                        emitSnapshot(true);
                    }
                });
            } catch (_) {
                // Fallback if defineProperty fails
            }
        }

        if (typeof ms.setActionHandler === 'function' && !ownMetaDesc) {
            const origSetActionHandler = ms.setActionHandler.bind(ms);
            ms.setActionHandler = function (action, handler) {
                if (typeof handler === 'function') {
                    siteActionHandlers[action] = handler;
                } else {
                    delete siteActionHandlers[action];
                }
                return origSetActionHandler(action, handler);
            };
        }

        if (typeof ms.setPositionState === 'function' && !ownMetaDesc) {
            const origSetPositionState = ms.setPositionState.bind(ms);
            ms.setPositionState = function (state) {
                if (state && typeof state === 'object') {
                    const dur = Number(state.duration);
                    const pos = Number(state.position);
                    const rate = Number(state.playbackRate);
                    if (Number.isFinite(dur) && dur >= 0) {
                        mediaSessionPosition.duration = dur;
                    }
                    if (Number.isFinite(pos) && pos >= 0) {
                        mediaSessionPosition.position = pos;
                    }
                    if (Number.isFinite(rate) && rate > 0) {
                        mediaSessionPosition.playbackRate = rate;
                    }
                    mediaSessionPosition.updatedAt = Date.now();
                    emitSnapshot(false);
                }
                return origSetPositionState(state);
            };
        }
    }

    installMediaElementHooks();
    installMediaSessionHooks();
    installFailureDiagnosticHooks();

    // Scan existing media elements once DOM is ready
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', function () {
            getActiveMedia();
            emitSnapshot(true);
        }, { once: true });
    } else {
        getActiveMedia();
    }

    window.__applePodcastsBridge = {
        play: function () {
            playInternal();
        },
        pause: function () {
            pauseInternal();
        },
        seekBy: function (deltaSeconds) {
            const delta = Number(deltaSeconds) || 0;
            if (delta === 0) {
                return;
            }
            const media = getActiveMedia();
            if (delta < 0 && typeof siteActionHandlers.seekbackward === 'function') {
                try {
                    siteActionHandlers.seekbackward({
                        action: 'seekbackward',
                        seekOffset: Math.abs(delta)
                    });
                    emitSnapshot(true);
                    return;
                } catch (_) {
                    // Fall through to direct seek
                }
            }
            if (delta > 0 && typeof siteActionHandlers.seekforward === 'function') {
                try {
                    siteActionHandlers.seekforward({
                        action: 'seekforward',
                        seekOffset: delta
                    });
                    emitSnapshot(true);
                    return;
                } catch (_) {
                    // Fall through to direct seek
                }
            }
            if (media && Number.isFinite(media.currentTime)) {
                const maxDur = (Number.isFinite(media.duration) && media.duration > 0)
                    ? media.duration
                    : Infinity;
                media.currentTime = Math.max(0, Math.min(maxDur, media.currentTime + delta));
                emitSnapshot(true);
            }
        },
        seekTo: function (seconds) {
            const target = Math.max(0, Number(seconds) || 0);
            if (typeof siteActionHandlers.seekto === 'function') {
                try {
                    siteActionHandlers.seekto({
                        action: 'seekto',
                        seekTime: target,
                        fastSeek: false
                    });
                    emitSnapshot(true);
                    return;
                } catch (_) {
                    // Fall through to direct seek
                }
            }
            const media = getActiveMedia();
            if (media && Number.isFinite(media.currentTime)) {
                const maxDur = (Number.isFinite(media.duration) && media.duration > 0)
                    ? media.duration
                    : Infinity;
                media.currentTime = Math.max(0, Math.min(maxDur, target));
                emitSnapshot(true);
            }
        },
        setVolume: function (level) {
            setVolumeInternal(level);
        },
        restoreVolume: function () {
            restoreVolumeInternal();
        },
        finishTimerFadeAndPause: function () {
            finishTimerFadeAndPauseInternal();
        },
        setStopAtEpisodeEnd: function (enabled) {
            stopAtEpisodeEnd = Boolean(enabled);
            if (stopAtEpisodeEnd) {
                const media = getActiveMedia();
                const currentlyPlaying =
                    Boolean(media && !media.paused && !media.ended) ||
                    mediaSessionPlaybackState === 'playing';
                lockedEpisode = currentlyPlaying
                    ? captureEpisodeIdentity(media)
                    : { title: '', src: '' };
            } else {
                lockedEpisode = { title: '', src: '' };
            }
        },
        requestSync: function () {
            getActiveMedia();
            emitSnapshot(true);
        },
        cancelPendingPlayCheck: function () {
            clearPendingPlayAttempt();
        }
    };
})();
