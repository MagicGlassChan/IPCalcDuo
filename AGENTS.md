# IPCalcDuo Agent Notes

## 结构与真实入口
- 没有 JS 框架、包管理或前端构建步骤。页面 UI 与计算逻辑都在 `assets/index.html`（内联 CSS/JS）：IPv4/IPv6、转换、MAC/OUI、离线地理/ASN；原生诊断与 APK 数据更新在 `java/`。
- Android 端只是 WebView 壳：`MainActivity.java` 加载 `file:///android_asset/index.html`，寄存器 `window.Android` 桥（`copy`、`assetSize`/`readAsset` 512 KB 分块 base64、`geoDataInfo`、`geoUpdateCheck`、`diagStart`/`diagCancel`）。原生通过 `evaluateJavascript` 回调页面全局函数：`diagLine`、`diagDone`、`geoUpdateInfo`、`geoUpdateResult`。
- `assets/index.html` 的 `loadAsset()` 有三种来源：桌面单文件版 `window.DESKTOP_DATA`（zlib+base64，由 `gen-desktop.py` 注入）、APK 原生桥、浏览器相对 `assets/` 的同源 `fetch`。诊断 ping/traceroute 仅 APK 可用，桌面版无桥。
- 数据包：`assets/geo/*`（GeoLite 8 个文件 + `manifest.json`，`.gitignore` 忽略，构建时下载校验）；`assets/oui/*`（4 个离线 OUI 文件 + 来源 manifest，已入库，由 `scripts/update_ouidata.py` 生成；常规构建不联网更新 OUI）。
- `scripts/update_geodata.py` 与 `GeoUpdateManager.java` 各自实现 GeoLite 下载/校验（固定 GitHub release、host 白名单、大小上限、SHA-256）；改 manifest 格式或文件清单时两边同步。仅 APK 更新逻辑按 `buildEpoch` 拒绝回退；更新先落盘为 pending，由 `IPCalcDuoApp.onCreate` 在下次进程启动时激活。

## 命令（无 lint / typecheck）
- 构建 APK：`powershell -ExecutionPolicy Bypass -File .\build.ps1`。默认先执行 `update_geodata.py` 下载并校验最新 GeoLite，失败即中止构建。离线复用本地已验证数据用 `-SkipGeoUpdate`（仍强制哈希校验）。
- 构建桌面单文件 HTML：`python gen-desktop.py`（默认也会先更新 GeoLite，跳过用 `--skip-geo-update`）。输出根目录 `IPCalcDuo_电脑版_v<version>.html`，版本号由正则 `IPCalcDuo v(\d+\.\d+\.\d+)` 从 `assets/index.html` 提取，并向页面注入数据及电脑版页脚/标题。
- 仅校验本地 GeoLite：`python scripts/update_geodata.py --dest assets --verify-only`。
- 发布前检查：`python scripts/check_release.py`（版本锚点、许可证、安全渲染、OUI 结构与 GeoLite 哈希）。
- 更新/核对 OUI：`python scripts/update_ouidata.py --dest assets` / 加 `--check`；上游要求不要每周多次下载，可用 `--source-file <manuf.gz>` 复用已下载源文件。
- 无完整测试套件；改 `assets/index.html` 后需手动验证。源码页调试用 `python -m http.server 8000 --directory assets`，访问 `http://localhost:8000/`（不要依赖 `file://` 下的 Geo/OUI `fetch`）；生成的桌面单文件可直接打开，依赖浏览器 `DecompressionStream`。
- Python 脚本仅用标准库；`build.ps1` 手工调用 Android build-tools 34.0.0（aapt2/javac/d8/zipalign/apksigner）+ `platforms/android-34/android.jar` + JDK 17，不支持 Gradle。`ANDROID_HOME`/`JAVA_HOME` 未设时回落到 `..\.temp\tools\android-sdk` 和 `..\.temp\tools\jdk17`。项目/SDK/JDK 路径必须是 ASCII（脚本用短路径转换，中文路径直接报错）。
- 签名材料不自带：`IPCALCDUO_KEYSTORE`、`IPCALCDUO_KSPASS`、`IPCALCDUO_CERT_SHA256` 均必填；可选 `IPCALCDUO_KEYPASS`（默认同 KSPASS）、`IPCALCDUO_ALIAS`（默认 `ipcalc`）。不要把密钥或口令写入仓库/日志。Actions 只用 `IPCALCDUO_KEYSTORE_BASE64` 与 `IPCALCDUO_KSPASS` 两个 Secrets。
- `build.ps1` 自行修补 Windows 下 aapt2 产生的反斜杠 ZIP 条目，并校验 `resources.arsc` 为 STORED、v2+v3 签名和 zipalign；不要移除这些步骤。`*.apk` 与桌面 HTML 是 gitignore 产物。
- `.github/workflows/release.yml` 每周二 03:33 UTC 发布新 GeoLite 数据对应的 `geo-*` Release，成功后仅保留最新 3 个非草稿 Release（含 `geo-*` 与版本 Release，如 `v*`）并清理旧标签；草稿不清理。

## 改动约束
- 默认版本号有三处需同步：`build.ps1` 的 `$VersionName`/`$VersionCode`、`assets/index.html` 的 `.ver` 文案和 `#footerText`（后者是 `gen-desktop.py` 的版本来源）。滚动构建可用 `-VersionName`/`-VersionCode` 临时覆盖，不必改页面版本。`AndroidManifest.xml` 不含 versionName/Code。
- 改动 `assets/index.html` 时保留 `gen-desktop.py` 的注入锚点：唯一的 `<body>`、`</body>`、`.ver`、`#footerText`、`#geoUpdateStatus` 和 `IPCalcDuo vX.Y.Z` 文本。
- UI 与面向用户的提示沿用中文。APK minSdk 31 / targetSdk 34，javac source/target 1.8，不启用 v1 签名（minSdk 31 不需要）。
- 许可/隐私声明是功能约束：GeoLite 数据受 MaxMind EULA + CC BY-SA 4.0 约束；保持 `THIRD_PARTY_NOTICES.txt` 与 `assets/THIRD_PARTY_NOTICES.txt` 及页面页脚声明一致；不要扩大网络行为（仅 GeoLite GitHub 更新和对用户输入目标的诊断）。
