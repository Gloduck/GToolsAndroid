import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';
import {test} from 'node:test';

function strings(folder) {
    const directory = new URL('../res/' + folder + '/', import.meta.url);
    const values = new Map();
    for (const file of readdirSync(directory).filter(file => file.endsWith('.xml'))) {
        const source = readFileSync(new URL(file, directory), 'utf8');
        for (const [, key, value] of source.matchAll(/<string name="([^"]+)">([\s\S]*?)<\/string>/g)) {
            assert.ok(!values.has(key), '重复资源 ' + key);
            assert.ok(value.trim(), '空文案 ' + key);
            values.set(key, value);
        }
    }
    return values;
}

test('中英文资源成对，格式化参数可以换序但类型一致', () => {
    const en = strings('values');
    const zh = strings('values-zh');
    const parameters = value => (value.match(/%\d+\$[a-z]/gi) || []).sort();
    assert.deepEqual([...en.keys()].sort(), [...zh.keys()].sort());
    assert.equal(en.get('app_language'), 'App language');
    assert.equal(zh.get('app_language'), '应用语言');
    for (const [key, text] of en) assert.deepEqual(parameters(text), parameters(zh.get(key)), key);
});
