#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""无需第三方依赖的发布前结构与数据检查。"""

import argparse
import ast
import json
import re
import struct
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def check_text_and_versions():
    html = (ROOT / "assets/index.html").read_text(encoding="utf-8")
    build = (ROOT / "build.ps1").read_text(encoding="utf-8-sig")
    match = re.search(r"IPCalcDuo v(\d+\.\d+\.\d+)", html)
    require(match is not None, "页脚缺少 IPCalcDuo vX.Y.Z")
    version = match.group(1)
    require(re.search(r"\[string\]\$VersionName = '" + re.escape(version) + "'", build) is not None,
            "build.ps1 默认版本与页脚不一致")
    require(re.search(r"IPCalcDuo v" + re.escape(version), html) is not None, "页脚版本缺失")
    require(html.count("<body>") == 1 and html.count("</body>") == 1, "桌面生成器的 body 锚点不唯一")
    for anchor in ('class="ver"', 'id="footerText"', 'id="geoUpdateStatus"'):
        require(anchor in html, "缺少桌面生成器锚点：" + anchor)
    require("function makeItem(" in html and "function makeHistoryEntry(" in html,
            "缺少安全 DOM 渲染辅助函数")
    require("'<div class=\"v ' + cls" not in html, "仍存在动态 innerHTML 结果拼接")
    require("!isFinite(v)" in html, "换算输入未拒绝 Infinity")
    require((ROOT / "LICENSE").read_bytes() == (ROOT / "assets/LICENSE.txt").read_bytes(),
            "根目录与 assets 许可证不一致")
    require((ROOT / "THIRD_PARTY_NOTICES.txt").read_bytes()
            == (ROOT / "assets/THIRD_PARTY_NOTICES.txt").read_bytes(), "第三方声明不一致")
    license_text = (ROOT / "LICENSE").read_text(encoding="utf-8")
    for name in ("MagicGlassChan", "Gemini", "DeepSeek", "Kimi"):
        require(name in license_text, "许可证缺少作者：" + name)
    require((ROOT / "README.md").is_file() and (ROOT / "PRIVACY.md").is_file(), "缺少发布文档")
    attributes = (ROOT / ".gitattributes").read_text(encoding="utf-8")
    require("* text=auto eol=lf" in attributes and "*.bin binary" in attributes,
            "缺少 LF 字典或二进制文件规则")
    release = (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")
    require("cron: '33 3 * * 2'" in release, "滚动发布 cron 不是每周二 03:33 UTC")
    require("Select-Object -Skip 3" in release and "--cleanup-tag" in release, "滚动发布未保留最新 3 个")
    require("Where-Object { -not $_.isDraft } |" in release, "滚动清理未覆盖全部非草稿 Release")
    require("secrets.IPCALCDUO_KEYSTORE_BASE64" in release and "secrets.IPCALCDUO_KSPASS" in release,
            "发布工作流缺少签名 Secret 引用")
    print("文本、版本、锚点与安全渲染检查通过")


def check_oui():
    directory = ROOT / "assets/oui"
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    dictionary = (directory / "dict-org.txt").read_text(encoding="utf-8").split("\n")
    require(dictionary[0] == "?", "OUI 字典第 0 项必须为占位符")
    require(manifest["vendorCount"] == len(dictionary) - 2, "OUI 厂商计数不一致")
    for bits, record_size in ((24, 6), (28, 6), (36, 7)):
        data = (directory / ("t%d.bin" % bits)).read_bytes()
        require(len(data) >= 4, "OUI 表为空")
        count = struct.unpack_from("<I", data)[0]
        require(len(data) == 4 + count * record_size, "OUI 表长度无效：%d" % bits)
        require(manifest["counts"][str(bits)] == count, "OUI manifest 计数不一致：%d" % bits)
        previous = -1
        for index in range(count):
            offset = 4 + index * record_size
            if bits == 36:
                key = int.from_bytes(data[offset:offset + 5], "little")
                org_index = struct.unpack_from("<H", data, offset + 5)[0]
            else:
                key, org_index = struct.unpack_from("<IH", data, offset)
            require(key > previous, "OUI 表未严格排序：%d" % bits)
            require(0 < org_index < len(dictionary) - 1, "OUI 字典索引越界")
            previous = key
    print("OUI 表、字典、排序及来源清单检查通过")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-geo", action="store_true")
    args = parser.parse_args()
    for path in (ROOT / "scripts").glob("*.py"):
        ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
    ast.parse((ROOT / "gen-desktop.py").read_text(encoding="utf-8"), filename="gen-desktop.py")
    check_text_and_versions()
    check_oui()
    if not args.skip_geo:
        subprocess.run([sys.executable, str(ROOT / "scripts/update_geodata.py"),
                        "--dest", str(ROOT / "assets"), "--verify-only"], check=True)
    print("发布前检查全部通过")


if __name__ == "__main__":
    main()
