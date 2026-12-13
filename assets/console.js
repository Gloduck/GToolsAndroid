// console.* 由 WebChromeClient 接收。这里只补充未捕获的脚本异常和 Promise 拒绝。
function installConsole(call) {
    function reasonText(reason) {
        if (reason == null || typeof reason !== 'object') return String(reason);
        if (typeof reason.stack === 'string' && typeof reason.message === 'string') {
            return reason.name ? reason.name + ': ' + reason.message : reason.message;
        }
        try {
            return JSON.stringify(reason, null, 2) ?? String(reason);
        } catch {
            // 循环引用等无法转成 JSON 的拒绝原因仍保留可读文本。
            return String(reason.message ?? reason);
        }
    }

    function report(event, rejected) {
        try {
            const error = rejected ? event.reason : event.error;
            const stack = typeof error?.stack === 'string' ? error.stack : '';
            const args = {
                rejected, message: rejected ? reasonText(error) : event.message,
                source: event.filename || '', line: event.lineno || 0, column: event.colno || 0, stack,
            };
            // PromiseRejectionEvent 不提供文件位置，从堆栈提取首个带行列的 URL。
            if (!args.source || !args.line) {
                const frame = stack.match(/^\s*at\s+.*?((?:https?:\/\/|blob:|file:|webpack:)\S+):(\d+):(\d+)/m);
                if (frame) {
                    args.source ||= frame[1];
                    args.line ||= Number(frame[2]);
                    args.column ||= Number(frame[3]);
                }
            }
            call('exception', args).catch(() => {});
        } catch {
            // 异常对象可能含有抛错的 getter，调试工具不能改变网页的错误处理。
        }
    }

    globalThis.addEventListener('error', event => {
        if (typeof event.message === 'string') report(event, false);
    });
    globalThis.addEventListener('unhandledrejection', event => report(event, true));
}
