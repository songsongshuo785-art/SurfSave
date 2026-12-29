package com.myAllVideoBrowser.ui.main.home.browser.webTab

import com.myAllVideoBrowser.ui.main.home.browser.WebViewMediaController
import com.myAllVideoBrowser.util.web.BrowserBridgeContract

/** Scripts and bridge call sites are kept outside the Fragment lifecycle. */
internal object BrowserPageScripts {
    private const val MEDIA_PROBE_BRIDGE_NAME = BrowserBridgeContract.MEDIA_ALIAS
    private const val TRANSLATION_BRIDGE_NAME = BrowserBridgeContract.TRANSLATION_ALIAS
    private const val MAX_PAGE_TRANSLATION_NODES = 96
    private const val TRANSLATION_MUTATION_DEBOUNCE_MS = 200L

    private val sendMedia = """
        function reportMedia(message) {
            var inbox = window['${BrowserBridgeContract.BRIDGE}'];
            if (inbox && typeof inbox.postMessage === 'function') {
                inbox.postMessage(${BrowserBridgeContract.VERSION}, '${BrowserBridgeContract.MEDIA}', message);
            } else {
                bridge.onMediaEvent(message);
            }
        }
    """.trimIndent()

    val IMAGE_SCAN_SCRIPT = """
        (function() {
            try {
                var bridge = window['$MEDIA_PROBE_BRIDGE_NAME'];
                if (!bridge || typeof bridge.onMediaEvent !== 'function') return;
                if (typeof window.__superxImageScanRun === 'function') {
                    window.__superxImageScanRun();
                    return;
                }

                var seen = {};
                var sent = 0;
                var maxImagesPerRun = 240;
                var minimumSize = 120;

                function absoluteUrl(raw) {
                    try { return new URL(String(raw || ''), document.baseURI || location.href).href; }
                    catch (e) { return ''; }
                }

                function extension(url) {
                    var clean = String(url || '').split('#')[0].split('?')[0].toLowerCase();
                    var dot = clean.lastIndexOf('.');
                    if (dot < 0) return '';
                    var value = clean.substring(dot + 1);
                    return value.length >= 2 && value.length <= 5 ? value : '';
                }

                function contentTypeFor(url) {
                    var ext = extension(url);
                    if (ext === 'jpg' || ext === 'jpeg') return 'image/jpeg';
                    if (ext === 'svg') return 'image/svg+xml';
                    return ext ? 'image/' + ext : 'image/*';
                }

                function emit(raw, title, width, height, allowUnknownSize) {
                    if (sent >= maxImagesPerRun) return;
                    var url = absoluteUrl(raw);
                    if (!/^https?:\/\//i.test(url) || seen[url]) return;
                    width = Number(width || 0);
                    height = Number(height || 0);
                    if ((width > 0 && width < minimumSize) || (height > 0 && height < minimumSize)) return;
                    if (width === 0 && height === 0 && !allowUnknownSize) return;
                    seen[url] = true;
                    try {
                        $sendMedia
                        reportMedia(JSON.stringify({
                            kind: 'image-scan',
                            url: url,
                            pageUrl: location.href,
                            method: 'GET',
                            contentType: contentTypeFor(url),
                            title: String(title || document.title || '').substring(0, 200),
                            width: width,
                            height: height
                        }));
                        sent++;
                    } catch (e) {}
                }

                function addImageCandidate(candidates, raw, allowUnknownSize) {
                    if (raw) candidates.push({ value: raw, allowUnknownSize: allowUnknownSize });
                }

                function scanImage(image) {
                    if (!image || sent >= maxImagesPerRun) return;
                    var candidates = [];
                    addImageCandidate(candidates, image.currentSrc, false);
                    addImageCandidate(candidates, image.src, false);
                    addImageCandidate(candidates, image.getAttribute('data-src'), true);
                    addImageCandidate(candidates, image.getAttribute('data-original'), true);
                    addImageCandidate(candidates, image.getAttribute('data-lazy-src'), true);
                    addImageCandidate(candidates, image.getAttribute('data-url'), true);
                    var srcset = image.getAttribute('srcset');
                    if (srcset) {
                        var srcsetItems = srcset.split(',');
                        for (var srcsetIndex = 0; srcsetIndex < srcsetItems.length; srcsetIndex++) {
                            addImageCandidate(candidates, srcsetItems[srcsetIndex].trim().split(/\s+/)[0], false);
                        }
                    }
                    var width = image.naturalWidth || image.width || Number(image.getAttribute('width') || 0);
                    var height = image.naturalHeight || image.height || Number(image.getAttribute('height') || 0);
                    var title = image.alt || image.title || document.title || '';
                    for (var index = 0; index < candidates.length && sent < maxImagesPerRun; index++) {
                        emit(candidates[index].value, title, width, height, candidates[index].allowUnknownSize);
                    }
                }

                function scanBackground(node, pseudo) {
                    if (!node || sent >= maxImagesPerRun) return;
                    var style = null;
                    try { style = window.getComputedStyle(node, pseudo || null); } catch (e) {}
                    var background = style && style.backgroundImage ? style.backgroundImage : '';
                    if (!background || background === 'none') return;
                    var bounds = node.getBoundingClientRect ? node.getBoundingClientRect() : { width: 0, height: 0 };
                    var matcher = /url\(\s*(['"]?)(.*?)\1\s*\)/g;
                    var match;
                    while ((match = matcher.exec(background)) !== null && sent < maxImagesPerRun) {
                        emit(match[2], node.getAttribute('aria-label') || node.title || document.title || '',
                            bounds.width, bounds.height, false);
                    }
                }

                function scanDocument() {
                    var images = document.images || [];
                    for (var imageIndex = 0; imageIndex < images.length && sent < maxImagesPerRun; imageIndex++) {
                        scanImage(images[imageIndex]);
                    }

                    var elements = document.querySelectorAll ? document.querySelectorAll('*') : [];
                    var elementLimit = Math.min(elements.length, 800);
                    for (var elementIndex = 0; elementIndex < elementLimit && sent < maxImagesPerRun; elementIndex++) {
                        var node = elements[elementIndex];
                        if (node.tagName && node.tagName.toLowerCase() !== 'img') {
                            scanBackground(node, null);
                            scanBackground(node, '::before');
                            scanBackground(node, '::after');
                        }
                        var dataBackground = node.getAttribute && (
                            node.getAttribute('data-background') ||
                            node.getAttribute('data-bg') ||
                            node.getAttribute('data-bg-src')
                        );
                        if (dataBackground) {
                            var bounds = node.getBoundingClientRect ? node.getBoundingClientRect() : { width: 0, height: 0 };
                            emit(dataBackground, node.getAttribute('aria-label') || node.title || document.title || '',
                                bounds.width, bounds.height, true);
                        }
                    }
                }

                // This entry point is intentionally manual. Each tap starts
                // a fresh bounded scan instead of installing a page-lifetime
                // MutationObserver or exhausting the cap permanently.
                window.__superxImageScanRun = function() {
                    seen = {};
                    sent = 0;
                    scanDocument();
                };
                window.__superxImageScanRun();
            } catch (e) {}
        })();
    """.trimIndent()

