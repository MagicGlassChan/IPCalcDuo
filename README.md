# IPCalcDuo

中文 IPv4/IPv6 计算与网络工具。页面逻辑包含在一个 HTML 中，Android 端使用本地 WebView，无需 JS 框架、包管理器或 Gradle。

## 功能

- IPv4：网络/广播地址、可用主机、掩码、二进制视图和子网划分。
- IPv6：128 位计算、RFC 5952 压缩、地址分类和 modified EUI-64 候选信息。
- 工具：速率单位换算、离线 MAC/OUI 厂商查询、AWG 线规/截面积/电流上限速查（1–30 AWG 倒序，单根铜线自由空气机箱布线参考值）。
- 离线 GeoLite：国家、中国地区/城市和 ASN 信息。
- Android 网络诊断：ping、持续 ping、逐跳 traceroute。

## 下载与使用

- **Android**：从 [Releases](https://github.com/MagicGlassChan/IPCalcDuo/releases) 下载 APK。要求 Android 12（API 31）或更高版本。
- **电脑**：下载 Release 中的桌面 HTML，用支持 `DecompressionStream` 的 Firefox 或 Chrome 打开。GeoLite 和 OUI 数据已内嵌，无需安装。
- **浏览器源码调试**：

  ```powershell
  python -m http.server 8000 --directory assets
  ```

  访问 `http://localhost:8000/`。不要依赖直接双击源码 HTML 时的 `file://` 数据加载。

网络诊断只在 APK 中可用。隐私行为见 [PRIVACY.md](PRIVACY.md)。

## 本地构建

### 环境

- Windows，项目、SDK、JDK 路径必须为 ASCII。
- Python 3（项目脚本仅使用标准库）。
- JDK 17。
- Android SDK：`platforms;android-34`、`build-tools;34.0.0`。
- 签名材料不随仓库分发。

```powershell
$env:ANDROID_HOME = 'C:\path\to\android-sdk'
$env:JAVA_HOME = 'C:\path\to\jdk17'
$env:IPCALCDUO_KEYSTORE = 'E:\path\to\release.p12'
$env:IPCALCDUO_KSPASS = '<从本地安全存储读取，不要写进仓库>'
$env:IPCALCDUO_ALIAS = 'ipcalc'
$env:IPCALCDUO_CERT_SHA256 = '<发布证书的 SHA-256>'

# 默认先下载并校验最新 GeoLite，再构建签名 APK
powershell -ExecutionPolicy Bypass -File .\build.ps1

# 复用本地数据；仍会强制校验哈希
powershell -ExecutionPolicy Bypass -File .\build.ps1 -SkipGeoUpdate

# 构建桌面单文件；即使跳过下载也会校验 GeoLite
python gen-desktop.py
python gen-desktop.py --skip-geo-update
```

`IPCALCDUO_KEYPASS` 未设置时使用 `IPCALCDUO_KSPASS`。发布构建必须设置证书指纹，防止误用其他签名身份。可通过 `-VersionName` 和 `-VersionCode` 覆盖 APK 发布元数据；源码中的默认版本仍按 `AGENTS.md` 所列位置同步。

单独校验或更新数据：

```powershell
python scripts/update_geodata.py --dest assets --verify-only
python scripts/update_ouidata.py --dest assets
python scripts/update_ouidata.py --dest assets --check
```

`assets/geo/` 是构建时下载并验证的数据，不入库。`assets/oui/` 已入库；上游要求不要每周多次下载，因此 OUI 更新不包含在常规构建中。`assets/oui/manifest.json` 记录来源哈希。

## GitHub Actions 滚动发布

`.github/workflows/release.yml` 在**每周二 03:33 UTC**运行，也支持手动触发：

1. 下载并校验最新 GeoLite；若该数据版本已经发布则停止，不制造重复 Release。
2. 构建桌面 HTML 和使用固定发布证书的 APK，校验 v2+v3 签名、证书指纹和 APK 结构。
3. 发布 `geo-<数据版本>`，附带 APK、桌面 HTML、完整 GeoLite manifest 和 `SHA256SUMS.txt`。
4. 清理全部非草稿 Release（含 `geo-*` 滚动发布与 `v*` 版本发布），只保留最新 3 个并清理旧标签。

### 需要设置的 Secrets

在仓库 **Settings → Secrets and variables → Actions → New repository secret** 中设置：

| Secret | 内容 |
| --- | --- |
| `IPCALCDUO_KEYSTORE_BASE64` | 发布用 `.p12`/`.jks` 文件整体的 Base64 |
| `IPCALCDUO_KSPASS` | 密钥库密码；本项目的私钥密码与其相同 |

Base64 只是编码，仍是敏感凭据。不要将其、密码或原始密钥库提交到仓库、Issue、Actions 日志或聊天中。工作流只在 Runner 临时目录解码，并使用公开证书指纹复核签名身份。`IPCALCDUO_ALIAS` 和期望指纹公开配置在工作流中，不属于秘密。

## 验证

```powershell
python scripts/check_release.py
```

该命令检查版本锚点、许可证同步、OUI 表结构和 GeoLite 哈希。无 Gradle 或外部测试服务；网络诊断仍需在 Android 真机上手动验证。

## 许可证与致谢

代码采用 [WTFAIPL](https://github.com/MagicGlassChan/DO-WHAT-THE-FUCK-AI-WANTS-TO-DO-PUBLIC-LICENSE)，许可证及作者记录见 [LICENSE](LICENSE)。

GeoLite、Wireshark/IEEE OUI 数据的来源、修改和适用条款见 [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt)。项目代码许可证不替代第三方数据条款。
