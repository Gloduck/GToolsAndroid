// WebChromeClient 的控制台消息只有来源和行号，错误详情由页面补充堆栈。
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

    function report(args, trace) {
        // Promise 拒绝和控制台调用没有文件位置，按调用栈中的首个 URL 定位。
        if (!args.source || !args.line) {
            const frame = trace.match(/^\s*at\s+.*?((?:https?:\/\/|blob:|file:|webpack:)\S+):(\d+):(\d+)/m);
            if (frame) {
                args.source ||= frame[1];
                args.line ||= Number(frame[2]);
                args.column ||= Number(frame[3]);
            }
        }
        call('exception', args).catch(() => {});
    }

    function exception(event, rejected) {
        try {
            const error = rejected ? event.reason : event.error;
            const stack = typeof error?.stack === 'string' ? error.stack : '';
            report({
                rejected, message: rejected ? reasonText(error) : event.message,
                source: event.filename || '', line: event.lineno || 0, column: event.colno || 0, stack,
            }, stack);
        } catch {
            // 异常对象可能含有抛错的 getter，调试工具不能改变网页的错误处理。
        }
    }

    globalThis.addEventListener('error', event => {
        if (typeof event.message === 'string') exception(event, false);
    });
    globalThis.addEventListener('unhandledrejection', event => exception(event, true));

    const original = globalThis.console?.error;
    if (typeof original !== 'function') return;
    function consoleError(...values) {
        const result = Reflect.apply(original, this, values);
        try {
            // 文本由 WebChromeClient 按原生格式提供，不遍历或序列化控制台参数。
            let trace;
            if (Error.captureStackTrace) {
                const caller = {name: 'console.error'};
                Error.captureStackTrace(caller, consoleError);
                trace = caller.stack;
            } else {
                trace = new Error('console.error').stack?.replace(/\n\s*at [^\n]+/, '');
            }
            const stacks = [];
            for (const value of values) {
                const error = Error.isError ? Error.isError(value) : value instanceof Error;
                if (!error && !(typeof DOMException === 'function' && value instanceof DOMException)) continue;
                const stack = value.stack;
                if (typeof stack === 'string' && stack) stacks.push(stack);
            }
            // 错误可能早在别处创建。保留每个原始堆栈，来源位置仍指向打印语句。
            if (trace) stacks.push(trace);
            report({console: true, source: '', line: 0, column: 0, stack: stacks.join('\n\n')}, trace || '');
        } catch {
            // 页面改写了堆栈处理或原生桥不可用时，原控制台仍已收到完整参数。
        }
        return result;
    }
    globalThis.console.error = consoleError;
}