    val MEDIA_PROBE_SCRIPT = """
        (function() {
            ${WebViewMediaController.installPauseListenerScript}

            if (window.__superxMediaProbeInstalled) {
                return;
            }

            window.__superxMediaProbeInstalled = true;
            var bridgeName = '$MEDIA_PROBE_BRIDGE_NAME';
            var recent = {};

            function absoluteUrl(raw) {
                try {
                    if (!raw) {
                        return '';
                    }
                    if (typeof raw === 'object') {
                        raw = raw.url || raw.href || String(raw);
                    }
                    raw = String(raw);
                    if (!raw) {
                        return '';
                    }
                    if (raw.indexOf('blob:') === 0) {
                        return raw;
                    }
                    return new URL(raw, document.baseURI || location.href).href;
                } catch (e) {
                    return '';
                }
            }

            function looksLikeMedia(url, contentType, manifestKind) {
                var cleanUrl = String(url || '').split('#')[0].toLowerCase();
                var type = String(contentType || '').toLowerCase();

                return manifestKind === 'hls' || manifestKind === 'dash' ||
                    cleanUrl.indexOf('blob:') === 0 ||
                    /\.(m3u8|mpd|mp4|m4v|webm|mov|flv|ts|m4s)(\?|${'$'})/.test(cleanUrl) ||
                    type.indexOf('video') >= 0 ||
                    type.indexOf('audio') >= 0 ||
                    type.indexOf('mpegurl') >= 0 ||
                    type.indexOf('dash') >= 0 ||
                    type.indexOf('mp2t') >= 0 ||
                    type.indexOf('mp4') >= 0;
            }

            function send(kind, rawUrl, extra) {
                try {
                    var contentType = extra && extra.contentType ? extra.contentType : '';
                    var manifestKind = extra && extra.manifestKind ? extra.manifestKind : '';
                    var url = absoluteUrl(rawUrl);
                    if (!looksLikeMedia(url, contentType, manifestKind)) {
                        return;
                    }

                    var key = kind + '|' + url + '|' + contentType;
                    var now = Date.now ? Date.now() : new Date().getTime();
                    if (recent[key] && now - recent[key] < 2000) {
                        return;
                    }
                    recent[key] = now;

                    var bridge = window[bridgeName];
                    if (!bridge || typeof bridge.onMediaEvent !== 'function') {
                        return;
                    }

                    $sendMedia
                        reportMedia(JSON.stringify({
                        kind: kind,
                        url: url,
                        pageUrl: location.href,
                        method: extra && extra.method ? extra.method : 'GET',
                        status: extra && extra.status ? extra.status : 0,
                        contentType: contentType,
                        manifestKind: manifestKind
                    }));
                } catch (e) {
                }
            }

            function inspectSmallTextBody(kind, url, method, contentType, text) {
                try {
                    if (!text || text.length > 1000000) return;
                    var normalized = String(text).replace(/^\uFEFF/, '').trim();
                    var lower = normalized.substring(0, 4096).toLowerCase();
                    var manifestKind = '';
                    if (lower.indexOf('#extm3u') === 0) manifestKind = 'hls';
                    else if (/<(?:[a-z0-9_-]+:)?mpd(?:\s|>)/i.test(lower)) manifestKind = 'dash';
                    if (manifestKind) {
                        send(kind + '-manifest', url, {
                            method: method,
                            contentType: contentType,
                            manifestKind: manifestKind
                        });
                    }

                    var unescaped = normalized.replace(/\\\//g, '/');
                    var matches = unescaped.match(/https?:\/\/[^\s"'<>\\]+/g) || [];
                    var seen = {};
                    for (var index = 0; index < matches.length && index < 24; index++) {
                        var candidate = matches[index].replace(/[),\]}]+$/, '');
                        if (!seen[candidate] && looksLikeMedia(candidate, '', '')) {
                            seen[candidate] = true;
                            send(kind + '-body-url', candidate, { method: 'GET' });
                        }
                    }
                } catch (e) {
                }
            }

            function mayInspectResponseBody(response, contentType) {
                try {
                    var type = String(contentType || '').toLowerCase();
                    var length = parseInt(response.headers && response.headers.get('content-length') || '0', 10);
                    if (length > 1000000) return false;
                    return type.indexOf('text/') === 0 || type.indexOf('json') >= 0 ||
                        type.indexOf('xml') >= 0 || type.indexOf('octet-stream') >= 0 ||
                        type.indexOf('mpegurl') >= 0 || type.indexOf('dash') >= 0;
                } catch (e) {
                    return false;
                }
            }

            function inspectResponseBody(kind, url, method, contentType, response) {
                try {
                    var clone = response.clone();
                    if (clone.body && clone.body.getReader && window.TextDecoder) {
                        var reader = clone.body.getReader();
                        var decoder = new TextDecoder('utf-8');
                        var text = '';
                        var bytesRead = 0;
                        function finish() {
                            inspectSmallTextBody(kind, url, method, contentType, text);
                        }
                        function pump() {
                            reader.read().then(function(result) {
                                if (result.done) {
                                    text += decoder.decode();
                                    finish();
                                    return;
                                }
                                bytesRead += result.value ? result.value.byteLength : 0;
                                if (bytesRead > 1000000) {
                                    try { reader.cancel(); } catch (e) {}
                                    finish();
                                    return;
                                }
                                text += decoder.decode(result.value, { stream: true });
                                pump();
                            }).catch(function() {});
                        }
                        pump();
                        return;
                    }

                    var length = parseInt(response.headers && response.headers.get('content-length') || '0', 10);
                    if (length > 0 && length <= 1000000) {
                        clone.text().then(function(text) {
                            inspectSmallTextBody(kind, url, method, contentType, text);
                        }).catch(function() {});
                    }
                } catch (e) {
                }
            }

            var originalFetch = window.fetch;
            if (typeof originalFetch === 'function') {
                window.fetch = function(input, init) {
                    var requestUrl = input && input.url ? input.url : input;
                    var method = init && init.method ? init.method : (input && input.method ? input.method : 'GET');
                    send('fetch', requestUrl, { method: method });

                    return originalFetch.apply(this, arguments).then(function(response) {
                        try {
                            var responseContentType = response.headers ? (response.headers.get('content-type') || '') : '';
                            send('fetch-response', response.url || requestUrl, {
                                method: method,
                                status: response.status || 0,
                                contentType: responseContentType
                            });
                            if (mayInspectResponseBody(response, responseContentType)) {
                                inspectResponseBody(
                                    'fetch', response.url || requestUrl, method,
                                    responseContentType, response
                                );
                            }
                        } catch (e) {
                        }
                        return response;
                    });
                };
            }

            var OriginalXHR = window.XMLHttpRequest;
            if (typeof OriginalXHR === 'function') {
                var originalOpen = OriginalXHR.prototype.open;
                var originalSend = OriginalXHR.prototype.send;

                OriginalXHR.prototype.open = function(method, url) {
                    this.__superxMediaProbeMethod = method || 'GET';
                    this.__superxMediaProbeUrl = url;
                    return originalOpen.apply(this, arguments);
                };

                OriginalXHR.prototype.send = function() {
                    var xhr = this;
                    send('xhr', xhr.__superxMediaProbeUrl, { method: xhr.__superxMediaProbeMethod });

                    function report() {
                        try {
                            send('xhr-response', xhr.responseURL || xhr.__superxMediaProbeUrl, {
                                method: xhr.__superxMediaProbeMethod,
                                status: xhr.status || 0,
                                contentType: xhr.getResponseHeader('content-type') || ''
                            });
                        } catch (e) {
                        }
                    }

                    function inspectResponseText() {
                        try {
                            var text = '';
                            if (xhr.responseType === 'json') {
                                text = JSON.stringify(xhr.response || {});
                            } else if (!xhr.responseType || xhr.responseType === 'text') {
                                text = xhr.responseText || '';
                            } else {
                                return;
                            }
                            inspectSmallTextBody(
                                'xhr', xhr.responseURL || xhr.__superxMediaProbeUrl,
                                xhr.__superxMediaProbeMethod,
                                xhr.getResponseHeader('content-type') || '',
                                text
                            );
                        } catch (e) {
                        }
                    }

                    try {
                        xhr.addEventListener('readystatechange', function() {
                            if (xhr.readyState >= 2) {
                                report();
                            }
                        });
                        xhr.addEventListener('load', function() {
                            report();
                            inspectResponseText();
                        });
                    } catch (e) {
                    }

                    return originalSend.apply(this, arguments);
                };
            }

            try {
                function reportPerformanceEntries(entries) {
                    for (var index = 0; index < entries.length; index++) {
                        send('performance-resource', entries[index].name, { method: 'GET' });
                    }
                }
                if (window.PerformanceObserver) {
                    var resourceObserver = new PerformanceObserver(function(list) {
                        reportPerformanceEntries(list.getEntries());
                    });
                    resourceObserver.observe({ entryTypes: ['resource'] });
                }
                if (window.performance && performance.getEntriesByType) {
                    reportPerformanceEntries(performance.getEntriesByType('resource'));
                }
            } catch (e) {
            }

            if (window.URL && typeof window.URL.createObjectURL === 'function') {
                var originalCreateObjectURL = window.URL.createObjectURL;
                window.URL.createObjectURL = function(object) {
                    var objectUrl = originalCreateObjectURL.apply(this, arguments);
                    var type = '';
                    try {
                        type = object && object.type ? object.type : '';
                        if (!type && window.MediaSource && object instanceof MediaSource) {
                            type = 'mediasource';
                        }
                    } catch (e) {
                    }
                    send('blob-url', objectUrl, { contentType: type });
                    return objectUrl;
                };
            }

            function reportMediaElement(element) {
                try {
                    if (!element) {
                        return;
                    }
                    if (element.currentSrc) {
                        send('media-current-src', element.currentSrc, { contentType: element.type || '' });
                    }
                    if (element.src) {
                        send('media-src', element.src, { contentType: element.type || '' });
                    }
                    var sources = element.querySelectorAll ? element.querySelectorAll('source[src]') : [];
                    for (var i = 0; i < sources.length; i++) {
                        send('media-source', sources[i].src, { contentType: sources[i].type || '' });
                    }
                } catch (e) {
                }
            }

            try {
                if (window.HTMLMediaElement && HTMLMediaElement.prototype) {
                    var srcDescriptor = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
                    if (srcDescriptor && srcDescriptor.set && srcDescriptor.get) {
                        Object.defineProperty(HTMLMediaElement.prototype, 'src', {
                            configurable: true,
                            get: function() {
                                return srcDescriptor.get.call(this);
                            },
                            set: function(value) {
                                send('media-src-set', value, { contentType: this.type || '' });
                                return srcDescriptor.set.call(this, value);
                            }
                        });
                    }
                }
            } catch (e) {
            }

            function scanMediaElements() {
                try {
                    var elements = document.querySelectorAll('video,audio');
                    for (var i = 0; i < elements.length; i++) {
                        reportMediaElement(elements[i]);
                    }
                } catch (e) {
                }
            }

            try {
                var observer = new MutationObserver(function(mutations) {
                    for (var i = 0; i < mutations.length; i++) {
                        var mutation = mutations[i];
                        if (mutation.type === 'attributes') {
                            reportMediaElement(mutation.target);
                        }
                        for (var j = 0; j < mutation.addedNodes.length; j++) {
                            var node = mutation.addedNodes[j];
                            if (node && node.nodeType === 1) {
                                if (node.matches && node.matches('video,audio')) {
                                    reportMediaElement(node);
                                }
                                if (node.querySelectorAll) {
                                    var nested = node.querySelectorAll('video,audio');
                                    for (var k = 0; k < nested.length; k++) {
                                        reportMediaElement(nested[k]);
                                    }
                                }
                            }
                        }
                    }
                });

                observer.observe(document.documentElement || document, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['src']
                });
            } catch (e) {
            }

            if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', scanMediaElements);
            } else {
                scanMediaElements();
            }
        })()
    """.trimIndent()

