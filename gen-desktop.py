# -*- coding: utf-8 -*-
"""生成电脑版单文件 HTML（双击即用，兼容 Firefox / Chrome）
用法：python gen-desktop.py
逻辑：读取 assets/index.html，将 geo/ + oui/ 共 12 个数据文件 zlib 压缩 + base64 后
内嵌为 window.DESKTOP_DATA（页面侧用 DecompressionStream 解压），输出到仓库根。
App 版不受影响（不注入即走原生桥/fetch）。
"""
import argparse
import base64, json, os, re, subprocess, sys, zlib

ROOT = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(ROOT, 'assets')
parser = argparse.ArgumentParser()
parser.add_argument('--skip-geo-update', action='store_true')
args = parser.parse_args()
if not args.skip_geo_update:
    subprocess.run([sys.executable, os.path.join(ROOT, 'scripts', 'update_geodata.py'),
                    '--dest', ASSETS], check=True)
# 即使跳过联网更新，也必须验证现有 GeoLite，避免把损坏数据嵌入发布文件。
subprocess.run([sys.executable, os.path.join(ROOT, 'scripts', 'update_geodata.py'),
                '--dest', ASSETS, '--verify-only'], check=True)

FILES = [
    'geo/country.bin', 'geo/cn.bin', 'geo/asn.bin', 'geo/asnorg.bin',
    'geo/dict-country.txt', 'geo/dict-cnregion.txt', 'geo/dict-cncity.txt', 'geo/dict-org.txt',
    'oui/t24.bin', 'oui/t28.bin', 'oui/t36.bin', 'oui/dict-org.txt',
]

html = open(os.path.join(ASSETS, 'index.html'), encoding='utf-8').read()

m = re.search(r'IPCalcDuo v(\d+\.\d+\.\d+)', html)
version = m.group(1) if m else '0.0.0'

data = {}
raw_total = comp_total = 0
for f in FILES:
    raw = open(os.path.join(ASSETS, f), 'rb').read()
    comp = zlib.compress(raw, 9)
    data[f] = base64.b64encode(comp).decode('ascii')
    raw_total += len(raw)
    comp_total += len(comp)

data_inject = (
    '\n<script>\n'
    '/* 电脑版内嵌数据（zlib+base64，由 gen-desktop.py 生成，勿手改） */\n'
    'window.DESKTOP_DATA = ' + json.dumps(data, separators=(',', ':')) + ';\n'
    '</script>\n'
)

ui_inject = (
    '<script>\n'
    '/* 电脑版界面标识（文档末尾执行，DOM 已就绪） */\n'
    "(function(){\n"
    "  document.title = 'IPCalcDuo 电脑版';\n"
    "  var ver = document.querySelector('.ver');\n"
    "  if(ver) ver.textContent = '电脑版 · v" + version + "';\n"
    "  var ft = document.querySelector('#footerText');\n"
    "  if(ft) ft.innerHTML = 'IPCalcDuo 电脑版 v" + version + " · 作者 MagicGlassChan<br>"
    "纯本地计算；GeoLite 数据内嵌本文件，运行时不自动联网；历史记录仅保存在当前浏览器<br>"
    "This product includes GeoLite Data created by MaxMind, available from https://www.maxmind.com · CC BY-SA 4.0';\n"
    "  var gs = document.querySelector('#geoUpdateStatus');\n"
    "  if(gs) gs.textContent = 'GeoLite 数据已内嵌 · 电脑版不自动联网更新';\n"
    '})();\n'
    '</script>\n'
)

out_html = html.replace('<body>', '<body>\n' + data_inject, 1)
assert out_html != html, '未找到 <body>'
out_html = out_html.replace('</body>', ui_inject + '</body>', 1)

out_name = 'IPCalcDuo_电脑版_v' + version + '.html'
out_path = os.path.join(ROOT, out_name)
with open(out_path, 'w', encoding='utf-8', newline='\n') as f:
    f.write(out_html)

print('数据: 原始 %.2f MB -> 压缩 %.2f MB (zlib-9)' % (raw_total / 1048576, comp_total / 1048576))
print('输出 -> %s (%.2f MB)' % (out_path, os.path.getsize(out_path) / 1048576))
