# SillyDroid R7.2

面向 Android 10 及以上 ARM64 设备的非官方修改版。基于 [SillyDroid 1.0.1.69](https://github.com/jialmaster/SillyDroid/tree/725b5938ab17e1f8181b375affc4a23588f8845b) 和 [SillyTavern 1.19.1](https://github.com/SillyTavern/SillyTavern/tree/82b64a45c34facbc98ff4b9f33c067d3ccab6a17)。[独立网页版](https://github.com/qiuqing005/SillyTavern-R6) 可单独运行。

**[下载 R7.2 正式版 APK](https://github.com/qiuqing005/SillyDroid-R6/releases/download/v7.2.0/SillyDroid-R7.2-1.0.1.69-ST1.19.1-arm64.apk)** · [发布说明与运行时源码](https://github.com/qiuqing005/SillyDroid-R6/releases/tag/v7.2.0)

**升级前先导出备份，不要卸载 R7.1。** R7.2 沿用本分支正式签名和包名 `com.jm.sillydroid.r6`，版本码 `1810001079`。直接覆盖安装即可，升级不会自动移动存档。上游原版和调试版是不同应用，需另行导出、导入数据。

**许可分开适用。** Android 宿主和宿主构建工具按 [PolyForm Noncommercial 1.0.0](LICENSE) 公开源码，仅限许可允许的用途。内置 SillyTavern 单独受 [AGPL-3.0](server/LICENSE) 约束。请同时阅读 [第三方声明](THIRD_PARTY_NOTICES.md)。

## 自定义数据目录

默认沿用应用私有存档，不主动申请存储权限。需要在手机文件管理器中直接访问时，打开 **宿主设置 → 数据与维护 → 选择本机共享文件夹**，选择内部共享存储的普通文件夹，确认路径后点 **一键迁移**。例如选择 `Documents/酒馆`，实际数据位于 `Documents/酒馆/SillyDroid/data/`。

- 迁移前建议导出 ZIP。请预留一份副本的空间，迁移期间不要用其他程序编辑数据。应用会暂停服务、复制并逐文件回读比对，完成后切换并重启。不会覆盖已有 `SillyDroid` 文件夹。原副本保留，不再同步。
- 迁移包括所有账号的聊天、角色、世界书、个人扩展、设置和 **API 密钥**。能访问共享目录的其他应用可能读取或修改它们。不希望暴露这些内容时请保持私有存储。宿主配置、服务端插件、全局扩展和运行程序仍在应用私有区。
- **迁回私有目录** 会复制最新进度到新的私有副本。**紧急切回最初的私有副本** 只切换到旧进度，不合并、不删除数据。再次迁移前可点 **撤销紧急切回** 回到上次的目录。请将 ZIP 存在酒馆目录之外。清空数据只处理当前用户数据和宿主配置等，不清理其他存档副本。
- 不支持云盘、外置存储卡、存储根目录或 `Android` 目录。系统需允许直接读写所选路径。不要删除隐藏的 `.sillydroid-location`。目录或权限丢失时会停止启动，请恢复原文件夹并点 **重新授权并检查目录**，或使用紧急切回。

## 万条聊天读档

R7.2 沿用 R7.1 的内置服务，包含手机用户设置抽屉优化和 Rust WebAssembly 消息索引。内置服务在保存时更新索引并准备响应，读档时校验内容。保留 JSONL 存档格式和普通插件接口。下表为 R7.1 的历史测试，不代表手机共享目录的读写性能。

| 操作（毫秒） | 官方 1.19.1 | R7 核心预览 | R7.1 APK 内置服务 |
| --- | ---: | ---: | ---: |
| 不同文件首次读档 | 70.024 | 72.238 | **33.398** |
| 同文件重复读档 | 67.224 | 72.278 | **17.672** |
| 追加后读档 | 71.336 | 64.004 | **14.791** |
| 编辑后读档 | 70.117 | 65.029 | **15.549** |
| 删除后读档 | 69.308 | 64.001 | **14.795** |
| 追加保存 | 74.430 | 76.144 | 88.866 |
| 编辑保存 | 72.831 | 75.855 | 86.366 |
| 删除保存 | 71.764 | 73.584 | 91.706 |

在 Windows 上使用 Node.js 22.19.0 运行解包后的服务，未测 Android 真机。4,464,027 字节合成聊天，每项 15 次取中位数，从本机 HTTP 请求开始计至响应体接收完毕。保留系统页缓存，关闭自动备份。R7.1 保存时校验版本，耗时增加约 14 至 20 毫秒。

索引适用于 64 KiB 至 8 MiB 的聊天。渐进恢复开启且扩展兼容时，长会话可先接收最近 30 条。完整历史就绪后才允许发送和保存。当前会话带版本的保存可识别其他设备的改动。详见[索引、兼容策略与限制](server/tools/chat-core/README.md)。

## R6.4 启动性能记录

同一份 240 条聊天记录，从页面导航开始计时。就绪时间取聊天读取、聊天加载事件和应用初始化全部完成的时刻。各组为 3 次独立测试的中位数，单位为秒。

| 版本 | 首批显示 | 手机模拟可输入 | 手机模拟就绪 | 桌面可输入 | 桌面就绪 |
|---|---:|---:|---:|---:|---:|
| 官方 1.19.1 | 240 条 | 5.28 | 10.07 | 5.57 | 10.25 |
| R6.3 | 240 条 | 0.90 | 8.12 | 0.90 | 7.89 |
| **R6.4 默认** | 240 条 | 0.67 | **4.13** | 0.75 | **4.47** |
| **R6.4 渐进** | 30 条 | 0.76 | **2.46** | 0.74 | **2.48** |

手机模拟运行安卓内置服务和宿主扩展，使用本机无头 Chrome 的 390 × 844 触控视口。桌面对照为网页版 1365 × 860。每轮使用新账号和浏览器上下文，预热 `lib.js`，启用 NVWA 液态玻璃与另外五个扩展。**未测安卓真机 WebView、首次解压和原生进程冷启动。** 结果不含公网往返、后续补页或模型响应。

默认模式按账号原有条数恢复。显示全部 240 条时，手机模拟就绪耗时比官版减少 **59.0%**。在“聊天/消息处理”中开启“渐进恢复聊天记录（每次 30 条）”后，全部历史仍在内存，向上滚动时补页。使用依赖完整页面的扩展时建议保留默认模式。

<details>
<summary>长回复流式实测</summary>

关闭平滑流式，刷新设置为 30 FPS。每组各 1 次，模拟上游约 6 秒发出 4800 个事件，共 48000 个字符。下表给出上游发完后到各阶段的延迟，单位为毫秒。

| R6.4 | 最后事件 | 正文写入页面 | 下一帧回调 | 生成流程返回 |
|---|---:|---:|---:|---:|
| 手机模拟默认 | 2.0 | 35.6 | 215.0 | 329.7 |
| 手机模拟渐进 | 1.8 | 29.4 | 200.1 | 473.9 |
| 桌面默认 | 40.3 | 70.5 | 222.7 | 343.5 |
| 桌面渐进 | 0.8 | 26.6 | 134.1 | 250.6 |

四组的事件顺序、最终正文、页面文本和保存回读均通过核对。帧回调与屏幕实际显示时间有差异。

</details>

## R6.4 改动

- 将背景索引移到后台，合并分词请求，预加载已知扩展的依赖，减少历史消息重复布局。可选渐进模式会为已识别的模板和世界书渲染钩子保留原有加载范围。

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
