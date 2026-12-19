(function () {
    'use strict';
    let canonical = '', entries = [], characters = [], images = [], config = {}, decorations = {};
    let initialized = false, started = false, manual = false, automatic = false, lastViewport = '', noteTargets = new Set();
    let frame = 0, endTimer = 0, resizeTimer = 0, touch = null, selectionTimer = 0, imageSelectionTimer = 0, overlay;
    let navigationAnchor = null, reflowAnchor = null;
    let sourceNotes = [];
    let suppressClickUntil = 0;
    let imageViewer = null, pendingImageTap = null;
    let autoScrollFrame = 0, autoScrollSpeed = 0, autoScrollTime = 0, autoScrollRemainder = 0;
    function setAutoScroll(speed) {
        if (autoScrollFrame) automatic = false;
        cancelAnimationFrame(autoScrollFrame); autoScrollFrame = 0; autoScrollTime = 0;
        autoScrollRemainder = 0;
        autoScrollSpeed = Number.isFinite(speed) && config.mode === 'SCROLL' ? Math.max(0, Math.min(160, speed)) : 0;
        if (!autoScrollSpeed) return;
        navigationAnchor = null; reflowAnchor = null;
        function tick(now) {
            if (document.hidden || manual) { setAutoScroll(0); return; }
            if (touch) { autoScrollTime = now; autoScrollFrame = requestAnimationFrame(tick); return; }
            const elapsed = autoScrollTime ? Math.min(50, now - autoScrollTime) / 1000 : 0;
            autoScrollTime = now;
            const maximum = Math.max(0, document.documentElement.scrollHeight - innerHeight);
            if (scrollY >= maximum - .5) { setAutoScroll(0); send('chapterStep', {direction:1}); return; }
            autoScrollRemainder += autoScrollSpeed * elapsed;
            const distance = Math.floor(autoScrollRemainder); autoScrollRemainder -= distance;
            if (distance) { automatic = true; scrollTo(0, Math.min(maximum, scrollY + distance)); schedule(); }
            autoScrollFrame = requestAnimationFrame(tick);
        }
        autoScrollFrame = requestAnimationFrame(tick);
    }
    let configurationGeneration = 0, resumeGeneration = 0, activeFont = null;
    let inBackground = false, visibilityRestoring = false, visibilityTimer = 0;
    let stableViewport = null, backgroundViewport = null;
    let foregroundNavigation = null;
    let dialogueMarked = false, dialogueMapping = null;
    const loadedFonts = new Map(), sourceMappings = [];
    const imageCrops = new Map();
    // Adapted from 7Mrlan/ebook build.66: a publication canvas belongs to the
    // document, not its constrained text column. Never infer it from a local card.
    let publisherBackground = null, publisherCanvas = null;
    const publisherColors = [];
    function capturePublicationAppearance() {
        const root = getComputedStyle(document.documentElement), body = getComputedStyle(document.body);
        const source = body.backgroundImage !== 'none' ? body : root.backgroundImage !== 'none' ? root : null;
        publisherBackground = source && source.background;
        const pending = [{node:document.body, protectedInk:false}];
        const transparent = value => value === 'transparent' || /^rgba\(.+,\s*0(?:\.0+)?\)$/.test(value);
        while (pending.length) {
            const {node, protectedInk} = pending.pop();
            if (!node.style || /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/.test(node.tagName)) continue;
            const css = getComputedStyle(node);
            const surface = protectedInk || node !== document.body && (node.namespaceURI !== 'http://www.w3.org/1999/xhtml' ||
                !transparent(css.backgroundColor) || css.backgroundImage !== 'none');
            publisherColors.push({node, surface, ink:[css.color, css.webkitTextFillColor || css.color],
                original:['color','-webkit-text-fill-color'].map(name => [node.style.getPropertyValue(name), node.style.getPropertyPriority(name)])});
            for (const child of node.children) pending.push({node:child, protectedInk:surface});
        }
        if (publisherBackground) {
            publisherCanvas = document.createElement('div'); publisherCanvas.id = 'eread-publication-background';
            publisherCanvas.setAttribute('aria-hidden', 'true');
            publisherCanvas.style.cssText = 'display:none;position:fixed;inset:0;z-index:-1;pointer-events:none;';
            publisherCanvas.style.background = publisherBackground;
            document.documentElement.appendChild(publisherCanvas);
            for (const node of [document.documentElement, document.body]) node.style.setProperty('background','none','important');
        }
    }
    function applyPublicationAppearance() {
        const authoredCanvas = !!publisherBackground && config.authorCss && !config.eink;
        if (publisherCanvas) publisherCanvas.style.display = authoredCanvas ? 'block' : 'none';
        const override = authoredCanvas || config.overrideInk || config.night || config.eink;
        const dialogueInk = /^#[a-f\d]{6}$/i.test(config.dialogueColor || '') ? config.dialogueColor : null;
        if (dialogueInk) document.documentElement.style.setProperty('--eread-dialogue-ink', dialogueInk);
        else document.documentElement.style.removeProperty('--eread-dialogue-ink');
        publisherColors.forEach(({node, surface, ink, original}) => {
            ['color','-webkit-text-fill-color'].forEach((name, index) => {
                if (config.customInk) node.style.setProperty(name,
                    node.namespaceURI === 'http://www.w3.org/1999/xhtml' ? config.color : ink[index], 'important');
                else if (override) node.style.setProperty(name, !config.eink && (authoredCanvas || surface) ? ink[index] : config.color, 'important');
                else if (original[index][0]) node.style.setProperty(name, original[index][0], original[index][1]);
                else node.style.removeProperty(name);
            });
        });
    }
    const rangeGeometry = new Map();
    let lastBridgeReport = 0;
    const readerStyle = document.createElement('style');
    readerStyle.id = 'eread-reader-style';
    const pageBoundary = document.createElement('i');
    pageBoundary.id = 'eread-page-boundary';
    let contentPages = 1;
    let pagedPosition = null;
    const nodeEntries = new WeakMap();
    const sourceFontRatios = new Set();
    const textByParent = new Map(), visibleTextParents = new Set();
    let paragraphObserver;
    const proseMetrics = new Set(), proseBlocks = new Set(), protectedMetrics = [], proseAlignment = new Map();
    function captureProseMetrics() {
        const excluded = 'h1,h2,h3,h4,h5,h6,header,footer,nav,figure,figcaption,table,pre,code,ruby,rt,rp,sup,sub,svg,math,script,style,noscript,template,button,input,textarea,select,[aria-hidden="true"]';
        const boundaries = new Set(), walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
        let text;
        while ((text = walker.nextNode())) {
            if (!text.nodeValue.trim()) continue;
            const element = text.parentElement;
            let boundary = element.closest(excluded);
            const block = element.closest('p,li,blockquote,dd,dt,div,section,article,body');
            if (!block) continue;
            for (let node = element; !boundary && node && node !== document.body; node = node.parentElement) {
                const css = getComputedStyle(node);
                if (css.position === 'absolute' || css.position === 'fixed' || css.cssFloat !== 'none' ||
                    css.backgroundImage !== 'none' || /^(?:center|right|end|-webkit-center|-webkit-right)$/.test(css.textAlign) ||
                    /^(?:doc-noteref|doc-footnote|doc-endnote|heading)$/.test(node.getAttribute('role') || '')) boundary = node;
            }
            if (boundary) { boundaries.add(boundary); continue; }
            proseBlocks.add(block);
            for (let node = element; node; node = node.parentElement) {
                proseMetrics.add(node);
                if (node === block) break;
            }
        }
        boundaries.forEach(node => {
            for (let parent = node.parentElement; parent; parent = parent.parentElement) if (proseMetrics.has(parent)) {
                const css = getComputedStyle(node);
                protectedMetrics.push({node, leading:css.lineHeight, tracking:css.letterSpacing}); break;
            }
        });
        proseBlocks.forEach(node => {
            if (getComputedStyle(node).textAlign === 'justify') proseAlignment.set(node,
                ['text-align','text-align-last'].map(name => [node.style.getPropertyValue(name), node.style.getPropertyPriority(name)]));
        });
    }
    let pageAnimation = null;
    let pageTransition = null;
    let resourceLayoutPending = false;
    const continuousHost = window.parent !== window ? window.parent.EReadContinuous : null;
    const frameChapter = continuousHost ? Number(window.frameElement.dataset.chapter) : -1;
    const bridge = continuousHost ? {
        event:json => continuousHost.event(frameChapter, JSON.parse(json), window.frameElement),
        conversionEnabled:() => window.parent.__ERead.conversionEnabled?.() ?? true,
        convert:text => window.parent.__ERead.convert(text)
    } : window.__ERead;
    function viewBounds() { return continuousHost ? continuousHost.bounds(frameChapter) : {top:0, bottom:innerHeight, height:innerHeight}; }
    function setPublicationViewport() {
        const height = viewBounds().height, style = document.documentElement.style;
        style.setProperty('--eread-publication-vh', height / 100 + 'px');
        style.setProperty('--eread-publication-vmin', Math.min(innerWidth, height) / 100 + 'px');
        style.setProperty('--eread-publication-vmax', Math.max(innerWidth, height) / 100 + 'px');
    }
    function adaptPublicationViewportUnits() {
        // A continuous chapter frame expands to its content height. Publisher viewport
        // units must use the reading window, or content and frame keep resizing each other.
        const units = /url\((?:[^)"']|"[^"]*"|'[^']*')*\)|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|(^|[^\w.-])([+-]?(?:\d*\.\d+|\d+)(?:e[+-]?\d+)?)[dsl]?(vh|vb|vmin|vmax)\b/gi;
        function rewrite(style) {
            Array.from(style).forEach(name => {
                const value = style.getPropertyValue(name);
                const replacement = value.replace(units, (token, before, amount, unit) => unit ?
                    before + `calc(${amount} * var(--eread-publication-${unit.toLowerCase() === 'vb' ? 'vh' : unit.toLowerCase()}))` : token);
                if (value !== replacement) style.setProperty(name, replacement, style.getPropertyPriority(name));
            });
        }
        const visited = new WeakSet();
        function visit(container) {
            if (!container || visited.has(container)) return;
            visited.add(container);
            let rules;
            try { rules = container.cssRules; } catch (_) { return; }
            if (!rules) return;
            Array.from(rules).forEach(rule => {
                if (rule.style) rewrite(rule.style);
                if (rule.styleSheet) visit(rule.styleSheet);
                visit(rule);
            });
        }
        Array.from(document.styleSheets).forEach(visit);
        document.querySelectorAll('[style]').forEach(node => rewrite(node.style));
        setPublicationViewport();
    }
    function measureChapter() {
        if (continuousHost) continuousHost.height(frameChapter, Math.max(document.body.offsetHeight, document.body.scrollHeight));
    }
    function send(type, values) { bridge.event(JSON.stringify(Object.assign({type: type}, values || {}))); }
    function fail(error) { send('error', {message: '原书排版失败：' + (error.message || String(error))}); }
    const whitespacePattern = /[\s\u00a0\u200b\ufeff]/;
    function whitespace(c) { return whitespacePattern.test(c); }
    function markBodyParagraphs() {
        captureProseMetrics();
        const structural = 'h1,h2,h3,h4,h5,h6,blockquote,pre,table,aside,figure,figcaption,header,footer,nav';
        const candidates = Array.from(document.querySelectorAll('p,div')).filter(node => node.textContent.trim() &&
            !node.closest(structural) && !node.querySelector('p,div,' + structural));
        const sizes = new Map();
        candidates.forEach(node => {
            const style = getComputedStyle(node);
            if (!/^(?:center|right|end|-webkit-center|-webkit-right)$/.test(style.textAlign)) {
                const size = Math.round(parseFloat(style.fontSize) * 100) / 100;
                sizes.set(size, (sizes.get(size) || 0) + node.textContent.trim().length);
            }
        });
        const dominantSize = Array.from(sizes).sort((a, b) => b[1] - a[1])[0];
        const bodySize = dominantSize ? dominantSize[0] : 16;
        // Finish reading the publisher's styles before marking paragraphs.
        // On long chapters, mixing DOM writes with computed-style reads forces
        // WebView to repeatedly update styles during chapter startup.
        const scales = new Map(), paragraphFlags = new Map(), bodySizeNodes = [], bodyWeightNodes = [];
        document.body.querySelectorAll('*').forEach(node => {
            if (!node.textContent.trim() || node.closest('script,style,noscript,template')) return;
            scales.set(node, parseFloat(getComputedStyle(node).fontSize) / bodySize);
        });
        candidates.forEach(node => {
            const style = getComputedStyle(node), text = node.textContent.trim(), size = parseFloat(style.fontSize);
            const paragraph = !/^(?:center|right|end|-webkit-center|-webkit-right)$/.test(style.textAlign);
            if (paragraph) paragraphFlags.set(node, {body:false, indent:false});
            const special = !paragraph ||
                style.fontStyle !== 'normal' || Number(style.fontWeight) >= 600 ||
                (text.length <= 80 && (size > bodySize * 1.15 || size < bodySize * .85));
            if (special) return;
            const indent = !node.closest('ul,ol,li,dl,dt,dd') && parseFloat(style.textIndent) >= 0 &&
                !/^(?:flex|inline-flex|grid|inline-grid)$/.test(style.display) && style.cssFloat === 'none' &&
                /^(?:static|relative)$/.test(style.position);
            // Keep emphasis and note markers, while ordinary EPUB span/font wrappers
            // inherit the software body size instead of pinning the publisher's size.
            paragraphFlags.set(node, {body:true, indent:indent});
            scales.set(node, 1);
            node.querySelectorAll('*').forEach(child => {
                if (child.closest('sup,sub,ruby,rt,code,kbd')) return;
                const childStyle = getComputedStyle(child);
                if (Math.abs(parseFloat(childStyle.fontSize) - size) < .1) {
                    scales.set(child, 1); bodySizeNodes.push(child);
                }
                if (childStyle.fontWeight === style.fontWeight) bodyWeightNodes.push(child);
            });
        });
        scales.forEach((ratio, node) => {
            const value = String(Math.round(ratio * 10000) / 10000);
            node.dataset.ereadScale = value; sourceFontRatios.add(value);
        });
        paragraphFlags.forEach(({body, indent}, node) => {
            node.dataset.ereadParagraph = '1';
            if (body) node.dataset.ereadBody = '1';
            if (indent) node.dataset.ereadIndent = '1';
        });
        bodySizeNodes.forEach(node => { node.dataset.ereadBodySize = '1'; });
        bodyWeightNodes.forEach(node => { node.dataset.ereadBodyWeight = '1'; });
    }
    function lowerBound(array, value) {
        let low = 0, high = array.length;
        while (low < high) { const mid = (low + high) >>> 1; if (array[mid] < value) low = mid + 1; else high = mid; }
        return low;
    }
    function pageHorizontal() { return config.mode === 'PAGED' && !config.vertical; }
    function pageStride() { return pageHorizontal() ? innerWidth / (config.dual ? 2 : 1) : viewBounds().height; }
    function pageIndex() {
        return config.mode !== 'SCROLL' && pagedPosition !== null ? pagedPosition :
            Math.max(0, Math.round((pageHorizontal() ? scrollX : scrollY) / pageStride()));
    }
    function scrollToPage(page) {
        pagedPosition = page;
        const target = page * pageStride();
        scrollTo(pageHorizontal() ? target : 0, pageHorizontal() ? 0 : target);
    }
    function keepPagedViewport() {
        if (config.mode === 'SCROLL' || pagedPosition === null || !getSelection().isCollapsed) return;
        const horizontal = pageHorizontal(), target = pagedPosition * pageStride();
        if (horizontal ? Math.abs(scrollX - target) > .5 || scrollY : Math.abs(scrollY - target) > .5 || scrollX)
            scrollToPage(pagedPosition);
    }
    function pageCount() {
        if (continuousHost) return Math.max(1, Math.ceil(document.body.scrollHeight / pageStride()));
        if (config.mode !== 'SCROLL') return contentPages;
        const size = pageHorizontal() ? document.documentElement.scrollWidth : document.documentElement.scrollHeight;
        return Math.max(1, Math.ceil((size - 1) / pageStride()));
    }
    function fitPageBoundary() {
        pageViewports.clear(); rangeGeometry.clear();
        pageBoundary.style.display = 'none';
        if (config.mode === 'SCROLL') return;
        const horizontal = pageHorizontal(), stride = pageStride();
        const size = horizontal ? document.documentElement.scrollWidth : document.documentElement.scrollHeight;
        contentPages = Math.max(1, Math.ceil((size - 1) / stride));
        const span = horizontal && config.dual ? 2 : 1;
        const end = Math.ceil(contentPages / span) * span * stride - 1;
        // A partial final column has no trailing column gap. Give the scrollable
        // document its full last viewport, keeping the publisher DOM unchanged.
        pageBoundary.style.cssText = `position:absolute!important;display:block!important;visibility:hidden!important;pointer-events:none!important;` +
            `width:1px!important;height:1px!important;left:${horizontal ? end : 0}px!important;top:${horizontal ? 0 : end}px!important;`;
        if (!pageBoundary.isConnected) document.documentElement.appendChild(pageBoundary);
    }
    function bounds(rect) { return {left: rect.left, top: rect.top, right: rect.right, bottom: rect.bottom}; }
    function visible(rect) { const view = viewBounds(); return rect.right > 0 && rect.left < innerWidth && rect.bottom > view.top && rect.top < view.bottom; }
    function imageCropTarget(node) {
        let target = node.closest('svg') || node;
        while (target.ownerSVGElement) target = target.ownerSVGElement;
        return target;
    }
    function imageAt(target) {
        const node = target?.closest?.('img,svg,image');
        return node ? imageCropTarget(node) : null;
    }
    function gesture(touches, dy = 0) {
        if (!touches.length) return null;
        const first = touches[0], second = touches[1] || first;
        return {x:(first.clientX + second.clientX) / 2, y:(first.clientY + second.clientY) / 2 + dy,
            distance:Math.hypot(first.clientX - second.clientX, first.clientY - second.clientY), count:touches.length};
    }
    function closeImageViewer() {
        if (!imageViewer) return;
        imageViewer.layer.remove();
        imageViewer = null; touch = null;
        suppressClickUntil = Date.now() + 300;
        send('imageView', {open:false});
    }
    function updateImageViewer(point) {
        const state = imageViewer;
        const previous = state.point;
        state.point = point;
        if (!point || !previous || point.count !== previous.count) return;
        const {width, height} = state.layer.getBoundingClientRect();
        const zoom = Math.max(1, Math.min(5, state.zoom * (previous.distance ? point.distance / previous.distance : 1)));
        const ratio = zoom / state.zoom;
        const fitWidth = Math.min(width, height * state.aspect), fitHeight = fitWidth / state.aspect;
        const maxX = Math.max(0, (fitWidth * zoom - width) / 2), maxY = Math.max(0, (fitHeight * zoom - height) / 2);
        state.x = Math.max(-maxX, Math.min(maxX, point.x - width / 2 - (previous.x - width / 2 - state.x) * ratio));
        state.y = Math.max(-maxY, Math.min(maxY, point.y - height / 2 - (previous.y - height / 2 - state.y) * ratio));
        state.zoom = zoom;
        state.picture.style.transform = `translate(${state.x}px,${state.y}px) scale(${zoom})`;
    }
    function openImageViewer(node, point = null) {
        if (!node || imageViewer) return;
        clearTimeout(pendingImageTap?.timer); pendingImageTap = null;
        clearTimeout(imageSelectionTimer);
        setAutoScroll(0);
        if (continuousHost) continuousHost.pauseAutoScroll();
        finishPageAnimation();
        getSelection().removeAllRanges();
        const host = continuousHost ? window.parent.document : document;
        const layer = host.createElement('div'), picture = node.cloneNode(true);
        picture.removeAttribute('id');
        const rect = node.getBoundingClientRect();
        const aspect = node.naturalWidth && node.naturalHeight ? node.naturalWidth / node.naturalHeight :
            (rect.height > 0 && rect.width > 0 ? rect.width / rect.height : 1);
        if (node.tagName === 'IMG') {
            picture.removeAttribute('srcset'); picture.removeAttribute('sizes'); picture.src = node.currentSrc || node.src;
        } else {
            for (const image of picture.querySelectorAll('image,use')) {
                const href = image.getAttribute('href') || image.getAttribute('xlink:href');
                if (href && !href.startsWith('#')) {
                    image.removeAttribute('xlink:href'); image.setAttribute('href', new URL(href, document.baseURI).href);
                }
            }
        }
        layer.id = 'eread-image-viewer';
        layer.setAttribute('role', 'dialog');
        layer.setAttribute('aria-label', '查看大图');
        layer.style.cssText = 'position:fixed!important;inset:0!important;z-index:2147483647!important;' +
            'display:block!important;background:#121212!important;overflow:hidden!important;touch-action:none!important;';
        picture.style.cssText = 'display:block!important;position:static!important;float:none!important;width:100%!important;' +
            'height:100%!important;max-height:none!important;max-width:none!important;margin:0!important;' +
            'object-fit:contain!important;pointer-events:none!important;';
        const close = host.createElement('button');
        close.type = 'button'; close.textContent = '×'; close.setAttribute('aria-label', '关闭大图');
        close.style.cssText = 'position:absolute!important;right:12px!important;top:12px!important;width:44px;height:44px;' +
            'font:26px sans-serif!important;border:0;border-radius:22px;background:#333;color:white!important;';
        close.addEventListener('click', event => { event.stopPropagation(); closeImageViewer(); });
        layer.append(picture, close);
        host.documentElement.appendChild(layer);
        imageViewer = {layer, picture, aspect, point, zoom:1, x:0, y:0};
        for (const type of ['touchstart','touchmove','touchend','touchcancel']) layer.addEventListener(type, event => {
            event.stopPropagation();
            if (event.target === close) return;
            event.preventDefault();
            updateImageViewer(gesture(event.touches));
        }, {passive:false});
        layer.addEventListener('click', event => event.stopPropagation());
        layer.addEventListener('wheel', event => { event.preventDefault(); event.stopPropagation(); }, {passive:false});
        touch = null;
        if (manual) endManual();
        send('imageView', {open:true});
    }
    function sourceGesture(event) {
        return gesture(event.touches, continuousHost ? window.frameElement.getBoundingClientRect().top : 0);
    }
    function imageBounds(image) {
        const target = imageCropTarget(image.node), crop = imageCrops.get(target);
        if (!crop) return image.node.getBoundingClientRect();
        if (crop.parts) {
            const first = crop.frame.getBoundingClientRect();
            if (visible(first)) return first;
            for (const part of crop.parts) {
                const bounds = part.getBoundingClientRect();
                if (visible(bounds)) return bounds;
            }
            return first;
        }
        const frame = crop.frame.getBoundingClientRect();
        if (target === image.node) return frame;
        const rect = image.node.getBoundingClientRect();
        const left = Math.max(frame.left, rect.left), right = Math.min(frame.right, rect.right);
        const top = Math.max(frame.top, rect.top), bottom = Math.min(frame.bottom, rect.bottom);
        return right > left && bottom > top ? {left, right, top, bottom, width:right-left, height:bottom-top} :
            {left:0, right:0, top:0, bottom:0, width:0, height:0};
    }
    function applyImageCrop() {
        function restore(node, style) {
            if (style === null) node.removeAttribute('style'); else node.setAttribute('style', style);
        }
        imageCrops.forEach((state, node) => {
            if (state.parts) state.parts.forEach(part => part.remove());
            if (state.created) state.frame.replaceWith(node); else restore(state.frame, state.frameStyle);
            restore(node, state.style);
        });
        imageCrops.clear();
        const crop = config.imageCrop;
        if (!crop || !crop.enabled) return;
        const margin = key => Number.isFinite(Number(crop[key])) ? Math.max(0, Math.min(.4, Number(crop[key]))) : 0;
        const left = margin('left'), right = margin('right'), top = margin('top'), bottom = margin('bottom');
        const split = typeof crop.fitWidth === 'boolean' && !config.vertical;
        const cropping = left || right || top || bottom;
        if (!cropping && !split) return;
        const maxWidth = Math.max(32, innerWidth / (pageHorizontal() && config.dual ? 2 : 1) - config.left - config.right);
        const widthRatio = 1 - left - right, heightRatio = 1 - top - bottom;
        const maxHeight = Math.max(32, viewBounds().height - config.top - config.bottom);
        // Measure the original layout in one batch before writing any crop frames.
        // Keep img/srcset and SVG nodes intact, so resource loading and text offsets do not change.
        const layout = Array.from(document.body.querySelectorAll('img,svg')).filter(node => !node.parentElement.closest('svg')).map(node => {
            const rect = node.getBoundingClientRect(), style = getComputedStyle(node);
            const height = node.naturalWidth > 0 ? rect.width * node.naturalHeight / node.naturalWidth : rect.height;
            if (!(rect.width > 0 && height > 0)) return null;
            // Leave small decorations, inline art and publisher floats alone.
            const host = node.parentElement;
            const standalone = split && node.naturalWidth && host.children.length === 1 &&
                !host.textContent.trim() && (host.hasAttribute('data-eread-image-page') ||
                    (rect.width >= maxWidth * .8 && height >= maxHeight * .65 && style.float === 'none'));
            if (!cropping && !standalone) return null;
            const scale = Math.min(1 / widthRatio, maxHeight / (height * heightRatio));
            const picture = node.parentElement.tagName === 'PICTURE' ? node.parentElement : null;
            const properties = Object.fromEntries(['margin-left', 'margin-right', 'margin-top', 'margin-bottom', 'float',
                'vertical-align', 'align-self', 'justify-self', 'order', 'z-index'].map(key => [key, style.getPropertyValue(key)]));
            properties.display = style.display === 'block' ? 'block' : 'inline-block';
            properties.position = style.position === 'static' ? 'relative' : style.position;
            if (style.position !== 'static') ['top', 'right', 'bottom', 'left'].forEach(key => properties[key] = style.getPropertyValue(key));
            if (standalone && host.tagName !== 'PICTURE' && host !== document.body) {
                const scroll = config.mode === 'SCROLL';
                const w = node.naturalWidth * widthRatio, h = node.naturalHeight * heightRatio;
                const zoom = scroll ? (crop.fitWidth ? maxWidth / w : Math.min(maxWidth / w, maxHeight / h)) :
                    Math.min(crop.fitWidth ? maxWidth / w : maxHeight / h, 128 * maxWidth / w, 128 * maxHeight / h);
                return {node, host, width:w * zoom, height:h * zoom, scroll};
            }
            return {node, picture, properties, width:rect.width * scale, height:height * scale};
        }).filter(Boolean);
        layout.forEach(item => {
            if (item.host) {
                const {node,host,width,height,scroll} = item;
                const parts = [], fw = maxWidth, fh = scroll ? height : maxHeight;
                const count = Math.ceil(Math.max(1, width / fw - .00001, height / fh - .00001));
                imageCrops.set(node, {frame:host, parts, style:node.getAttribute('style'), frameStyle:host.getAttribute('style')});
                let last = host;
                for (let i = 0; i < count; i++) {
                    const frame = i ? document.createElement('div') : host;
                    const image = i ? node.cloneNode(false) : node;
                    if (i) {
                        image.removeAttribute('id');
                        frame.dataset.ereadImagePage = 'fit';
                        frame.appendChild(image); last.after(frame); last = frame; parts.push(frame);
                    }
                    const set = (el, props) => Object.entries(props).forEach(([k,v]) => el.style.setProperty(k,v,'important'));
                    set(frame, {position:'relative',display:'block',margin:'0',padding:'0',overflow:'hidden',
                        width:fw+'px',height:fh+'px','max-height':'none','break-inside':'avoid','text-indent':'0'});
                    const offset = (extent, space) => extent <= space ? (space-extent)/2 : -Math.min(i*space,extent-space);
                    set(image, {position:'absolute',width:width/widthRatio+'px',height:height/heightRatio+'px',
                        top:offset(height,fh)-height*top/heightRatio+'px',left:offset(width,fw)-width*left/widthRatio+'px',
                        right:'auto',bottom:'auto',margin:'0',padding:'0','max-height':'none','max-width':'none'});
                }
                return;
            }
            const node = item.node, frame = item.picture || document.createElement('span');
            imageCrops.set(node, {frame, created:!item.picture, style:node.getAttribute('style'), frameStyle:frame.getAttribute('style')});
            if (!item.picture) { node.before(frame); frame.appendChild(node); frame.dataset.ereadImageCrop = '1'; }
            Object.entries(Object.assign(item.properties, {overflow:'hidden', width:item.width * widthRatio + 'px',
                height:item.height * heightRatio + 'px', 'max-width':'100%', 'box-sizing':'content-box', 'break-inside':'avoid'}))
                .forEach(([key, value]) => frame.style.setProperty(key, value, 'important'));
            Object.entries({position:'absolute', width:item.width + 'px', height:item.height + 'px',
                left:-item.width * left + 'px', top:-item.height * top + 'px', right:'auto', bottom:'auto',
                'max-width':'none', 'max-height':'none', 'min-width':'0', 'min-height':'0', margin:'0', 'box-sizing':'border-box'})
                .forEach(([key, value]) => node.style.setProperty(key, value, 'important'));
        });
    }
    function domPoint(offset, end) {
        if (!characters.length) return {node: document.body, offset: 0};
        let index = lowerBound(characters, Math.max(0, Math.min(canonical.length, offset)));
        if (end) index--;
        index = Math.max(0, Math.min(characters.length - 1, index));
        const character = mapped[index];
        const entry = entries[character.entry];
        return {node: entry.node, offset: end ? character.end : character.start};
    }
    let mapped = [];
    function rangeFor(start, end) {
        const from = domPoint(start, false), to = domPoint(end, true), range = document.createRange();
        range.setStart(from.node, from.offset);
        range.setEnd(to.node, Math.max(from.node === to.node ? from.offset : 0, to.offset));
        return range;
    }
    function canonicalPoint(node, offset, end) {
        if (node.nodeType !== Node.TEXT_NODE) {
            const child = end ? node.childNodes[Math.max(0, offset - 1)] : node.childNodes[offset];
            if (!child) return null;
            if (child.nodeType === Node.TEXT_NODE) node = child;
            else {
                const walker = document.createTreeWalker(child, NodeFilter.SHOW_TEXT);
                node = walker.nextNode();
                if (end) { let next; while ((next = walker.nextNode())) node = next; }
            }
            offset = node && end ? node.length : 0;
        }
        const entry = node && nodeEntries.get(node);
        if (!entry || !entry.canonical.length) return null;
        let index = lowerBound(entry.display, offset);
        if (end) return index === 0 ? entry.canonical[0] : entry.canonical[index - 1] + 1;
        return index >= entry.canonical.length ? entry.canonical[entry.canonical.length - 1] + 1 : entry.canonical[index];
    }
    function caretLocation(x, y) {
        let node, offset;
        if (document.caretPositionFromPoint) {
            const point = document.caretPositionFromPoint(x, y);
            if (point) { node = point.offsetNode; offset = point.offset; }
        } else if (document.caretRangeFromPoint) {
            const point = document.caretRangeFromPoint(x, y);
            if (point) { node = point.startContainer; offset = point.startOffset; }
        }
        return node ? {node:node, offset:offset} : null;
    }
    function caret(x, y, end, requireVisible, nodes) {
        const point = caretLocation(x, y);
        if (!point) return null;
        const offset = canonicalPoint(point.node, point.offset, end);
        if (offset === null) return null;
        if (nodes) nodes.add(domPoint(offset, end).node);
        if (requireVisible && !Array.from(rangeFor(end ? Math.max(0, offset - 1) : offset,
            end ? offset : Math.min(canonical.length, offset + 1)).getClientRects()).some(visible)) return null;
        return offset;
    }
    const pageViewports = new Map();
    function viewport() {
        // Stable page geometry is reused only after animation and selection settle.
        const key = config.mode !== 'SCROLL' && !continuousHost && !pageAnimation && !pageTransition &&
            getSelection().isCollapsed && !resourceLayoutPending ? [scrollX,scrollY,innerWidth,innerHeight,pageIndex(),contentPages].join(':') : null;
        if (key && pageViewports.has(key)) return {...pageViewports.get(key), scrolling:manual};
        const result = measureViewport();
        if (key) {
            if (pageViewports.size >= 12) pageViewports.delete(pageViewports.keys().next().value);
            pageViewports.set(key, result);
        }
        return result;
    }
    function measureViewport() {
        const points = [], shownImages = [], nodes = new Set();
        if (!continuousHost) visibleTextParents.forEach(parent => textByParent.get(parent).forEach(node => nodes.add(node)));
        // A bounded sample of the visible viewport, never a scan of every page or glyph.
        const left = Math.max(2, config.left || 0), right = innerWidth - Math.max(2, config.right || 0);
        const view = viewBounds();
        const top = Math.max(view.top + 2, config.top || 0), bottom = Math.min(view.bottom - 2, innerHeight - (config.bottom || 0));
        for (let row = 0; row <= 8; row++) for (let column = 0; column <= 4; column++) {
            const x = left + (right - left) * column / 4, y = top + (bottom - top) * row / 8;
            const point = caretLocation(x, y);
            if (!point) continue;
            for (const end of [false, true]) {
                const offset = canonicalPoint(point.node, point.offset, end);
                if (offset === null) continue;
                nodes.add(domPoint(offset, end).node);
                if (rectsFor(end ? Math.max(0, offset - 1) : offset,
                    end ? offset : Math.min(canonical.length, offset + 1)).length) points.push(offset);
            }
        }
        // Sampling discovers nearby text nodes; their actual line boxes fill gaps
        // between samples without walking every glyph or every page in the chapter.
        nodes.forEach(node => {
            const range = document.createRange(); range.selectNodeContents(node);
            const rects = Array.from(range.getClientRects());
            const entry = nodeEntries.get(node);
            if (entry?.canonical.length && rects.length && rects.every(rect =>
                rect.left >= 0 && rect.right <= innerWidth && rect.top >= view.top && rect.bottom <= view.bottom)) {
                // The complete text node is on this page. Its existing source map
                // already gives both endpoints, including inline tags and whitespace.
                points.push(entry.canonical[0], entry.canonical[entry.canonical.length - 1] + 1);
                return;
            }
            rects.filter(visible).forEach(rect => {
                const x = Math.max(1, Math.min(innerWidth - 1, (rect.left + rect.right) / 2));
                const y = Math.max(view.top + 1, Math.min(view.bottom - 1, (rect.top + rect.bottom) / 2));
                const start = caret(config.vertical ? x : Math.max(1, rect.left + .5),
                    config.vertical ? Math.max(view.top + 1, rect.top + .5) : y, false, true);
                const end = caret(config.vertical ? x : Math.min(innerWidth - 1, rect.right - .5),
                    config.vertical ? Math.min(view.bottom - 1, rect.bottom - .5) : y, true, true);
                if (start !== null) points.push(start);
                if (end !== null) points.push(end);
            });
        });
        const imageOnly = !points.length;
        let imageIndex;
        images.forEach((image, index) => {
            if (visible(imageBounds(image))) {
                if (imageOnly && imageIndex === undefined) imageIndex = index;
                if (image.path) shownImages.push(image.path);
                points.push(image.offset);
            }
        });
        // Whitespace immediately before a sampled glyph belongs to the same paragraph.
        const anchorOffset = points.length ? Math.min.apply(null, points) : 0;
        let start = anchorOffset;
        let end = points.length ? Math.max.apply(null, points) : canonical.length;
        while (start > 0 && whitespace(canonical[start - 1])) start--;
        while (end < canonical.length && whitespace(canonical[end])) end++;
        const horizontal = pageHorizontal(), position = horizontal ? scrollX : continuousHost ? view.top : scrollY;
        const extent = horizontal ? document.documentElement.scrollWidth : document.documentElement.scrollHeight;
        return {offset: start, endOffset: imageOnly && imageIndex !== undefined ? start : end,
            anchorOffset, positionOnly: points.length === 0 && config.mode !== 'SCROLL',
            imageIndex, page: continuousHost ? Math.floor(position / pageStride()) : pageIndex(), pages: pageCount(), images: shownImages, scrolling: manual,
            atStart: position <= 1, atEnd: position + (horizontal ? innerWidth : view.height) >= extent - 1};
    }
    function report(force) {
        if (!started || inBackground || visibilityRestoring || document.hidden || pageAnimation || pageTransition || touch?.dragging) return;
        if (resourceLayoutPending) {
            resourceLayoutPending = false;
            refreshResourceLayout();
            return;
        }
        keepPagedViewport();
        const now = performance.now();
        if (!force && now - lastBridgeReport < 80) { drawDecorations(); return; }
        lastBridgeReport = now;
        const state = viewport(), signature = JSON.stringify(state);
        stableViewport = {anchor:readingAnchor(state), x:scrollX, y:scrollY, page:state.page,
            width:innerWidth, height:innerHeight, config:JSON.stringify(config)};
        if (force || signature !== lastViewport) { lastViewport = signature; send('viewport', state); }
        drawDecorations();
    }
    function refreshResourceLayout() {
        const page = pageIndex();
        pageViewports.clear(); rangeGeometry.clear();
        applyImageCrop();
        if (continuousHost) { measureChapter(); report(true); return; }
        fitPageBoundary();
        const anchor = reflowAnchor || navigationAnchor;
        if (config.mode !== 'SCROLL') moveToPage(anchor?.lastPage ? pageCount() - 1 : page);
        else if (anchor) navigate(anchor, true);
        else report(true);
    }
    function readingAnchor(current = viewport()) {
        if (reflowAnchor) return reflowAnchor;
        const anchor = navigationAnchor;
        const fallback = config.mode === 'SCROLL' ? current : {...current, offset:current.anchorOffset};
        if (!anchor) return fallback;
        if (anchor.lastPage) return current.atEnd ? anchor : fallback;
        if (anchor.imageIndex !== undefined) return anchor.imageIndex === current.imageIndex ? anchor : fallback;
        if (anchor.image) return current.images.includes(anchor.image) ? anchor : fallback;
        if (anchor.positionOnly) return current.positionOnly && current.page === anchor.page ? anchor : fallback;
        const range = rangeFor(anchor.offset, Math.min(canonical.length, anchor.offset + 1));
        return Array.from(range.getClientRects()).some(visible) ? anchor : fallback;
    }
    function schedule() {
        if (!frame) frame = requestAnimationFrame(function () { frame = 0; if (!getSelection().isCollapsed) alignPagedSelection(); report(false); });
    }
    function beginManual() {
        navigationAnchor = null; reflowAnchor = null;
        if (!manual) { manual = true; send('manualStart'); }
        clearTimeout(endTimer);
    }
    function endManual() {
        clearTimeout(endTimer);
        endTimer = setTimeout(function () { manual = false; send('manualEnd'); report(true); }, 140);
    }
    function moveToPage(page) {
        finishPageAnimation();
        const span = pageHorizontal() && config.dual ? 2 : 1;
        const target = Math.floor(Math.max(0, Math.min(pageCount() - 1, page)) / span) * span;
        automatic = true;
        scrollToPage(target);
        if (started) requestAnimationFrame(function () { automatic = false; report(true); });
        else automatic = false;
    }
    function navigate(command, reflow) {
        if (!reflow) reflowAnchor = null;
        finishPageAnimation();
        navigationAnchor = {offset: command.offset || 0, image: command.image, imageIndex: command.imageIndex,
            lastPage: command.lastPage, positionOnly: command.positionOnly, page: command.page};
        if (!continuousHost && (command.lastPage || command.positionOnly && config.mode !== 'SCROLL')) {
            moveToPage(command.lastPage ? pageCount() - 1 : command.page);
            return;
        }
        const targetImage = command.imageIndex === undefined ?
            command.image && images.reduce((nearest, image) => image.path === command.image &&
                (!nearest || Math.abs(image.offset - (command.offset || 0)) < Math.abs(nearest.offset - (command.offset || 0))) ?
                image : nearest, null) : images[command.imageIndex];
        const range = targetImage ? null : rangeFor(command.offset || 0, Math.min(canonical.length, (command.offset || 0) + 1));
        const rect = targetImage ? imageBounds(targetImage) : range.getBoundingClientRect();
        if (continuousHost) {
            measureChapter();
            const y = command.lastPage ? Math.max(0, document.body.scrollHeight - viewBounds().height) : rect.top + scrollY - (config.top || 0);
            continuousHost.navigateLocal(frameChapter, y, command.ensureVisible); return;
        }
        if (command.ensureVisible && visible(rect)) { report(true); return; }
        if (config.mode === 'SCROLL') {
            automatic = true;
            scrollTo(0, Math.max(0, rect.top + scrollY - (config.top || 0)));
            requestAnimationFrame(function () { automatic = false; report(true); });
        } else {
            const coordinate = pageHorizontal() ? rect.left + scrollX : rect.top + scrollY;
            moveToPage(Math.floor((coordinate + .5) / pageStride()));
        }
    }
    function step(direction, user = false) {
        navigationAnchor = null; reflowAnchor = null;
        if (config.mode === 'SCROLL') {
            if (user) beginManual();
            const maximum = Math.max(0, document.documentElement.scrollHeight - innerHeight);
            const target = Math.max(0, Math.min(maximum, scrollY + direction * innerHeight * .85));
            if ((direction > 0 && scrollY >= maximum - 1) || (direction < 0 && scrollY <= 1)) send('chapterStep', {direction: direction});
            else {
                scrollTo(0, target);
                // A single programmatic step can fall inside the scroll report throttle.
                if (!user) requestAnimationFrame(() => report(true));
            }
            if (user) endManual();
            return;
        }
        const span = pageHorizontal() && config.dual ? 2 : 1;
        const target = (pageTransition ? pageTransition.page : pageIndex()) + direction * span;
        if (user) beginManual();
        if (target < 0 || target >= pageCount()) send('chapterStep', {direction: direction});
        else if (config.eink || config.mode === 'VERTICAL_PAGED') moveToPage(target);
        else transitionPage(target, direction);
        if (user) endManual();
    }
    function finishPageAnimation() {
        if (pageTransition) {
            const previous = pageTransition; pageTransition = null;
            previous.animations.forEach(animation => animation.cancel());
            previous.transition.skipTransition(); automatic = false;
            scrollToPage(previous.drag && previous.commit !== true ? previous.origin : previous.page);
        }
        if (!pageAnimation) return;
        const previous = pageAnimation; pageAnimation = null;
        cancelAnimationFrame(previous.frame);
        scrollToPage(previous.page);
        automatic = false;
        if (overlay) overlay.style.visibility = '';
    }
    function usesPageSnapshots() { return config.turn !== 'SLIDE' && !!document.startViewTransition; }
    function transitionPage(page, direction, dragging) {
        finishPageAnimation();
        // Only effects that fold or cover paper need two captured pages.
        if (!usesPageSnapshots()) { slidePageViewport(page); return; }
        const state = {page:page, origin:pageIndex(), transition:null, animations:[], drag:!!dragging, progress:0, commit:null};
        pageTransition = state; automatic = true;
        state.transition = document.startViewTransition(function () {
            if (pageTransition !== state) return;
            scrollToPage(page);
        });
        state.transition.ready.then(function () {
            if (pageTransition !== state) return;
            const curl = config.turn === 'CURL', forward = direction > 0;
            const moving = forward ? 'old' : 'new', fixed = forward ? 'new' : 'old';
            const movingPseudo = '::view-transition-' + moving + '(root)';
            const still = document.documentElement.animate([{zIndex:1},{zIndex:1}],
                {duration:curl ? 280 : 180, fill:'both', pseudoElement:'::view-transition-' + fixed + '(root)'});
            const start = curl ? 'perspective(1400px) rotateY(0deg)' : 'translateX(0)';
            const end = curl ? 'perspective(1400px) rotateY(-110deg)' : 'translateX(-100%)';
            const frames = [
                {transform:start, filter:'brightness(1)', zIndex:2, transformOrigin:'left center'},
                {transform:end, filter:curl ? 'brightness(.65)' : 'brightness(1)', zIndex:2, transformOrigin:'left center'}
            ];
            const animation = document.documentElement.animate(forward ? frames : frames.reverse(),
                {duration:curl ? 280 : 180, easing:dragging ? 'linear' : 'cubic-bezier(.2,.65,.3,1)', fill:'both', pseudoElement:movingPseudo});
            animation.id = still.id = 'eread-page-turn';
            state.animations.push(animation, still);
            if (dragging) {
                state.animations.forEach(animation => { animation.pause(); animation.currentTime = state.progress * Number(animation.effect.getTiming().duration); });
                if (state.commit !== null) settleEdgeTransition(state, state.commit);
            }
        }).catch(function () { /* A resize or a newer navigation can skip a transition. */ });
        state.transition.finished.then(function () {
            state.animations.forEach(animation => animation.cancel());
            if (pageTransition !== state) return;
            if (state.drag && !state.commit) scrollToPage(state.origin);
            pageTransition = null; automatic = false; report(true);
        });
    }
    function settleEdgeTransition(state, commit) {
        state.commit = commit;
        state.animations.forEach(animation => { animation.playbackRate = commit ? 1 : -1; animation.play(); });
    }
    function edgeDrag(point) {
        if (!touch || touch.selecting || (!touch.dragging && Date.now() - touch.time >= 500) || config.mode !== 'PAGED' || config.vertical || config.eink) return false;
        if (!touch.dragging && !getSelection().isCollapsed) { touch.selecting = true; return false; }
        const dx = touch.x - point.clientX;
        if (!touch.dragging && (Math.abs(dx) <= 6 || Math.abs(point.clientY - touch.y) > Math.abs(dx))) return false;
        const direction = touch.dragging ? touch.edge : dx > 0 ? 1 : -1;
        touch.edge = direction;
        const delta = dx * direction;
        const progress = Math.max(0, Math.min(.999, delta / innerWidth));
        if (!touch.dragging && delta <= 6) return false;
        if (!touch.dragging) {
            touch.dragging = true; clearTimeout(selectionTimer); getSelection().removeAllRanges();
            beginManual();
            const span = config.dual ? 2 : 1, target = pageIndex() + direction * span;
            touch.origin = pageIndex(); touch.target = target;
            if (target >= 0 && target < pageCount() && usesPageSnapshots()) transitionPage(target, direction, true);
            else if (overlay) overlay.style.visibility = 'hidden';
        }
        touch.progress = progress;
        if (pageTransition?.drag) {
            pageTransition.progress = progress;
            pageTransition.animations.forEach(animation => { animation.currentTime = progress * Number(animation.effect.getTiming().duration); });
        } else scrollTo(touch.origin * pageStride() + direction * progress * innerWidth, 0);
        return true;
    }
    function releaseEdgeDrag(previous, cancel) {
        suppressClickUntil = Date.now() + 300;
        const commit = !cancel && (previous.progress >= .10 || previous.progress * innerWidth >= 16 &&
            previous.progress * innerWidth / Math.max(1, Date.now() - previous.time) >= .35);
        if (pageTransition?.drag) { settleEdgeTransition(pageTransition, commit); if (manual) endManual(); return; }
        const outside = previous.target < 0 || previous.target >= pageCount();
        if (commit && outside) {
            if (overlay) overlay.style.visibility = '';
            send('chapterStep', {direction:previous.edge});
        }
        else slidePageViewport(commit ? previous.target : previous.origin);
        if (manual) endManual();
    }
    function slidePageViewport(page) {
        const from = scrollX, to = page * pageStride(), start = performance.now();
        if (from === to) {
            if (overlay) overlay.style.visibility = '';
            moveToPage(page); return;
        }
        const state = {page:page, frame:0};
        pagedPosition = page;
        pageAnimation = state;
        automatic = true;
        if (overlay) overlay.style.visibility = 'hidden';
        function frame(now) {
            const progress = Math.max(0, Math.min(1, (now - start) / 180));
            if (progress < 1) {
                scrollTo(from + (to - from) * (1 - (1 - progress) ** 3), 0);
                state.frame = requestAnimationFrame(frame);
                return;
            }
            scrollToPage(page);
            pageAnimation = null; automatic = false;
            if (overlay) overlay.style.visibility = '';
            report(true);
        }
        state.frame = requestAnimationFrame(frame);
    }
    async function configure(next, preserve, force) {
        if (started && (inBackground || document.hidden)) { config = next; return; }
        if (!force && started && !dialogueMapping && JSON.stringify(next) === JSON.stringify(config)) return;
        const generation = ++configurationGeneration;
        if (!force && started && !dialogueMapping && (!next.dialogueColor || dialogueMarked)) {
            const paintKeys = ['color', 'customInk', 'dialogueColor'];
            if (Object.keys({...config, ...next}).every(key => paintKeys.includes(key) || JSON.stringify(config[key]) === JSON.stringify(next[key]))) {
                config = next;
                applyPublicationAppearance();
                return;
            }
        }
        let font = null;
        if (next.font === 'eread-selected') {
            if (!loadedFonts.has(next.fontUrl)) {
                const face = new FontFace('eread-selected', `url(${JSON.stringify(next.fontUrl)})`);
                loadedFonts.set(next.fontUrl, face.load().catch(error => { loadedFonts.delete(next.fontUrl); throw error; }));
            }
            font = await loadedFonts.get(next.fontUrl);
            if (generation !== configurationGeneration) return;
        }
        finishPageAnimation();
        keepPagedViewport();
        const anchor = preserve && started && (!continuousHost || continuousHost.isActive(frameChapter))
            ? (backgroundViewport?.anchor || (dialogueMapping ? reflowAnchor : readingAnchor())) : null;
        if (anchor && !reflowAnchor) reflowAnchor = {...anchor};
        if (started && next.dialogueColor && !dialogueMarked && !dialogueMapping) {
            entries.forEach(entry => { entry.node.data = entry.original; nodeEntries.delete(entry.node); });
            entries = [];
            sourceMappings.length = 0;
            dialogueMapping = buildMap(next.dialogueColor, true).then(observeMappedText).finally(() => { dialogueMapping = null; });
        }
        if (dialogueMapping) {
            await dialogueMapping;
            if (generation !== configurationGeneration) return;
        }
        if (next.mode === 'SCROLL' || next.mode !== config.mode || next.vertical !== config.vertical) pagedPosition = null;
        config = next;
        if (continuousHost) setPublicationViewport();
        if (activeFont !== font) {
            if (activeFont) document.fonts.delete(activeFont);
            if (font) document.fonts.add(font);
            activeFont = font;
        }
        while (loadedFonts.size > 3) {
            const key = loadedFonts.keys().next().value;
            if (key === config.fontUrl) { const value = loadedFonts.get(key); loadedFonts.delete(key); loadedFonts.set(key, value); }
            else loadedFonts.delete(key);
        }
        if (config.paperImage) { const paper = new Image(); paper.src = config.paperImage; }
        pageViewports.clear(); rangeGeometry.clear();
        const horizontal = pageHorizontal(), scrolling = config.mode === 'SCROLL', vertical = !!config.vertical;
        const column = innerWidth / (config.dual && horizontal ? 2 : 1);
        const width = Math.max(32, column - config.left - config.right);
        const height = Math.max(32, viewBounds().height - config.top - config.bottom);
        const family = config.font === 'eread-selected' ? 'eread-selected' : config.font;
        const software = !config.authorCss ? `
            ${Array.from(sourceFontRatios).map(ratio => `[data-eread-scale="${ratio}"] { font-size:${config.fontSize * Number(ratio)}px!important; }`).join('\n')}
            [data-eread-body] { font-size:${config.fontSize}px!important; line-height:${config.lineHeight}px!important;
                letter-spacing:${config.letterSpacing}px!important; font-weight:${config.bold ? 700 : 400}!important;
                margin-top:0!important; margin-bottom:${config.paragraphGap}px!important; }
            ${vertical ? `[data-eread-body] { margin-block-start:0!important; margin-block-end:${config.paragraphGap}px!important; margin-inline:0!important; }` : ''}
            [data-eread-body-size] { font-size:inherit!important; line-height:inherit!important; letter-spacing:inherit!important; }
            [data-eread-body-weight] { font-weight:inherit!important; }
        ` : '';
        readerStyle.textContent = `
            ::view-transition { pointer-events:none; }
            ::view-transition-group(root),::view-transition-old(root),::view-transition-new(root) { animation:none; }
            ::view-transition-image-pair(root) { isolation:isolate; }
            ::view-transition-old(root),::view-transition-new(root) { mix-blend-mode:normal; height:100%; object-fit:fill; backface-visibility:hidden;
                background:${config.paper || '#fff'} ${config.paperImage ? `linear-gradient(${config.night ? 'rgba(0,0,0,.72),rgba(0,0,0,.72)' : config.inkPaper ? 'transparent,transparent' : 'rgba(255,255,255,.72),rgba(255,255,255,.72)'}),url('${config.paperImage}') center/${config.inkPaper ? '100% 100%' : 'cover'}` : ''}; }
            html { margin:0!important; padding:0!important; width:100%!important; height:${continuousHost ? 'auto' : '100%'}!important; writing-mode:horizontal-tb!important; scroll-behavior:auto!important; overflow-anchor:none!important; overflow:${scrolling && !continuousHost ? 'auto' : 'hidden'}!important; background:transparent!important; isolation:isolate; }
            body { box-sizing:content-box!important; margin:0!important; padding:${config.top}px ${config.right}px ${config.bottom}px ${config.left}px!important;
                width:${horizontal ? width : Math.max(32, innerWidth - config.left - config.right)}px!important; min-width:0!important;
                height:${horizontal || vertical ? height + 'px' : 'auto'}!important; min-height:${horizontal || vertical ? '0' : height + 'px'}!important;
                writing-mode:${vertical ? 'vertical-rl' : 'horizontal-tb'}!important; text-orientation:mixed!important;
                column-width:${vertical ? height + 'px' : horizontal ? width + 'px' : 'auto'}!important; column-count:auto!important;
                column-gap:${vertical ? config.top + config.bottom : config.left + config.right}px!important; column-fill:auto!important; background:transparent!important;
                color:${config.color}!important; font-size:${config.fontSize}px; -webkit-text-size-adjust:none!important; overflow:visible!important; }
            body,body * { font-family:${family}!important; }
            body [data-eread-dialogue] { display:contents!important; font:inherit!important; letter-spacing:inherit!important;
                color:var(--eread-dialogue-ink,inherit)!important; -webkit-text-fill-color:var(--eread-dialogue-ink,inherit)!important; }
            ${vertical ? 'body * { writing-mode:inherit!important; text-orientation:inherit!important; }' : ''}
            ${software}
            ${!config.authorCss ? 'h1,h2,h3 { break-after:avoid; break-inside:avoid; }' : ''}
            ${config.eink ? 'body * { background-color:transparent!important; }' : ''}
            img,svg,image,video { max-width:100%!important; max-height:${height}px${scrolling ? '' : '!important'}; object-fit:contain; break-inside:avoid; }
            ${scrolling ? '' : `body [data-eread-image-page] { display:block!important;position:relative!important;
                width:100%!important;height:${height}px!important;min-height:0!important;max-height:${height}px!important;
                box-sizing:border-box!important;margin:0!important;padding:0!important;overflow:hidden!important;
                -webkit-column-break-inside:avoid;break-inside:avoid; }
                body [data-eread-image-page="break"] { -webkit-column-break-before:always;-webkit-column-break-after:always;
                break-before:column!important;break-after:column!important; }
                body [data-eread-image-page] > img, body [data-eread-image-page] > svg,
                body [data-eread-image-page] > picture { position:absolute!important;inset:0!important;top:0!important;left:0!important;
                bottom:0!important;right:0!important;margin:auto!important;padding:0!important;max-width:100%!important;
                max-height:100%!important;width:auto!important;height:auto!important;object-fit:contain!important; }
                body [data-eread-image-page] > picture { display:flex!important;align-items:center!important;justify-content:center!important; }
                body [data-eread-image-page] > picture > img { max-height:100%!important;max-width:100%!important; }`}
            table { max-width:100%; } a { color:inherit; } a[href] { text-decoration:underline; }
            #eread-overlays { position:${continuousHost ? 'absolute' : 'fixed'}!important; inset:0!important; padding:0!important; margin:0!important; pointer-events:none!important;
                z-index:2147483646!important; width:100vw!important; height:100vh!important; columns:auto!important; }
            #eread-overlays > i { position:absolute!important; margin:0!important; padding:0!important; pointer-events:none!important; }
            ::selection { background:rgba(104,120,68,.35); }
        `;
        // Apply after publisher inline declarations too; otherwise inline !important
        // margins and author-CSS mode silently defeat the paragraph-gap control.
        document.querySelectorAll('[data-eread-paragraph]').forEach(node => {
            node.style.setProperty('margin-block-start', '0px', 'important');
            node.style.setProperty('margin-block-end', Math.max(0, Number(config.paragraphGap) || 0) + 'px', 'important');
            if (node.dataset.ereadIndent) node.style.setProperty('text-indent',
                (Number.isFinite(config.indent) ? config.indent : 2) + 'em', 'important');
        });
        proseMetrics.forEach(node => {
            node.style.setProperty('line-height', String(config.lineHeight / Math.max(1, config.fontSize)), 'important');
            node.style.setProperty('letter-spacing', config.letterSpacing + 'px', 'important');
        });
        proseAlignment.forEach((original, node) => {
            ['text-align','text-align-last'].forEach((name, index) => {
                if (Number(config.letterSpacing) !== 0) node.style.setProperty(name, index ? 'auto' : 'start', 'important');
                else if (original[index][0]) node.style.setProperty(name, original[index][0], original[index][1]);
                else node.style.removeProperty(name);
            });
        });
        protectedMetrics.forEach(({node, leading, tracking}) => {
            node.style.setProperty('line-height', leading, 'important');
            node.style.setProperty('letter-spacing', tracking, 'important');
        });
        applyPublicationAppearance();
        if (!started) return;
        applyImageCrop();
        fitPageBoundary();
        measureChapter();
        if (anchor && (!continuousHost || continuousHost.isActive(frameChapter)))
            navigate(anchor, true);
        requestAnimationFrame(() => { if (generation === configurationGeneration) report(true); });
    }
    function rectsFor(start, end) {
        if (end <= start || start < 0 || !characters.length) return [];
        const key = start + ':' + end;
        let cached = rangeGeometry.get(key);
        if (!cached) {
            cached = Array.from(rangeFor(start, end).getClientRects()).map(rect => ({
                left:rect.left + scrollX, right:rect.right + scrollX, top:rect.top + scrollY,
                bottom:rect.bottom + scrollY, width:rect.width, height:rect.height
            }));
            if (rangeGeometry.size >= 2048) rangeGeometry.delete(rangeGeometry.keys().next().value);
            rangeGeometry.set(key, cached);
        }
        return cached.map(rect => ({left:rect.left - scrollX, right:rect.right - scrollX,
            top:rect.top - scrollY, bottom:rect.bottom - scrollY, width:rect.width, height:rect.height})).filter(visible);
    }
    function decorationRects() {
        const result = [];
        (decorations.annotations || []).forEach(item => {
            const image = item.image && images.find(image => image.path === item.image);
            const rects = image ? [imageBounds(image)].filter(visible) : rectsFor(item.start, item.end);
            rects.forEach(rect => result.push({item: item, rect: rect}));
        });
        return result;
    }
    function drawDecorations() {
        if (!overlay) return;
        overlay.textContent = '';
        function mark(rect, kind, color, wavy) {
            if (!visible(rect)) return;
            const line = document.createElement('i');
            line.style.cssText = `left:${rect.left}px;top:${rect.top}px;width:${rect.width}px;height:${rect.height}px;`;
            if (kind === 'UNDERLINE' || kind === 'NOTE') {
                if (config.vertical) {
                    line.style.borderRight = `2px solid ${color}`;
                    if (wavy) { line.style.borderRight = '0'; line.style.background = `url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='4' height='8'%3E%3Cpath d='M2 0 Q0 2 2 4 T2 8' fill='none' stroke='%23${color.replace('#', '')}' stroke-width='1.5'/%3E%3C/svg%3E") top right/4px 8px repeat-y`; }
                } else {
                    line.style.borderBottom = `2px solid ${color}`;
                    if (wavy) { line.style.borderBottom = '0'; line.style.background = `url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='8' height='4'%3E%3Cpath d='M0 2 Q2 0 4 2 T8 2' fill='none' stroke='%23${color.replace('#', '')}' stroke-width='1.5'/%3E%3C/svg%3E") bottom left/8px 4px repeat-x`; }
                }
            } else { line.style.backgroundColor = color; line.style.opacity = '.3'; }
            overlay.appendChild(line);
        }
        decorationRects().forEach(({item, rect}) => {
            const color = item.color == null ? '#b89a45' : '#' + (Number(item.color) >>> 0).toString(16).padStart(8, '0').slice(-6);
            mark(rect, item.kind, color, item.underline === 'WAVY');
        });
        sourceNotes.forEach(note => rectsFor(note.start, note.end).forEach(rect => mark(rect, 'NOTE', config.color, false)));
        rectsFor(decorations.spokenStart, decorations.spokenEnd).forEach(rect => mark(rect, 'SPEECH', '#e8a75c', false));
        if (decorations.search) {
            let from = 0, found, count = 0;
            while ((found = canonical.indexOf(decorations.search, from)) >= 0 && count++ < 1000) {
                rectsFor(found, found + decorations.search.length).forEach(rect => mark(rect, 'SEARCH', '#e5c33b', false));
                from = found + Math.max(1, decorations.search.length);
            }
        }
        rectsFor(decorations.selectionStart, decorations.selectionEnd).forEach(rect => mark(rect, 'SELECTION', '#687844', false));
    }
    function alignPagedSelection() {
        if (config.mode !== 'PAGED' || config.vertical || continuousHost || pageAnimation || pageTransition || touch?.dragging) return;
        const span = config.dual ? 2 : 1;
        const page = Math.max(0, Math.min(pageCount() - 1, getSelection().isCollapsed && pagedPosition !== null ?
            pagedPosition : Math.round(scrollX / (pageStride() * span)) * span));
        const target = page * pageStride();
        if (pagedPosition !== null && page !== pagedPosition) { navigationAnchor = null; reflowAnchor = null; }
        pagedPosition = page;
        if (Math.abs(scrollX - target) > .5 || scrollY !== 0) scrollToPage(page);
    }
    function selection() {
        clearTimeout(selectionTimer);
        selectionTimer = setTimeout(function () {
            alignPagedSelection();
            const selected = getSelection();
            if (!selected || selected.isCollapsed || !selected.rangeCount) { send('selection', {start:0, end:0}); return; }
            const range = selected.getRangeAt(0), start = canonicalPoint(range.startContainer, range.startOffset, false);
            const end = canonicalPoint(range.endContainer, range.endOffset, true);
            if (start !== null && end !== null) send('selection', Object.assign({start:start, end:end, page:pageIndex()}, bounds(range.getBoundingClientRect())));
        }, 60);
    }
    function markDialogue(nodes) {
        const blockSelector = 'p,div,li,dt,dd,blockquote,section,article,h1,h2,h3,h4,h5,h6,td,th';
        const closing = new Map([['“','”'],['「','」'],['『','』'],['﹁','﹂'],['﹃','﹄'],['"','"']]);
        let group = [], block;
        function markGroup() {
            if (!group.length) return;
            const text = group.map(node => node.data).join('');
            const stack = [], ranges = [];
            for (let i = 0; i < text.length; i++) {
                const char = text[i], opening = stack[stack.length - 1];
                if (opening?.end === char) {
                    stack.pop();
                    if (i > opening.start + 1) ranges.push([opening.start, i + 1]);
                } else if (closing.has(char)) stack.push({start:i, end:closing.get(char)});
            }
            ranges.sort((a, b) => a[0] - b[0]);
            const quotes = [];
            for (const range of ranges) {
                const last = quotes[quotes.length - 1];
                if (last && range[0] < last[1]) last[1] = Math.max(last[1], range[1]);
                else quotes.push(range);
            }
            let offset = 0, index = 0;
            for (const node of group) {
                const limit = offset + node.length;
                while (index < quotes.length && quotes[index][1] <= offset) index++;
                const parts = [];
                for (let i = index; i < quotes.length && quotes[i][0] < limit; i++) {
                    const [start, end] = quotes[i];
                    parts.push([Math.max(0, start - offset), Math.min(node.length, end - offset)]);
                }
                for (const [start, end] of parts.reverse()) {
                    if (end <= start) continue;
                    if (end < node.length) node.splitText(end);
                    const quoted = start > 0 ? node.splitText(start) : node;
                    const span = document.createElement('span');
                    span.dataset.ereadDialogue = '1';
                    quoted.before(span);
                    span.appendChild(quoted);
                }
                offset = limit;
            }
        }
        for (const node of nodes) {
            const parent = node.parentElement;
            const next = parent.closest(blockSelector) || document.body;
            if (next !== block || parent.closest('pre,code,ruby,svg,math')) {
                markGroup();
                group = [];
                block = next;
            }
            if (!parent.closest('pre,code,ruby,svg,math')) group.push(node);
        }
        markGroup();
    }
    function observeMappedText() {
        // Dialogue spans can split existing text nodes after the first render.
        if (paragraphObserver) paragraphObserver.disconnect();
        visibleTextParents.clear(); textByParent.clear();
        entries.filter(entry => entry.canonical.length).forEach(entry => {
            const parent = entry.node.parentElement.closest('[data-eread-dialogue]')?.parentElement || entry.node.parentElement;
            if (!textByParent.has(parent)) textByParent.set(parent, []);
            textByParent.get(parent).push(entry.node);
        });
        paragraphObserver = new IntersectionObserver(records => {
            records.forEach(record => record.isIntersecting && record.intersectionRect.width > 0 && record.intersectionRect.height > 0 ?
                visibleTextParents.add(record.target) : visibleTextParents.delete(record.target));
            if (started && !pageAnimation && !pageTransition && !touch?.dragging) schedule();
        });
        textByParent.forEach((nodes, parent) => paragraphObserver.observe(parent));
    }
    async function buildMap(dialogueColor, rebuilding = false) {
        function textNodes() {
            const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
                acceptNode: function (node) { return node.parentElement.closest('script,style,noscript,template,#eread-overlays') ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT; }
            });
            const nodes = [];
            let node;
            while ((node = walker.nextNode())) nodes.push(node);
            return nodes;
        }
        let originals = textNodes();
        if (dialogueColor) {
            markDialogue(originals);
            dialogueMarked = true;
            originals = textNodes();
        }
        const domChars = [], domLocations = [], wanted = [], wantedLocations = [];
        let position = 0;
        originals.forEach((node, index) => {
            const entry = {node:node, original:node.data, base:position, canonical:[], display:[]};
            entries.push(entry); nodeEntries.set(node, entry);
            for (let offset = 0; offset < node.data.length; offset++) if (!whitespace(node.data[offset])) {
                domChars.push(node.data[offset]); domLocations.push([index, offset]);
            }
            position += node.data.length;
        });
        for (let index = 0; index < canonical.length; index++) if (!whitespace(canonical[index])) { wanted.push(canonical[index]); wantedLocations.push(index); }
        let a = 0, b = 0, missing = 0;
        let sliceStarted = performance.now();
        const pairs = [];
        while (a < wanted.length && b < domChars.length) {
            if (wanted[a] === domChars[b]) { pairs.push([a++, b++]); }
            else {
                // Malformed legacy markup may add a few glyphs. Resynchronise only at a
                // multi-character anchor; never silently align an unrelated document.
                let match = null;
                for (let gap = 1; gap <= 128 && !match; gap++) for (let left = 0; left <= gap; left++) {
                    const right = gap - left;
                    if (a + left + 8 > wanted.length || b + right + 8 > domChars.length) continue;
                    let same = true;
                    for (let k = 0; k < 8; k++) if (wanted[a + left + k] !== domChars[b + right + k]) { same = false; break; }
                    if (same) { match = [left, right]; break; }
                }
                if (!match) throw new Error('原书文字与阅读记录无法定位，请重新导入');
                missing += match[0] + match[1]; a += match[0]; b += match[1];
            }
            if (a % 8192 === 0 && performance.now() - sliceStarted >= 30) {
                await new Promise(resolve => setTimeout(resolve, 0));
                sliceStarted = performance.now();
            }
        }
        missing += wanted.length - a + domChars.length - b;
        if (missing > Math.max(4, wanted.length * .015)) throw new Error('原书文字与阅读记录不一致，未改动阅读位置');
        pairs.forEach(pair => {
            const location = domLocations[pair[1]];
            sourceMappings.push({source:wantedLocations[pair[0]], entry:location[0], offset:location[1]});
        });
        convertText(rebuilding);
    }
    let hasForwardMapping = false;
    function convertText(rebuilding = false) {
        const converted = bridge.conversionEnabled?.() === false ? null :
            JSON.parse(bridge.convert(entries.map(entry => entry.original).join('')));
        const forward = converted?.forward;
        const displayOffset = offset => forward ? forward[Math.max(0, Math.min(forward.length - 1, offset))] : offset;
        const display = entries.map(entry => converted ?
            converted.text.substring(displayOffset(entry.base), displayOffset(entry.base + entry.original.length)) : entry.original);
        const changed = entries.some((entry, index) => entry.node.data !== display[index]);
        if (started && !rebuilding && !changed && !forward && !hasForwardMapping) return;
        if (started && !rebuilding && changed) { finishPageAnimation(); keepPagedViewport(); }
        const anchor = started && !rebuilding && changed && (!continuousHost || continuousHost.isActive(frameChapter)) ? readingAnchor() : null;
        hasForwardMapping = !!forward;
        characters.length = 0; mapped.length = 0;
        entries.forEach((entry, index) => {
            entry.canonical.length = 0; entry.display.length = 0;
            if (entry.node.data !== display[index]) entry.node.data = display[index];
        });
        sourceMappings.forEach(point => {
            const entry = entries[point.entry];
            const start = displayOffset(entry.base + point.offset) - displayOffset(entry.base);
            const end = displayOffset(entry.base + point.offset + 1) - displayOffset(entry.base);
            characters.push(point.source); mapped.push({entry:point.entry, start:start, end:Math.max(start, end)});
            entry.canonical.push(point.source); entry.display.push(start);
        });
        pageViewports.clear(); rangeGeometry.clear();
        if (started && !rebuilding) {
            if (changed) {
                fitPageBoundary(); measureChapter();
                if (anchor) navigate(anchor, true);
            }
            report(true);
        }
    }
    async function init(options) {
        if (initialized) return;
        initialized = true;
        try {
            canonical = options.canonical; decorations = options.decorations; noteTargets = new Set(options.noteTargets || []);
            sourceNotes = options.notes || [];
            if (continuousHost) adaptPublicationViewportUnits();
            capturePublicationAppearance();
            // MOBI 6 encodes paragraph indentation/spacing as HTML attributes rather
            // than CSS. Translate those presentation attributes, retaining the DOM.
            const length = value => /^-?\d+(?:\.\d+)?(?:em|ex|pt|px|%|in|cm|mm)?$/i.test(value || '') ?
                (/^-?\d+(?:\.\d+)?$/.test(value) ? value + 'px' : value) : null;
            document.querySelectorAll('p[width],p[height],div[width],div[height]').forEach(node => {
                const indent = length(node.getAttribute('width')), gap = length(node.getAttribute('height'));
                if (indent && !node.style.textIndent) node.style.textIndent = indent;
                if (gap && !node.style.marginTop) node.style.marginTop = gap;
            });
            document.querySelectorAll('font[size]').forEach(node => {
                const size = Number(node.getAttribute('size'));
                if (Number.isInteger(size) && size >= 1 && size <= 7 && !node.style.fontSize)
                    node.style.fontSize = [.63, .82, 1, 1.13, 1.5, 2, 3][size - 1] + 'em';
            });
            markBodyParagraphs();
            document.head.appendChild(readerStyle);
            await buildMap(options.config.dialogueColor);
            // Let the browser track sparse paragraphs between sampling rows.
            // Only visible parents contribute text candidates on each report.
            observeMappedText();
            const nodes = Array.from(document.querySelectorAll('img,svg image'));
            images = nodes.map((node, index) => Object.assign({node:node}, options.images[index] || {offset:0, path:''}));
            for (const node of document.querySelectorAll('img,svg')) {
                if (node.ownerSVGElement) continue;
                const parent = (node.closest('picture') || node).parentElement;
                if (!parent || parent === document.body || parent.textContent.trim()) continue;
                const style = getComputedStyle(parent);
                const pageBreak = /^(page|always|column)$/.test(style.breakBefore) || /^(page|always|column)$/.test(style.breakAfter);
                if (parent.children.length === 1 && (pageBreak ||
                    style.display.includes('flex') && Number.parseFloat(style.height) >= viewBounds().height * .65))
                    parent.dataset.ereadImagePage = pageBreak ? 'break' : 'fit';
            }
            const resourceReady = function () {
                if (!started) return;
                resourceLayoutPending = true;
                schedule();
            };
            nodes.forEach(node => node.addEventListener('load', resourceReady));
            document.fonts.addEventListener('loadingdone', resourceReady);
            await configure(options.config, false);
            overlay = document.createElement('div'); overlay.id = 'eread-overlays'; document.documentElement.appendChild(overlay);
            await Promise.race([document.fonts.ready, new Promise(resolve => setTimeout(resolve, 1500))]);
            await Promise.all(nodes.map(node => node.complete || node.tagName !== 'IMG' ? Promise.resolve() : new Promise(resolve => {
                node.addEventListener('load', resolve, {once:true}); node.addEventListener('error', resolve, {once:true}); setTimeout(resolve, 1000);
            })));
            function finishStartup() {
                cancelAnimationFrame(startupFrame);
                clearTimeout(startupTimer);
                try {
                    applyImageCrop();
                    fitPageBoundary();
                    measureChapter();
                    if (options.initialNavigation) navigate(options.initialNavigation);
                    document.documentElement.removeAttribute('data-eread-loading');
                    started = true;
                    send('ready'); report(true);
                }
                catch (error) { fail(error); }
            }
            // Android can defer frames while the native reader is still hidden.
            const startupFrame = requestAnimationFrame(finishStartup);
            const startupTimer = setTimeout(finishStartup, 120);
        } catch (error) { fail(error); }
    }
    function restoreForeground() {
        clearTimeout(visibilityTimer);
        visibilityTimer = setTimeout(async function () {
            if (inBackground || document.hidden) return;
            const saved = backgroundViewport;
            try {
                const unchanged = saved && saved.width === innerWidth && saved.height === innerHeight && saved.config === JSON.stringify(config);
                if (unchanged && !foregroundNavigation) {
                    if (config.mode === 'SCROLL') scrollTo(saved.x, saved.y);
                    else moveToPage(saved.page);
                } else {
                    await configure(config, true, true);
                    if (inBackground || backgroundViewport !== saved) return;
                    if (foregroundNavigation || saved) navigate(foregroundNavigation || saved.anchor, true);
                }
                foregroundNavigation = null; backgroundViewport = null; visibilityRestoring = false; report(true);
            } catch (error) { fail(error); }
        }, 80);
    }
    function setForeground(visible) {
        if (!visible) {
            if (!inBackground) backgroundViewport = stableViewport;
            inBackground = true;
            clearTimeout(resizeTimer); clearTimeout(visibilityTimer);
        } else if (inBackground || visibilityRestoring) {
            inBackground = false;
            if (continuousHost) { backgroundViewport = null; visibilityRestoring = false; return; }
            visibilityRestoring = true; restoreForeground();
        }
    }
    document.addEventListener('visibilitychange', () => setForeground(!document.hidden));
    async function command(value) {
        if (!started) return;
        try {
            if (value.type === 'visibility') setForeground(value.visible);
            else if (value.type === 'navigate') {
                if (inBackground || visibilityRestoring) foregroundNavigation = value;
                else navigate(value);
            }
            else if (value.type === 'resume') {
                const generation = ++resumeGeneration;
                const options = value.options;
                sourceNotes = options.notes || [];
                decorations = options.decorations;
                await configure(options.config, options.preserveViewport);
                if (generation !== resumeGeneration) return;
                if (!options.preserveViewport) navigate(options.initialNavigation || {offset:0});
                requestAnimationFrame(function () {
                    if (generation === resumeGeneration) { send('ready'); report(true); }
                });
            }
            else if (value.type === 'move') step(value.direction);
            else if (value.type === 'autoScroll') setAutoScroll(value.speed);
            else if (value.type === 'page') { navigationAnchor = null; reflowAnchor = null; moveToPage(value.page); }
            else if (value.type === 'clearSelection') { getSelection().removeAllRanges(); alignPagedSelection(); }
            else if (value.type === 'closeImageViewer') closeImageViewer();
            else if (value.type === 'resetReflowAnchor') { navigationAnchor = null; reflowAnchor = null; }
            else if (value.type === 'configure') await configure(value.config, true);
            else if (value.type === 'convert') convertText();
            else if (value.type === 'decorate') { decorations = value.decorations; drawDecorations(); }
            else if (value.type === 'notes') { sourceNotes = value.notes; drawDecorations(); }
            else if (value.type === 'report') report(true);
            else if (value.type === 'hostViewport') report(true);
            else if (value.type === 'hostResize') await configure(config, true, true);
        } catch (error) { fail(error); }
    }
    document.addEventListener('selectionchange', selection);
    window.addEventListener('pagehide', function () {
        closeImageViewer();
        clearTimeout(pendingImageTap?.timer);
        setAutoScroll(0);
        if (paragraphObserver) paragraphObserver.disconnect();
        visibleTextParents.clear(); textByParent.clear();
    });
    window.addEventListener('scroll', function () {
        // WebView can scroll a hidden axis when focusing or revealing a replaced element.
        if (continuousHost && (scrollX || scrollY)) scrollTo(0, 0);
        if (pageAnimation || pageTransition || touch?.dragging) return;
        if (!continuousHost) keepPagedViewport();
        if (!automatic && touch) beginManual();
        schedule(); if (manual) endManual();
    }, {passive:true});
    document.addEventListener('wheel', function () {
        if (config.mode === 'SCROLL') { setAutoScroll(0); beginManual(); endManual(); }
    }, {passive:true});
    window.addEventListener('resize', function () {
        if (continuousHost) return;
        if (inBackground || document.hidden) return;
        if (visibilityRestoring) { restoreForeground(); return; }
        clearTimeout(resizeTimer); resizeTimer = setTimeout(function () { configure(config, true, true).catch(fail); }, 80);
    });
    document.addEventListener('touchstart', function (event) {
        if (!started) return;
        if (imageViewer) { updateImageViewer(sourceGesture(event)); return; }
        if (event.touches.length === 2 && touch?.image) {
            clearTimeout(imageSelectionTimer);
            if (touch.dragging) { releaseEdgeDrag(touch, true); touch.dragging = false; }
            touch.pinch = sourceGesture(event);
            return;
        }
        if (event.touches.length !== 1) return;
        finishPageAnimation();
        touch = {x:event.touches[0].clientX, y:event.touches[0].clientY, time:Date.now(), moved:false, image:event.target.closest('img,image,svg'),
            startAtStart: scrollY <= 1, startAtEnd: scrollY + innerHeight >= document.documentElement.scrollHeight - 1};
        touch.selecting = !getSelection().isCollapsed;
        clearTimeout(imageSelectionTimer);
        if (touch.image) imageSelectionTimer = setTimeout(function () {
            const image = images.find(image => image.node === touch.image || touch.image.contains(image.node));
            if (image && touch && !touch.moved) { touch.long = true; suppressClickUntil = Date.now() + 1000; send('selection', Object.assign({start:image.offset, end:image.offset, image:image.path, page:pageIndex()}, bounds(imageBounds(image)))); }
        }, 500);
    }, {passive:true});
    document.addEventListener('touchmove', function (event) {
        if (imageViewer) { event.preventDefault(); updateImageViewer(sourceGesture(event)); return; }
        if (!touch) return;
        const point = event.touches[0];
        if (touch.pinch) {
            event.preventDefault();
            const moved = sourceGesture(event);
            if (moved?.count === 2 && moved.distance > touch.pinch.distance * 1.05) {
                openImageViewer(imageAt(touch.image), touch.pinch);
                updateImageViewer(moved);
            }
            return;
        }
        if (event.touches.length !== 1) {
            const previous = touch; touch = null; if (previous.dragging) releaseEdgeDrag(previous, true); return;
        }
        if (Math.hypot(point.clientX - touch.x, point.clientY - touch.y) > 10) { touch.moved = true; clearTimeout(imageSelectionTimer); beginManual(); }
        if (edgeDrag(point)) { event.preventDefault(); return; }
        if (config.mode !== 'SCROLL' && getSelection().isCollapsed) event.preventDefault();
    }, {passive:false});
    document.addEventListener('touchend', function (event) {
        if (imageViewer) { updateImageViewer(sourceGesture(event)); return; }
        if (!touch) return;
        const previous = touch; touch = null; clearTimeout(imageSelectionTimer);
        if (previous.pinch) { suppressClickUntil = Date.now() + 300; if (manual) endManual(); return; }
        if (!getSelection().isCollapsed) selection();
        if (previous.dragging) { releaseEdgeDrag(previous, false); return; }
        if (previous.moved && !previous.selecting && Date.now() - previous.time < 500 && config.mode !== 'SCROLL' && getSelection().isCollapsed) {
            const point = event.changedTouches[0], delta = config.mode === 'PAGED' ? point.clientX - previous.x : point.clientY - previous.y;
            if (Math.abs(delta) > 24) step(delta < 0 ? 1 : -1, true);
        } else if (previous.moved && config.mode === 'SCROLL' && !continuousHost) {
            const delta = event.changedTouches[0].clientY - previous.y;
            if (previous.startAtStart && scrollY <= 1 && delta > 70) send('chapterStep', {direction:-1});
            else if (previous.startAtEnd && scrollY + innerHeight >= document.documentElement.scrollHeight - 1 && delta < -70) send('chapterStep', {direction:1});
        }
        if (manual) endManual();
    }, {passive:true});
    document.addEventListener('touchcancel', function () {
        if (imageViewer) imageViewer.point = null;
        const previous = touch; touch = null;
        if (previous?.dragging) releaseEdgeDrag(previous, true);
        clearTimeout(imageSelectionTimer);
        if (manual) endManual();
    }, {passive:true});
    document.addEventListener('contextmenu', function (event) { if (event.target.closest('img,svg')) event.preventDefault(); });
    function readerClick(event) {
        const link = event.target.closest('a[href]');
        if (link) {
            const target = link.getAttribute('href'), id = target && target.split('#')[1];
            const note = id && document.getElementById(decodeURIComponent(id));
            const at = caret(event.clientX, event.clientY, false) || 0;
            const filepos = id && /^eread-filepos-(\d+)$/.exec(id);
            const noteTarget = [target, id && '#' + id, id, filepos && 'filepos:' + Number(filepos[1])].find(value => noteTargets.has(value));
            if (noteTarget || /noteref|doc-noteref/.test((link.getAttribute('epub:type') || '') + ' ' + (link.getAttribute('role') || '')))
                send('footnote', Object.assign({target:noteTarget || target, content:note ? note.textContent : '', label:link.textContent, offset:at}, bounds(link.getBoundingClientRect())));
            else if (note) {
                const walker = document.createTreeWalker(note, NodeFilter.SHOW_TEXT), text = walker.nextNode();
                const offset = text ? canonicalPoint(text, 0, false) : null;
                if (offset !== null) navigate({offset:offset});
            }
            return;
        }
        const noteHit = sourceNotes.map(note => ({note:note, rect:rectsFor(note.start, note.end).find(rect =>
            event.clientX >= rect.left && event.clientX <= rect.right && event.clientY >= rect.top && event.clientY <= rect.bottom)})).find(hit => hit.rect);
        if (noteHit) {
            send('footnote', Object.assign({offset:noteHit.note.start, label:noteHit.note.label, content:noteHit.note.content}, bounds(noteHit.rect)));
            return;
        }
        const hits = decorationRects().filter(({rect}) => event.clientX >= rect.left && event.clientX <= rect.right && event.clientY >= rect.top && event.clientY <= rect.bottom);
        if (hits.length) send('annotation', Object.assign({ids:Array.from(new Set(hits.map(hit => hit.item.id)))}, bounds(hits[0].rect)));
        else send('tap', {x:event.clientX / innerWidth, y:event.clientY / innerHeight});
    }
    document.addEventListener('click', function (event) {
        if (!started) return;
        event.preventDefault();
        if (imageViewer || Date.now() < suppressClickUntil || !getSelection().isCollapsed) return;
        const image = imageAt(event.target);
        if (!image) { readerClick(event); return; }
        if (pendingImageTap?.image === image) { openImageViewer(image); return; }
        clearTimeout(pendingImageTap?.timer);
        pendingImageTap = {image, timer:setTimeout(() => { pendingImageTap = null; readerClick(event); }, 260)};
    });
    window.ERead = {init:init, command:command};
    if (continuousHost) new ResizeObserver(measureChapter).observe(document.body);
})();
