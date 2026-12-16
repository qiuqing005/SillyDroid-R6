import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { createWriteStream, existsSync, lstatSync, readdirSync } from 'node:fs';
import { mkdir, readFile, rename, stat, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';
import { readPublishedWallpaper } from '../server/src/startup-background.js';
import { getNvwaPublishedAssets } from '../server/src/startup-nvwa.js';

const root = fileURLToPath(new URL('../', import.meta.url));
const source = path.join(root, 'server');
const output = path.join(root, 'android-tavern/app/src/main/assets/bootstrap/server');
const require = createRequire(path.join(source, 'package.json'));
const tag = require('./package.json').version;
assert.equal(tag, '1.19.1');
const payloadVersion = tag + '-r6.4.1-drawer';
const runtimeRid = 'linux-arm64';
const archiveFile = 'server-source.zip';
const archive = require('archiver')('zip', { zlib: { level: 6 }, statConcurrency: 1 });
const included = new Set();
const pack = 'dist/startup-pack';
const assets = ['lib.js', 'lib.js.LICENSE.txt', 'android.json', 'index.html', 'modules.js', 'modules.json',
    'core.css', 'core-styles.json', 'manifest.json'];
if (existsSync(path.join(source, pack, 'nvwa'))) {
    const nvwa = await getNvwaPublishedAssets();
    assert(nvwa, 'Incomplete or modified NVWA build');
    assets.push('nvwa/manifest.json', `nvwa/${nvwa.module}.mjs`, `nvwa/${nvwa.css}.css`);
}
if (['wallpaper.json', 'wallpaper.webp'].some(file => existsSync(path.join(source, pack, file)))) {
    assert(await readPublishedWallpaper(), 'Incomplete or modified wallpaper build');
    assets.push('wallpaper.json', 'wallpaper.webp');
}

// Only the mobile dependency tree is included. Host extensions are installed separately by Android.
function include(name) {
    if (['public/scripts/extensions/third-party', 'public/css/user.css', 'default/scaffold'].includes(name)
        || name === 'node_modules/.package-lock.json' || name.split('/').some(part => ['.git', '.bin'].includes(part))) return;
    const file = path.join(source, name);
    const stats = lstatSync(file);
    assert(!stats.isSymbolicLink(), `Link in payload: ${name}`);
    if (stats.isDirectory()) {
        for (const child of readdirSync(file).sort()) include(`${name}/${child}`);
        return;
    }
    assert(stats.isFile() && !included.has(name), name);
    included.add(name);
    archive.file(file, { name, stats, date: new Date('2026-12-01T00:00:00Z') });
}
await mkdir(output, { recursive: true });
await mkdir(path.join(root, 'build'), { recursive: true });
const sha = createHash('sha256');
const target = path.join(output, archiveFile);
archive.on('warning', error => archive.destroy(error));
const staging = path.join(root, 'build/server-source.zip.tmp');
const written = pipeline(archive, createWriteStream(staging));
archive.on('data', chunk => sha.update(chunk));
for (const name of ['server.js', 'package.json', 'package-lock.json', 'webpack.config.js', 'plugins.js',
    'recover.js', 'LICENSE', 'README.md', 'default', 'public', 'src', 'node_modules',
    'plugins/package.json', 'tools/startup-pack/nvwa-artifacts.json', ...assets.map(file => `${pack}/${file}`)]) include(name);
for (const name of ['node_modules/command-exists/package.json', 'node_modules/archiver-utils/node_modules/glob/dist/commonjs/ignore.js',
    'node_modules/archiver-utils/node_modules/glob/dist/commonjs/walker.js', 'dist/startup-pack/lib.js',
    'dist/startup-pack/android.json', 'dist/startup-pack/index.html', 'dist/startup-pack/modules.js',
    'src/startup-android.js', 'default/config.yaml']) assert(included.has(name), name);
assert.match(await readFile(path.join(source, 'default/config.yaml'), 'utf8'), /^port: 18069\s*$/m);
await archive.finalize();
await written;
await rename(staging, target);
const archiveSizeBytes = (await stat(target)).size;
const write = (file, data) => writeFile(path.join(output, file), typeof data === 'string' ? data : `${JSON.stringify(data, null, 2)}\n`);
const manifestFile = 'server-source-manifest.json';
await write(manifestFile, {
    package: 'SillyTavernServerSource', payloadVersion, runtimeRid, tag, includesNodeModules: true,
    installedRuntimeDependencies: true, sourceArchive: `SillyTavern-${tag}.zip`, archiveFile,
    archivedFileCount: included.size, archiveSizeBytes, archiveSha256: sha.digest('hex'),
});
await write('bootstrap-manifest.json', {
    package: 'SillyTavernBootstrap', payloadVersion, runtimeRid, tag, syncedAtUtc: new Date().toISOString(),
    serverSource: { archiveFile, manifestFile, archiveSizeBytes, archiveEntryCount: included.size, tag },
    dependencyPacks: [],
});
await write('dependency-selection.json', { selected: [] });
await write('dependency-env.sh', '#!/bin/sh\nset -eu\n');
await write('dependency-post-extract.sh', '#!/bin/sh\nset -eu\nSCRIPT_DIR="$(CDPATH= cd -- "$(dirname "$0")" && pwd)"\ncd "$SCRIPT_DIR"\n');
console.log({ payloadVersion, archiveSizeBytes, entries: included.size });
