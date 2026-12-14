import fs from 'node:fs';
import path from 'node:path';
import { createHash, createHmac } from 'node:crypto';
import { serverDirectory } from './server-directory.js';

const pack = path.join(serverDirectory, 'dist', 'startup-pack');
const folder = 'sillydroid-android-host';
export const digest = data => createHash('sha256').update(data).digest('hex');
const launchId = process.env.SILLYDROID_LAUNCH_ID;
delete process.env.SILLYDROID_LAUNCH_ID;
const loopback = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1']);

// A restarted coordinator cannot always access /proc/net on Android. Keep the
// launch identity outside the server tree, bound to this PID and its start tick.
if (/^[0-9a-f]{64}$/.test(launchId) && process.env.BOOTSTRAP_ROOT) {
    try {
        const stat = fs.readFileSync('/proc/self/stat', 'utf8');
        const start = stat.slice(stat.lastIndexOf(')') + 2).split(' ')[19];
        const identity = `node:${process.pid}:${start}`;
        const proof = createHmac('sha256', launchId).update(identity).digest('hex');
        fs.writeFileSync(path.join(process.env.BOOTSTRAP_ROOT, 'node-instance'), `${identity}:${proof}`, { mode: 0o600 });
    } catch {
        // The host can still use its managed process handle or the socket owner.
    }
}

export function localTransfer(req) {
    return process.env.SILLYTAVERN_STARTUP_PACK === '1' && loopback.has(req.socket?.remoteAddress)
        && !req.headers.forwarded && !req.headers['x-forwarded-for'] && req.acceptsEncodings('identity') === 'identity';
}

export function readinessHeaders(req, res, next) {
    res.set({ 'X-SillyDroid-Variant': 'r6', 'Cache-Control': 'no-store' });
    const challenge = req.get('X-SillyDroid-Challenge');
    if (loopback.has(req.socket.remoteAddress) && /^[0-9a-f]{64}$/.test(launchId) && /^[0-9a-f]{64}$/.test(challenge)) {
        res.set('X-SillyDroid-Launch', createHmac('sha256', launchId).update(challenge).digest('hex'));
    }
    next();
}

function metadata() {
    return JSON.parse(fs.readFileSync(path.join(pack, 'android.json'), 'utf8'));
}

export function isBundledAndroidHost(globalDirectory, localDirectory) {
    try {
        if (fs.existsSync(path.join(localDirectory, folder))) return false;
        const { host } = metadata();
        return ['manifest.json', 'index.js'].every(name => {
            const file = path.join(globalDirectory, folder, name);
            const stat = fs.lstatSync(file);
            return stat.isFile() && stat.size <= 512 * 1024 && digest(fs.readFileSync(file)) === host[name];
        });
    } catch {
        return false;
    }
}

export function androidLibrary() {
    if (process.env.SILLYTAVERN_STARTUP_PACK !== '1') return null;
    try {
        const { entry, library, lock } = metadata();
        const filename = path.join(pack, 'lib.js');
        if (digest(fs.readFileSync(path.join(serverDirectory, 'public/lib.js'))) === entry
            && digest(fs.readFileSync(path.join(serverDirectory, 'package-lock.json'))) === lock
            && digest(fs.readFileSync(filename)) === library) return filename;
    } catch {
        // Recover an incomplete installation using the normal compiler.
    }
    return null;
}
