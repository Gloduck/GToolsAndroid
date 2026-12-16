import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {test} from 'node:test';

// 在宿主机复用网页版的 Playwright，运行 node --test tests/preview-layout.browser.mjs。
const frontend = new URL('../../GTools/frontend/', import.meta.url);
const {chromium} = createRequire(new URL('test/package.json', frontend))('playwright');

test('预览和工具栏在窄屏分栏、侧栏拉宽及旋转后仍完整可见', async t => {
    const browser = await chromium.launch({executablePath: process.env.CHROMIUM_PATH});
    t.after(() => browser.close());
    const page = await browser.newPage();
    const view = readFileSync(new URL('src/views/CodeEditorView.vue', frontend), 'utf8');
    const css = readFileSync(new URL('../assets/landscape.css', import.meta.url), 'utf8');
    // 使用真实编辑器样式，让长文件名和状态栏产生足以撑开网格的内容宽度。
    await page.setContent(`
        <style>body { margin: 0; } * { box-sizing: border-box; }
            ${view.match(/<style>([\s\S]*?)<\/style>/)[1]}
            ${css}
        </style>
        <div class="code-editor-view app-shell">
            <nav class="activity-bar"></nav><aside class="side-panel"></aside>
            <main class="editor-shell">
                <div class="command-bar"></div><div class="tabs"></div>
                <section class="editor-stage preview-open">
                    <aside class="preview-pane">
                        <header class="preview-header">
                            <span>Markdown 预览 · ${'project-name-'.repeat(10)}.md</span>
                            <div class="preview-header-actions">${'<button class="icon-button"></button>'.repeat(5)}</div>
                        </header>
                        <div class="preview-viewport-host"><iframe class="preview-frame" sandbox></iframe></div>
                    </aside>
                </section>
                <footer class="status-bar"><span>${'status'.repeat(30)}</span></footer>
            </main>
        </div>`);

    const layouts = [
        [761, 410, 300], [761, 410, 640], [760, 410, 300],
        [390, 810, 300], [851, 390, 640], [1422, 836, 640],
    ];
    for (const [width, height, sidebar] of layouts) {
        await page.setViewportSize({width, height});
        await page.locator('.app-shell').evaluate((root, size) => {
            root.style.setProperty('--side-panel-width', size + 'px');
            root.classList.toggle('side-panel-hidden', innerWidth <= 760);
        }, sidebar);
        const pane = await page.locator('.preview-pane').boundingBox();
        const label = `${width}×${height}，侧栏 ${sidebar}px`;
        assert.ok(pane && pane.x >= 0 && pane.x + pane.width <= width, `${label}，预览面板越界`);
        for (const selector of ['.preview-frame', '.preview-header-actions']) {
            const box = await page.locator(selector).boundingBox();
            assert.ok(box && box.width > 0 && box.height > 0, `${label}，${selector} 不可见`);
            assert.ok(box.x >= pane.x && box.x + box.width <= pane.x + pane.width &&
                box.y >= pane.y && box.y + box.height <= pane.y + pane.height, `${label}，${selector} 越界`);
        }
    }
});
