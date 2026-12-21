// 只适配编辑器的预览共享流程，不向网页提供整机录屏。
function installCapture(call, messages) {
    // 由页面通过 CropTarget 传入实际预览，布局、类名和同页其他 iframe 不参与定位。
    const isPreview = frame => frame?.ownerDocument === document && frame.isConnected && frame.matches('iframe[sandbox]');
    const targets = new WeakMap();
    const sessions = new WeakMap();
    const markerOffset = 9;
    const denied = () => new DOMException(messages.bridge_preview_required, 'NotAllowedError');
    const unreadable = reason => new DOMException(reason, 'NotReadableError');
    const media = navigator.mediaDevices || {};
    if (!navigator.mediaDevices) Object.defineProperty(navigator, 'mediaDevices', {value: media});

    class PreviewTarget {
        static async fromElement(element) {
            if (!isPreview(element)) throw denied();
            const target = new PreviewTarget();
            targets.set(target, element);
            return target;
        }
    }

    function measure(frame) {
        if (!isPreview(frame)) throw denied();
        if (document.hidden) throw unreadable(messages.preview_changing_window);
        const bounds = frame.getBoundingClientRect();
        const {left, top, right, bottom, width, height} = bounds;
        const viewport = window.visualViewport;
        const x = viewport.offsetLeft, y = viewport.offsetTop;
        if (width < 2 || height < 2 || left < x || top < y ||
                right > x + viewport.width + 0.5 || bottom > y + viewport.height + 0.5) {
            throw unreadable(messages.bridge_preview_incomplete + ' ' + width + ' × ' + height);
        }
        if (left < markerOffset + 1 || x) throw unreadable(messages.bridge_marker_area_missing);
        // WebView 的 CSS 视口可能比实际窗口多几像素。按渲染比例向内取整，避免截到相邻内容。
        const scale = window.devicePixelRatio * viewport.scale;
        const pixels = {
            markerLeft: Math.floor((left - markerOffset) * scale),
            left: Math.ceil(left * scale),
            top: Math.ceil((top - y) * scale),
            right: Math.floor(Math.min(viewport.width, right) * scale),
            bottom: Math.floor(Math.min(viewport.height, bottom - y) * scale),
        };
        return {bounds, pixels};
    }

    function checkFrame(session, request, expected) {
        if (session.request !== request || session.stopped) throw denied();
        const {frame} = session;
        const {bounds, pixels} = measure(frame);
        if (Object.keys(expected).some(key => expected[key] !== pixels[key])) {
            throw unreadable(messages.bridge_preview_moved);
        }
        const {left, top, right, bottom} = bounds;
        for (const px of [left + 1, (left + right) / 2, right - 1]) {
            for (const py of [top + 1, (top + bottom) / 2, bottom - 1]) {
                if (document.elementFromPoint(px, py) !== frame) throw unreadable(messages.bridge_preview_covered);
            }
        }
    }

    function revealPreview(session, request) {
        const {frame, token} = session;
        // 在预览左边缘外放置每帧独立的色标。原生端核对并裁掉色标，
        // 防止系统合成器尚未切换到预览时返回上一帧的聊天或编辑内容。
        const marker = document.createElement('div');
        const color = crypto.getRandomValues(new Uint32Array(1))[0] & 0xffffff;
        const {left, top, bottom} = frame.getBoundingClientRect();
        const center = (top + bottom) / 2;
        marker.style.cssText = 'position:fixed;left:' + (left - markerOffset) + 'px;top:' + (center - 2) +
            'px;width:8px;height:4px;z-index:2147483647;' +
            'visibility:visible!important;forced-color-adjust:none;background:#' + color.toString(16).padStart(6, '0');
        document.body.append(marker);
        const pane = frame.closest('.preview-pane');
        pane?.setAttribute('data-gtools-capturing', '');
        frame.setAttribute('data-gtools-preview', '');
        request.restore = read => {
            marker.remove();
            frame.removeAttribute('data-gtools-preview');
            pane?.removeAttribute('data-gtools-capturing');
            request.restore = null;
            return call('preview.release', {token, read});
        };
        return color;
    }

    async function readFrame(session, request) {
        const {frame, token} = session;
        // 同一个 WebView 换窗口时会短暂隐藏。等待仍受网页本次截图的超时和取消控制。
        if (document.hidden) {
            await new Promise(resolve => {
                const resume = () => {
                    document.removeEventListener('visibilitychange', resume);
                    request.restore = null;
                    resolve();
                };
                request.restore = resume;
                document.addEventListener('visibilitychange', resume);
            });
            if (session.request !== request || session.stopped) throw denied();
        }
        const {pixels} = measure(frame);
        // 原生窗口先保留当前画面，确认显示后再让底下的 iframe 参与绘制。
        // 等待窗口就绪期间也能取消，迟到的 hold 回调不能再释放下一次请求。
        request.restore = () => call('preview.release', {token});
        try {
            await call('preview.hold', {token, ...pixels});
        } finally {
            request.restore = null;
        }
        if (session.request !== request || session.stopped) throw denied();
        const color = revealPreview(session, request);
        let data, read = false;
        try {
            // 原生端会等 WebView 提交画面并校验色标，换窗口时不再额外等两次动画回调。
            checkFrame(session, request, pixels);
            await call('preview.frame', {token, color});
            checkFrame(session, request, pixels);
            read = true;
        } finally {
            // 拷贝后先恢复页面，再让原生端编码，等待图片时不露出预览和色标。
            data = await request.restore?.(read);
        }
        if (session.request !== request || session.stopped) throw denied();
        const image = new Image();
        image.src = 'data:image/png;base64,' + data;
        await image.decode();
        if (session.stopped) throw denied();
        return image;
    }

    // 只为本 APK 创建的轨道按需产帧，避免后台定时截图。其余视频沿用原生回调。
    const prototype = HTMLVideoElement.prototype;
    const requestFrame = prototype.requestVideoFrameCallback;
    const cancelFrame = prototype.cancelVideoFrameCallback;
    prototype.requestVideoFrameCallback = function (callback) {
        const track = this.srcObject?.getVideoTracks?.()[0];
        const session = sessions.get(track);
        if (!session) return requestFrame.call(this, callback);
        if (session.request) throw new DOMException(messages.bridge_capture_in_progress, 'InvalidStateError');
        const request = {};
        session.request = request;
        // 预览工具在静态视频超时后会读上一帧。新帧未到时必须阻止该回退。
        Object.defineProperty(this, 'readyState', {configurable: true, value: 0});
        // 系统刚完成窗口切换时，合成器可能尚未提交新帧。重新取帧仍须通过全部校验。
        readFrame(session, request).catch(error => {
            if (error.name !== 'NotReadableError' || session.request !== request || session.stopped) throw error;
            return readFrame(session, request);
        }).then(image => {
            if (request !== session.request) return;
            const canvas = session.canvas;
            canvas.width = image.naturalWidth;
            canvas.height = image.naturalHeight;
            request.id = requestFrame.call(this, (now, metadata) => {
                if (request !== session.request) return;
                session.request = null;
                delete this.readyState;
                callback(now, metadata);
            });
            canvas.getContext('2d').drawImage(image, 0, 0);
            track.requestFrame();
        }).catch(error => {
            if (request !== session.request || session.stopped) return;
            if (isPreview(session.frame) && error.name !== 'AbortError') {
                // 单次取帧失败不代表用户停止了共享。保留 readyState=0，直到网页取消本次等待，
                // 防止其静态画面回退逻辑把上次截图当成本次结果。
                console.warn(messages.bridge_preview_failed + ': ' + error.message);
                return;
            }
            session.request = null;
            delete this.readyState;
            track.stop();
            track.dispatchEvent(new Event('ended'));
        });
        return -1;
    };
    prototype.cancelVideoFrameCallback = function (id) {
        const session = sessions.get(this.srcObject?.getVideoTracks?.()[0]);
        if (id !== -1 || !session) return cancelFrame.call(this, id);
        if (session.request?.id != null) cancelFrame.call(this, session.request.id);
        session.request?.restore?.();
        session.request = null;
        delete this.readyState;
    };

    Object.defineProperty(window, 'CropTarget', {value: PreviewTarget, configurable: true});
    media.getDisplayMedia = async options => {
        if (!navigator.userActivation.isActive || !options?.preferCurrentTab || document.hidden) throw denied();
        const canvas = document.createElement('canvas');
        const stream = canvas.captureStream(0);
        const track = stream.getVideoTracks()[0];
        const token = await call('preview.start');
        const style = document.createElement('style');
        // 页面先检查预览视口，再请求视频帧。共享期间保留窄屏编辑区的尺寸，
        // 切到 AI 面板时让它隐形，只有取帧时才临时显示已授权的 iframe。
        style.textContent = `
        iframe[data-gtools-preview] { visibility: visible !important; }
        /* 透明拖动条伸入预览左侧，取帧时让边缘的遮挡检测命中实际内容。 */
        .preview-pane[data-gtools-capturing] > .preview-pane-resizer { pointer-events: none; }
        @media(max-width: 760px) {
            .code-editor-view:not(.side-panel-hidden) .editor-shell {
                display: grid !important; visibility: hidden;
            }
            /* Monaco 的缩略图会自行恢复可见性，避免它叠到聊天面板。 */
            .code-editor-view:not(.side-panel-hidden) .editor-shell :not(iframe[data-gtools-preview]) {
                visibility: hidden !important;
            }
        }`;
        const session = {token, canvas};
        sessions.set(track, session);
        const stop = track.stop.bind(track);
        track.stop = () => {
            if (session.stopped) return;
            session.stopped = true;
            session.request?.restore?.();
            style.remove();
            stop();
            window.removeEventListener('pagehide', track.stop);
            call('preview.stop', {token}).catch(() => {});
        };
        window.addEventListener('pagehide', track.stop);
        const settings = track.getSettings.bind(track);
        track.getSettings = () => ({...settings(), displaySurface: 'browser'});
        track.applyConstraints = async () => {}; // 零帧率轨道只响应显式截图请求。
        track.cropTo = async target => {
            const frame = targets.get(target);
            if (!isPreview(frame) || session.stopped || session.frame) throw denied();
            session.frame = frame;
            document.head.append(style);
            // 解锁 video.play()，真正截图时始终等待新帧。
            canvas.getContext('2d').fillRect(0, 0, canvas.width, canvas.height);
            track.requestFrame();
        };
        return stream;
    };
}