    val PAGE_MEDIA_METADATA_SCRIPT = """
        (function() {
            try {
                var canonicalElement = document.querySelector('link[rel="canonical"]');
                var canonicalUrl = canonicalElement && canonicalElement.href
                    ? canonicalElement.href
                    : location.href;
                var videoObjects = [];
                var inspectedJsonNodes = 0;

                function hasVideoObjectType(value) {
                    var type = value && value['@type'];
                    if (Array.isArray(type)) {
                        return type.some(function(item) {
                            return String(item).toLowerCase() === 'videoobject';
                        });
                    }
                    return String(type || '').toLowerCase() === 'videoobject';
                }

                function walkJson(value, depth) {
                    if (!value || depth > 8 || videoObjects.length >= 64 || inspectedJsonNodes >= 2048) return;
                    inspectedJsonNodes += 1;
                    if (Array.isArray(value)) {
                        for (var index = 0; index < value.length; index++) {
                            walkJson(value[index], depth + 1);
                        }
                        return;
                    }
                    if (typeof value !== 'object') return;
                    if (hasVideoObjectType(value)) videoObjects.push(value);
                    Object.keys(value).forEach(function(key) {
                        walkJson(value[key], depth + 1);
                    });
                }

                var jsonLdScripts = document.querySelectorAll('script[type="application/ld+json"]');
                for (var scriptIndex = 0; scriptIndex < jsonLdScripts.length; scriptIndex++) {
                    try {
                        var jsonLdText = jsonLdScripts[scriptIndex].textContent || '';
                        if (jsonLdText.length <= 262144) {
                            walkJson(JSON.parse(jsonLdText), 0);
                        }
                    } catch (ignored) {
                    }
                }

                function referenceUrl(value) {
                    if (!value) return '';
                    if (typeof value === 'string') return value;
                    if (typeof value === 'object') return value['@id'] || value.url || '';
                    return '';
                }

                function normalizedUrl(value) {
                    try {
                        return new URL(referenceUrl(value), document.baseURI || location.href)
                            .href.split('#')[0].replace(/\/$/, '');
                    } catch (ignored) {
                        return '';
                    }
                }

                var normalizedCanonical = normalizedUrl(canonicalUrl);
                var selectedVideo = null;
                var selectedScore = -1;
                for (var objectIndex = 0; objectIndex < videoObjects.length; objectIndex++) {
                    var candidate = videoObjects[objectIndex];
                    var score = 0;
                    var pageReference = normalizedUrl(candidate.mainEntityOfPage);
                    var objectUrl = normalizedUrl(candidate.url);
                    if (pageReference && pageReference === normalizedCanonical) score += 100;
                    if (objectUrl && objectUrl === normalizedCanonical) score += 80;
                    if (candidate.contentUrl) score += 20;
                    if (candidate.duration) score += 10;
                    if (score > selectedScore) {
                        selectedScore = score;
                        selectedVideo = candidate;
                    }
                }

                var contentUrls = [];
                function addContentUrl(value) {
                    if (Array.isArray(value)) {
                        value.forEach(addContentUrl);
                        return;
                    }
                    var url = normalizedUrl(value);
                    if (url && /^https?:/i.test(url) && contentUrls.indexOf(url) < 0) {
                        contentUrls.push(url);
                    }
                }
                if (selectedVideo) addContentUrl(selectedVideo.contentUrl);
                document.querySelectorAll(
                    'meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]'
                ).forEach(function(meta) {
                    addContentUrl(meta.content || '');
                });

                var durationMeta = document.querySelector(
                    'meta[property="video:duration"],meta[name="video:duration"]'
                );
                return JSON.stringify({
                    pageUrl: location.href,
                    canonicalUrl: canonicalUrl,
                    contentUrls: contentUrls,
                    duration: selectedVideo && selectedVideo.duration
                        ? String(selectedVideo.duration)
                        : '',
                    durationSeconds: durationMeta && durationMeta.content
                        ? String(durationMeta.content)
                        : ''
                });
            } catch (error) {
                return JSON.stringify({
                    pageUrl: location.href,
                    canonicalUrl: location.href,
                    contentUrls: [],
                    duration: '',
                    durationSeconds: ''
                });
            }
        })()
    """.trimIndent()

