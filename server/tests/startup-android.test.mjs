import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import { androidLibrary, isBundledAndroidHost, localTransfer } from '../src/startup-android.js';
import { createHmac, randomBytes } from 'node:crypto';

test('Android readiness signs only local, well-formed challenges for this launch', async () => {
    const secret = randomBytes(32).toString('hex');
    process.env.SILLYDROID_LAUNCH_ID = secret;
    const { readinessHeaders } = await import('../src/startup-android.js?fixture');
    assert.equal(process.env.SILLYDROID_LAUNCH_ID, undefined);
    const probe = (remoteAddress, challenge) => {
        const headers = {};
        readinessHeaders({ socket: { remoteAddress }, get: () => challenge }, {
            set(key, value) {
                if (typeof key === 'string') headers[key] = value;
                else Object.assign(headers, key);
            },
        }, () => {});
        assert.equal(headers['X-SillyDroid-Variant'], 'r6');
        return headers['X-SillyDroid-Launch'];
    };
    const challenge = randomBytes(32).toString('hex');
    assert.equal(probe('127.0.0.1', challenge), createHmac('sha256', secret).update(challenge).digest('hex'));
    assert.equal(probe('192.0.2.1', challenge), undefined);
    assert.equal(probe('127.0.0.1', 'wrong'), undefined);
});

test('only direct local requests allowing identity encoding skip compression', () => {
    process.env.SILLYTAVERN_STARTUP_PACK = '1';
    const request = { headers: {}, socket: { remoteAddress: '::1' }, acceptsEncodings: () => 'identity' };
    assert.equal(localTransfer(request), true);
    assert.equal(localTransfer({ ...request, headers: { 'x-forwarded-for': '192.0.2.1' } }), false);
    assert.equal(localTransfer({ ...request, socket: { remoteAddress: '192.0.2.1' } }), false);
    assert.equal(localTransfer({ ...request, acceptsEncodings: () => false }), false);
});

test('only the unchanged global Android extension uses the partial catalog', t => {
    const dir = fs.mkdtempSync(path.resolve('tests/android-host-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const folder = 'sillydroid-android-host';
    const local = path.join(dir, 'local');
    const host = path.join(dir, folder);
    fs.cpSync(path.resolve('../android-tavern/extensions', folder), host, { recursive: true });
    assert.equal(isBundledAndroidHost(dir, local), true);
    fs.appendFileSync(path.join(host, 'index.js'), ' ');
    assert.equal(isBundledAndroidHost(dir, local), false);
    fs.copyFileSync(path.resolve('../android-tavern/extensions', folder, 'index.js'), path.join(host, 'index.js'));
    fs.mkdirSync(path.join(local, folder), { recursive: true });
    assert.equal(isBundledAndroidHost(dir, local), false);
});

test('a stale or missing precompiled library returns to the normal compiler', t => {
    process.env.SILLYTAVERN_STARTUP_PACK = '1';
    const lib = path.resolve('dist/startup-pack/lib.js');
    assert.equal(androidLibrary(), lib);
    const read = fs.readFileSync;
    t.mock.method(fs, 'readFileSync', (file, ...args) => file === lib ? Buffer.from('invalid') : read(file, ...args));
    assert.equal(androidLibrary(), null);
    fs.readFileSync.mock.mockImplementation((file, ...args) => {
        if (file === lib) throw new Error('Missing file');
        return read(file, ...args);
    });
    assert.equal(androidLibrary(), null);
});
