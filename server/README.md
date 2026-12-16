# SillyTavern 1.19.1 for SillyDroid R7.1

本目录基于 [SillyTavern 1.19.1](https://github.com/SillyTavern/SillyTavern/tree/82b64a45c34facbc98ff4b9f33c067d3ccab6a17)，于 2026-12-16 整理为 R7.1。版权归上游贡献者及相应修改者所有，本目录按 [GNU AGPL-3.0](LICENSE) 发布。安卓宿主另有许可。

R7.1 随附预编译的 Rust WebAssembly 模块，普通安装无需 Rust 环境。详见[长聊天索引、兼容策略与重新构建](tools/chat-core/README.md)。

本分支对账号外观、设置保存、长对话增量渲染做了调整，并包含安卓本地就绪检查、回环传输及前端预编译支持。默认端口为 18069。完整 APK 构建步骤见 [仓库首页](https://github.com/qiuqing005/SillyDroid-R6)。

## 在此目录测试

```sh
npm ci --omit=dev --ignore-scripts
npm ci --prefix tools/startup-pack
node tools/startup-pack/build.mjs
node tools/startup-pack/android.mjs
node --test "tests/*.test.mjs"
node tools/startup-pack/sillytavern-stream.cjs --plain --mobile --history=240 --size=48000
```

最后一条命令使用本机 Chrome 和模拟流式数据。未提供 NVWA 素材时，四项相关测试跳过。

可选适配针对 [NVWA-Liquid-Glass](https://github.com/jjing8235-afk/NVWA-Liquid-Glass) 2.0.7 的特定文件集。将自行取得的完整资源放入 `fixtures/NVWA-Liquid-Glass/`，运行 `node tools/startup-pack/build-nvwa.mjs` 和 `node tools/startup-pack/build-wallpaper.mjs` 后重新测试。壁纸编码需带 libwebp 的 FFmpeg。仅通过指纹校验的产物能进入打包流程。实际使用时仍需另外安装扩展。

## Resources

- GitHub: <https://github.com/SillyTavern/SillyTavern>
- Docs: <https://docs.sillytavern.app/>
- Discord: <https://discord.gg/sillytavern>
- Reddit: <https://reddit.com/r/SillyTavernAI>

## License

AGPL-3.0
