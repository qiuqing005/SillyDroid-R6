import path from 'node:path';
import { androidLibrary } from '../startup-android.js';

export default function getWebpackServeMiddleware() {
    let library;
    /**
     * A very spartan recreation of webpack-dev-middleware.
     * @param {import('express').Request} req Request object.
     * @param {import('express').Response} res Response object.
     * @param {import('express').NextFunction} next Next function.
     * @type {import('express').RequestHandler}
     */
    function devMiddleware(req, res, next) {
        if (library && req.method === 'GET' && req.path === '/lib.js') {
            return res.sendFile(library);
        }

        next();
    }

    /**
     * Wait until Webpack is done compiling.
     * @param {object} param Parameters.
     * @param {boolean} [param.forceDist=false] Whether to force the use the /dist folder.
     * @param {boolean} [param.pruneCache=false] Whether to prune old cache directories before compiling.
     * @returns {Promise<void>}
     */
    devMiddleware.runWebpackCompiler = async ({ forceDist = false, pruneCache = false } = {}) => {
        library = !forceDist && androidLibrary();
        if (library) {
            console.log('Using precompiled Android frontend library.');
            return;
        }
        const [{ default: webpack }, { default: getPublicLibConfig }] = await Promise.all([
            import('webpack'), import('../../webpack.config.js'),
        ]);
        console.log();
        console.log('Compiling frontend libraries...');

        const publicLibConfig = getPublicLibConfig({ forceDist, pruneCache });
        library = path.join(publicLibConfig.output.path, publicLibConfig.output.filename);
        const compiler = webpack(publicLibConfig);

        return new Promise((resolve) => {
            compiler.run((_error, stats) => {
                const output = stats?.toString(publicLibConfig.stats);
                if (output) {
                    console.log(output);
                    console.log();
                }
                compiler.close(() => {
                    resolve();
                });
            });
        });
    };

    return devMiddleware;
}
