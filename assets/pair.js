// 原生按钮只发起一次连接。网页仍负责校验协议、管理心跳和执行命令审批。
function installPairing(call) {
    let current = null;
    const dialog = () => document.querySelector('.local-executor-dialog');
    const has = (button, status) => button.classList.contains('local-status-' + status);
    const address = panel => panel?.querySelector('.workspace-card strong')?.textContent?.trim();

    function report(url, status) {
        call('pair', {url, status}).catch(() => {});
    }

    function release(session, status) {
        if (current !== session) return;
        current = null;
        clearTimeout(session.timeout);
        session.observer?.disconnect();
        if (status === 'disconnected') close(session.panel);
        report(session.url, status);
    }

    function close(panel) {
        if (panel && dialog() === panel) panel.querySelector('.editor-dialog-header > button:only-of-type')?.click();
    }

    async function disconnect(session) {
        if (current !== session || session.stopping) return;
        session.stopping = true;
        const opened = !dialog();
        if (opened) session.button.click();
        await Promise.resolve();
        const panel = dialog();
        try {
            if (current !== session) return;
            // 不能仅凭状态颜色断开，须确认仍是这次由 APK 建立的连接。
            if (address(panel) !== session.url) return release(session, 'occupied');
            // 当前已连接面板只有一个直接子按钮。改版后若出现多个按钮，不按顺序猜测。
            const button = panel.querySelector('.local-executor-content > button:only-of-type');
            if (!button) return release(session, 'failed');
            button.click();
            await Promise.resolve();
            release(session, has(session.button, 'disconnected') ? 'disconnected' : 'failed');
        } finally {
            if (opened) close(panel);
        }
    }

    function connected(session) {
        const target = address(dialog());
        if (target && target !== session.url) return release(session, 'occupied');
        session.connected = true;
        clearTimeout(session.timeout);
        if (session.cancelled) return disconnect(session);
        close(session.panel);
        session.panel = null;
        report(session.url, 'connected');
    }

    function observe(session) {
        const {button} = session;
        function check() {
            if (current !== session) return;
            if (session.connected) {
                // 心跳暂时不可达时仍保留连接。用户断开后只释放，不尝试重连。
                if (has(button, 'disconnected')) release(session, 'disconnected');
                return;
            }
            if (has(button, 'connecting')) {
                session.connecting = true;
            } else if (has(button, 'connected')) {
                connected(session);
            } else if (session.connecting || session.panel?.querySelector('.local-warning')) {
                release(session, session.cancelled ? 'disconnected' : 'failed');
            }
        }
        session.observer = new MutationObserver(check);
        session.observer.observe(button, {attributes: true, attributeFilter: ['class']});
        // 网页的连接请求超时为 12 秒，额外留出界面更新的时间。
        session.timeout = setTimeout(() => release(session, 'failed'), 15000);
        // 提交后等待 Vue 移除上一次连接的错误提示，再读取当前状态。
        Promise.resolve().then(check);
    }

    function updateDraft(input, value) {
        input.value = value;
        input.dispatchEvent(new Event('input', {bubbles: true}));
    }

    async function pair(url, token) {
        if (current?.url === url) return;
        const button = document.querySelector('.code-editor-view .local-status-button');
        if (!button || typeof token !== 'string' || !/^[A-Za-z0-9_-]+$/.test(token)) return report(url, 'failed');
        if (current || dialog() || !has(button, 'disconnected')) return report(url, 'occupied');
        const session = {url, button};
        current = session;
        try {
            button.click();
            await Promise.resolve();
            session.panel = dialog();
            const input = session.panel?.querySelector('form textarea:not([readonly])');
            if (!input?.form?.requestSubmit) return release(session, 'failed');
            // 只操作临时连接草稿。启动命令区域的端口、令牌字段会写入网页设置。
            const draft = JSON.stringify({url, token});
            try {
                updateDraft(input, draft);
                await Promise.resolve();
                if (session.cancelled) return release(session, 'disconnected');
                if (dialog() !== session.panel || input.value !== draft || !has(button, 'disconnected')) {
                    return release(session, 'occupied');
                }
                input.form.requestSubmit();
            } finally {
                // 提交处理器同步取走草稿，不等网络返回就去除临时凭据。
                if (input.value === draft) updateDraft(input, '');
            }
            observe(session);
        } catch {
            release(session, 'failed');
        }
    }

    window.addEventListener('gtools-pair', event => {
        event.stopImmediatePropagation();
        const {url, token} = event.detail || {};
        if (typeof url === 'string' && /^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(url)
                && Number(url.split(':').pop()) <= 65535) pair(url, token);
    });
    window.addEventListener('gtools-unpair', event => {
        if (!current || current.url !== event.detail?.url) return;
        current.cancelled = true;
        if (current.connected) disconnect(current);
    });
}