    val KVS_PLAYER_RECOVERY_SCRIPT = """
        (function() {
            try {
                if (window.__superxKvsPlayerRecovered && document.querySelector('#kt_player video')) {
                    return 'already-recovered';
                }

                var holder = document.getElementById('kt_player');
                if (!holder) {
                    return;
                }

                var existingVideo = holder.querySelector('video');
                if (existingVideo && !existingVideo.error && (existingVideo.readyState >= 1 || existingVideo.currentSrc || existingVideo.src)) {
                    return 'video-ok';
                }

                var vars = window.flashvars;
                if (!vars || !vars.video_url) {
                    return 'no-flashvars';
                }

                function addCandidate(items, url, label) {
                    if (!url) {
                        return;
                    }
                    url = String(url).replace(/&amp;/g, '&');
                    if (url.indexOf('http://') !== 0 && url.indexOf('https://') !== 0) {
                        return;
                    }
                    for (var i = 0; i < items.length; i++) {
                        if (items[i].url === url) {
                            return;
                        }
                    }
                    items.push({
                        url: url,
                        label: label || 'Video'
                    });
                }

                var candidates = [];
                addCandidate(candidates, vars.video_url, vars.video_url_text);
                addCandidate(candidates, vars.video_alt_url, vars.video_alt_url_text);
                addCandidate(candidates, vars.video_alt_url2, vars.video_alt_url2_text);
                addCandidate(candidates, vars.video_alt_url3, vars.video_alt_url3_text);
                addCandidate(candidates, vars.video_alt_url4, vars.video_alt_url4_text);
                addCandidate(candidates, vars.video_alt_url5, vars.video_alt_url5_text);
                if (!candidates.length) {
                    return 'no-candidates';
                }

                window.__superxKvsPlayerRecovered = true;
                Array.prototype.slice.call(holder.querySelectorAll('video, object, embed')).forEach(function(node) {
                    if (node && node.parentNode) {
                        node.parentNode.removeChild(node);
                    }
                });
                holder.style.position = 'relative';
                holder.style.width = '100%';
                holder.style.minHeight = '220px';
                holder.style.aspectRatio = '16 / 9';
                holder.style.maxHeight = '80vh';
                holder.style.overflow = 'hidden';
                holder.style.background = '#050505';

                var video = document.createElement('video');
                video.controls = true;
                video.preload = 'metadata';
                video.playsInline = true;
                video.setAttribute('webkit-playsinline', 'true');
                video.style.width = '100%';
                video.style.height = '100%';
                video.style.minHeight = '220px';
                video.style.background = '#050505';
                video.style.objectFit = 'contain';
                if (vars.preview_url) {
                    video.poster = String(vars.preview_url).replace(/&amp;/g, '&');
                }

                var select = document.createElement('select');
                select.setAttribute('aria-label', 'Video quality');
                select.style.position = 'absolute';
                select.style.top = '8px';
                select.style.right = '8px';
                select.style.zIndex = '3';
                select.style.maxWidth = '44%';
                select.style.height = '34px';
                select.style.border = '0';
                select.style.borderRadius = '6px';
                select.style.padding = '0 8px';
                select.style.background = 'rgba(0,0,0,0.72)';
                select.style.color = '#fff';

                candidates.forEach(function(item, index) {
                    var option = document.createElement('option');
                    option.value = item.url;
                    option.textContent = item.label || ('Video ' + (index + 1));
                    select.appendChild(option);
                });

                function setSource(url, shouldPlay) {
                    var wasPlaying = shouldPlay || !video.paused;
                    video.src = url;
                    video.load();
                    if (wasPlaying) {
                        var promise = video.play();
                        if (promise && promise.catch) {
                            promise.catch(function() {});
                        }
                    }
                }

                select.addEventListener('change', function() {
                    setSource(select.value, true);
                });

                holder.appendChild(video);
                if (candidates.length > 1) {
                    holder.appendChild(select);
                }
                setSource(candidates[0].url, false);
                return 'recovered:' + candidates.length;
            } catch (e) {
                return 'error:' + (e && e.message ? e.message : e);
            }
        })()
    """.trimIndent()

