# SillyDroid R6.3

面向 Android 10 及以上 ARM64 设备的非官方修改版。基于 [SillyDroid 1.0.1.69](https://github.com/jialmaster/SillyDroid/tree/725b5938ab17e1f8181b375affc4a23588f8845b) 和 [SillyTavern 1.19.1](https://github.com/SillyTavern/SillyTavern/tree/82b64a45c34facbc98ff4b9f33c067d3ccab6a17)，2026-12-15 整理。[独立网页版](https://github.com/qiuqing005/SillyTavern-R6) 可单独运行。

**许可分开适用。** Android 宿主和宿主构建工具按 [PolyForm Noncommercial 1.0.0](LICENSE) 公开源码，仅限许可允许的用途。内置 SillyTavern 单独受 [AGPL-3.0](server/LICENSE) 约束。请同时阅读 [第三方声明](THIRD_PARTY_NOTICES.md)。[下载 R6.3 正式签名 APK、运行时源码和校验文件](https://github.com/qiuqing005/SillyDroid-R6/releases/tag/v6.3.0)。升级前请备份数据。

## R6.3 改动

- 降低长回复流式输出时的解析和渲染开销，保留原刷新设置和插件事件顺序。启用平滑流式时，新数据和结束信号会加快积压内容的显示。
- 安卓本地服务使用打包好的依赖、预编译前端库和启动包。宿主验证本次启动的服务身份，再打开本机页面。预编译库不匹配时恢复常规编译。
- 先加载账号实际选择的界面和输入框。设置保存带版本校验。长对话流式输出复用不变的段落，并保留格式化钩子、最终完整渲染及保存。
- NVWA 液态玻璃为可选扩展，详见 [内置服务说明](server/README.md)。普通构建无需插件、壁纸或字体。无法保证所有第三方扩展和机型表现一致。

## 从源码构建

以下命令在 Linux Bash 下运行。准备 Git、Node.js 22.19、npm 10、Python 3.9+、JDK 21、Android SDK 36 和 Build Tools 36.0.0，设置 `JAVA_HOME`、`ANDROID_HOME`。Gradle Wrapper 使用 9.4.1。请从干净目录构建，避免打入自定义资源。

```sh
git clone https://github.com/qiuqing005/SillyDroid-R6.git
cd SillyDroid-R6
cd server
npm ci --omit=dev --ignore-scripts
npm ci --prefix tools/startup-pack
node tools/startup-pack/build.mjs
node tools/startup-pack/android.mjs
node --test "tests/*.test.mjs"
cd ..
node tools/pack-server.mjs
```

### 准备 ARM64 运行时

可使用上游预构建镜像。脚本会核对固定 SHA-256、两份内部归档和必要的原生入口。镜像内容变更时应先核实来源。

```sh
mkdir -p build
curl -fL https://github.com/jialmaster/SillyDroid/releases/download/tavern-rootfs-linux-arm64/tavern-rootfs-linux-arm64.zip -o build/runtime.zip
python3 scripts/stage-runtime.py build/runtime.zip
```

也可在 Linux 上从 Termux 软件包重新组装镜像，依赖 Bash、Python、Perl、JDK、binutils、tar、gzip、xz、zstd 等工具。该路径会读取当时的包索引，输出可能与上游归档不同。以下命令仅用于自己刚构建的镜像。

```sh
bash scripts/build-tavern-android-runtime-image.sh --output build/local-runtime.zip
python3 scripts/stage-runtime.py build/local-runtime.zip --sha256 "$(sha256sum build/local-runtime.zip | cut -d' ' -f1)"
```

### 构建调试 APK

```sh
./gradlew -p android-tavern testDebugUnitTest :app:assembleDebug
```

产物为 `android-tavern/app/build/outputs/apk/debug/app-debug.apk`，使用本机 Android 调试签名。调试包名为 `com.jm.sillydroid.r6.debug`，正式包名为 `com.jm.sillydroid.r6`。不同签名不能相互覆盖安装，卸载前请备份数据。宿主所保留的上游更新渠道不提供本分支的签名包。

自行构建正式包时，请在本地私密环境提供 `SILLYDROID_ANDROID_RELEASE_KEYSTORE_PATH`、`SILLYDROID_ANDROID_RELEASE_KEYSTORE_PASSWORD`、`SILLYDROID_ANDROID_RELEASE_KEY_ALIAS` 和 `SILLYDROID_ANDROID_RELEASE_KEY_PASSWORD`，再执行 `./gradlew -p android-tavern :app:assembleRelease`。不要将签名文件、密码或环境配置提交至仓库。

## 验证范围

服务构建后可在 `server/` 中用已安装的 Chrome 运行 `node tools/startup-pack/sillytavern-stream.cjs --plain --mobile --history=240 --size=48000`。该测试使用模拟流式响应和手机视口。实际 WebView、首次解压耗时、输入法和后台保活需要单独在设备上验证。
