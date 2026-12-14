import { readFile, writeFile, mkdir } from 'node:fs/promises';
import path from 'node:path';
import webpack from 'webpack';
import getPublicLibConfig from '../../webpack.config.js';
import { digest } from '../../src/startup-android.js';
import { serverDirectory } from '../../src/server-directory.js';

const destination = path.join(serverDirectory, 'dist', 'startup-pack');
const host = path.resolve(serverDirectory, '../android-tavern/extensions/sillydroid-android-host');
await mkdir(destination, { recursive: true });
const config = getPublicLibConfig({ forceDist: true });
config.cache = false;
config.output.path = destination;
const compiler = webpack(config);
try {
    await new Promise((resolve, reject) => {
        compiler.run((error, stats) => {
            if (error) return reject(error);
            if (stats.hasErrors()) return reject(new Error(stats.toString({ all: false, errors: true })));
            resolve();
        });
    });
} finally {
    await new Promise(resolve => compiler.close(resolve));
}
const manifest = {
    host: {},
    entry: digest(await readFile(path.join(serverDirectory, 'public/lib.js'))),
    lock: digest(await readFile(path.join(serverDirectory, 'package-lock.json'))),
    library: digest(await readFile(path.join(destination, 'lib.js'))),
};
for (const file of ['manifest.json', 'index.js']) {
    manifest.host[file] = digest(await readFile(path.join(host, file)));
}
await writeFile(path.join(destination, 'android.json'), JSON.stringify(manifest));
console.log('Android frontend library built.');