    val PAGE_THUMBNAIL_SCRIPT = """
        (function() {
            function abs(url) {
                try {
                    return new URL(url, document.baseURI).href;
                } catch (e) {
                    return '';
                }
            }

            var candidates = [];
            Array.prototype.slice.call(document.querySelectorAll('video')).forEach(function(video) {
                if (video.poster) {
                    candidates.push(video.poster);
                }
            });

            [
                'meta[property="og:image"]',
                'meta[property="og:image:url"]',
                'meta[name="twitter:image"]',
                'meta[name="twitter:image:src"]',
                'link[rel="image_src"]'
            ].forEach(function(selector) {
                var node = document.querySelector(selector);
                var value = node && (node.content || node.href);
                if (value) {
                    candidates.push(value);
                }
            });

            for (var i = 0; i < candidates.length; i++) {
                var resolved = abs(candidates[i]);
                if (resolved.indexOf('http') === 0) {
                    return resolved;
                }
            }

            return '';
        })()
    """.trimIndent()

    val PAGE_LANGUAGE_SCRIPT = """
        (function() {
            var lang = document.documentElement && document.documentElement.lang;
            if (lang) {
                return lang;
            }

            var meta = document.querySelector('meta[http-equiv="content-language"], meta[name="language"]');
            return meta && (meta.content || meta.lang) || '';
        })()
    """.trimIndent()

