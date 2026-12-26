# 隐私说明

IPCalcDuo 的 IPv4/IPv6、单位换算和 MAC/OUI 查询在本地完成，不主动上传输入内容或历史记录。

- **历史记录**：IPv4、IPv6、换算和 MAC 查询各保留最近 10 条，存储在应用或当前浏览器的本地存储中，可在页面中清除。Android 允许系统备份，记录可能随系统备份或换机迁移。
- **GeoLite 更新**：仅 Android APK 会连接 GitHub 上项目指定的数据发布地址，下载并校验离线数据。桌面单文件版不自动联网更新。
- **网络诊断**：仅 APK 提供；输入域名时通过系统 DNS 解析，ping/traceroute 只探测用户输入的目标及其路径。
- **桌面源码调试**：通过本地 HTTP 服务加载 GeoLite/OUI 文件，不因此向第三方上传查询内容。
- **GitHub Releases**：下载发布文件时，GitHub 可能按其隐私政策处理访问日志，本项目不额外收集这些日志。

第三方数据及其适用条款见 `THIRD_PARTY_NOTICES.txt`。
