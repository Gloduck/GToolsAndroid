// 只读 AI 操作栏，编辑文件和流式输出不再触发整页检查。
function installTasks(call, root) {
    const actions = root.querySelector('.ai-header-actions');
    if (!actions) return;
    let previous = false;
    const publish = busy => {
        if (busy === previous) return;
        previous = busy;
        call('ai.busy', {busy}).catch(() => {});
    };
    const refresh = () => {
        const stop = actions.querySelector('.codicon-debug-stop')?.closest('button');
        publish(!!stop && !stop.disabled);
    };
    const observer = new MutationObserver(refresh);
    observer.observe(actions, {childList: true, subtree: true, attributes: true, attributeFilter: ['disabled']});
    refresh();
    window.addEventListener('pagehide', () => {
        observer.disconnect();
        publish(false);
    }, {once: true});
}