    val PAGE_TRANSLATED_NODE_COUNT_SCRIPT = """
        (function() {
            var root = document.body || document.documentElement;
            if (!root) return 0;
            var count = 0;
            var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
            while (walker.nextNode()) {
                if (walker.currentNode.__superxTranslateTarget) count++;
            }
            return count;
        })()
    """.trimIndent()

    val RESTORE_PAGE_TRANSLATION_SCRIPT = """
        (function() {
            if (!window.__superxTranslateOriginals) {
                return 0;
            }

            var restored = 0;
            var walker = document.createTreeWalker(
                document.body || document.documentElement,
                NodeFilter.SHOW_TEXT
            );

            while (walker.nextNode()) {
                var node = walker.currentNode;
                var id = node.__superxTranslateId;
                if (id &&
                    Object.prototype.hasOwnProperty.call(window.__superxTranslateOriginals, id) &&
                    (!node.__superxTranslatedValue || node.nodeValue === node.__superxTranslatedValue)
                ) {
                    node.nodeValue = window.__superxTranslateOriginals[id];
                    restored++;
                }
                node.__superxTranslateId = null;
                node.__superxTranslateTarget = null;
                node.__superxTranslatedValue = null;
            }

            return restored;
        })()
    """.trimIndent()

    val EXTRACT_TRANSLATABLE_TEXT_SCRIPT = """
        (function(targetLanguage, maxNodes) {
            var root = document.body || document.documentElement;
            if (!root) {
                return '[]';
            }

            window.__superxTranslateOriginals = window.__superxTranslateOriginals || {};
            window.__superxTranslateMeta = window.__superxTranslateMeta || {};
            window.__superxTranslateCounter = window.__superxTranslateCounter || 1;

            var skipTags = {
                SCRIPT: true,
                STYLE: true,
                NOSCRIPT: true,
                TEXTAREA: true,
                INPUT: true,
                SELECT: true,
                OPTION: true,
                CODE: true,
                PRE: true,
                SVG: true,
                CANVAS: true
            };
            var nodes = [];

            function isVisible(element) {
                if (!element) {
                    return false;
                }
                var style = window.getComputedStyle(element);
                return style.display !== 'none' && style.visibility !== 'hidden' && style.opacity !== '0';
            }

            function cleanText(value) {
                return (value || '').replace(/\s+/g, ' ').trim();
            }

            function isInViewport(element) {
                if (!element || !element.getBoundingClientRect) return false;
                var rect = element.getBoundingClientRect();
                var width = window.innerWidth || document.documentElement.clientWidth || 0;
                var height = window.innerHeight || document.documentElement.clientHeight || 0;
                return rect.bottom >= 0 && rect.right >= 0 && rect.top <= height && rect.left <= width;
            }

            function isClearlyTargetText(text) {
                if (!targetLanguage || targetLanguage.indexOf('zh') !== 0) return false;
                var han = 0;
                var latin = 0;
                for (var index = 0; index < text.length; index++) {
                    var code = text.charCodeAt(index);
                    if ((code >= 0x3400 && code <= 0x9fff) ||
                        (code >= 0xf900 && code <= 0xfaff)) {
                        han++;
                    } else if ((code >= 0x0041 && code <= 0x005a) ||
                        (code >= 0x0061 && code <= 0x007a) ||
                        (code >= 0x00c0 && code <= 0x024f)) {
                        latin++;
                    }
                }
                return han >= 2 && han >= latin * 2;
            }

            function shouldSkipText(text) {
                if (!text || text.length < 2) {
                    return true;
                }
                if (/^https?:\/\//i.test(text)) {
                    return true;
                }
                if (!/[A-Za-z\u00C0-\uFFFF]/.test(text)) {
                    return true;
                }
                return false;
            }

            var scanLimit = maxNodes * 2 + 1;

            function collectTextNodes(scope) {
                if (!scope || nodes.length >= scanLimit) return;
                var walker = document.createTreeWalker(scope, NodeFilter.SHOW_TEXT, {
                    acceptNode: function(node) {
                        var parent = node.parentElement;
                        if (!parent || skipTags[parent.tagName] || parent.closest('[translate="no"], .notranslate')) {
                            return NodeFilter.FILTER_REJECT;
                        }
                        if (!isVisible(parent)) {
                            return NodeFilter.FILTER_REJECT;
                        }
                        if (node.__superxTranslateTarget === targetLanguage &&
                            node.__superxTranslatedValue === node.nodeValue
                        ) {
                            return NodeFilter.FILTER_REJECT;
                        }
                        if (node.__superxTranslationIgnoredTarget === targetLanguage &&
                            node.__superxTranslationIgnoredValue === node.nodeValue
                        ) {
                            return NodeFilter.FILTER_REJECT;
                        }
                        var text = cleanText(node.nodeValue);
                        if (shouldSkipText(text) || isClearlyTargetText(text)) {
                            return NodeFilter.FILTER_REJECT;
                        }
                        return NodeFilter.FILTER_ACCEPT;
                    }
                });

                while (walker.nextNode() && nodes.length < scanLimit) {
                    var node = walker.currentNode;
                    var raw = node.nodeValue || '';
                    var text = cleanText(raw);
                    if (node.__superxTranslateTarget && node.__superxTranslatedValue !== raw) {
                        node.__superxTranslateId = null;
                        node.__superxTranslateTarget = null;
                        node.__superxTranslatedValue = null;
                    }
                    if (node.__superxTranslationIgnoredTarget &&
                        node.__superxTranslationIgnoredValue !== raw
                    ) {
                        node.__superxTranslationIgnoredTarget = null;
                        node.__superxTranslationIgnoredValue = null;
                    }
                    var id = node.__superxTranslateId;
                    if (!id) {
                        id = 'sx_' + (window.__superxTranslateCounter++);
                        node.__superxTranslateId = id;
                        window.__superxTranslateOriginals[id] = raw;
                        window.__superxTranslateMeta[id] = {
                            prefix: (raw.match(/^\s*/) || [''])[0],
                            suffix: (raw.match(/\s*$/) || [''])[0]
                        };
                    }

                    nodes.push({
                        id: id,
                        text: text,
                        visible: isInViewport(node.parentElement),
                        order: nodes.length
                    });
                }
            }

            collectTextNodes(root);
            nodes.sort(function(first, second) {
                if (first.visible !== second.visible) return first.visible ? -1 : 1;
                return first.order - second.order;
            });

            return JSON.stringify({
                nodes: nodes.slice(0, maxNodes),
                hasMore: nodes.length > maxNodes
            });
        })(TARGET_LANGUAGE, $MAX_PAGE_TRANSLATION_NODES)
    """.trimIndent()

    val INSTALL_TRANSLATION_OBSERVER_SCRIPT = """
        (function() {
            if (window.__surfSaveTranslationObserverInstalled) return true;
            var root = document.documentElement || document;
            if (!root || !window.MutationObserver || !window.$TRANSLATION_BRIDGE_NAME) return false;
            var timer = null;
            var observer = new MutationObserver(function(mutations) {
                var shouldNotify = false;
                for (var index = 0; index < mutations.length; index++) {
                    var mutation = mutations[index];
                    if (mutation.type === 'characterData') {
                        var textNode = mutation.target;
                        var isOwnTranslation = textNode.__superxTranslateTarget &&
                            textNode.__superxTranslatedValue === textNode.nodeValue;
                        if (!isOwnTranslation) {
                            shouldNotify = true;
                            break;
                        }
                    } else if (mutation.type === 'childList' && mutation.addedNodes.length > 0) {
                        shouldNotify = true;
                        break;
                    }
                }
                if (!shouldNotify) return;
                if (timer) clearTimeout(timer);
                timer = setTimeout(function() {
                    try {
                        var inbox = window['${BrowserBridgeContract.BRIDGE}'];
                        if (inbox && typeof inbox.postMessage === 'function') {
                            inbox.postMessage(${BrowserBridgeContract.VERSION}, '${BrowserBridgeContract.TRANSLATION}', '');
                        } else {
                            window.$TRANSLATION_BRIDGE_NAME.onContentChanged();
                        }
                    } catch (e) {}
                }, $TRANSLATION_MUTATION_DEBOUNCE_MS);
            });
            observer.observe(root, { childList: true, subtree: true, characterData: true });
            window.__surfSaveTranslationObserverInstalled = true;
            window.__surfSaveTranslationObserver = observer;
            return true;
        })()
    """.trimIndent()
}
