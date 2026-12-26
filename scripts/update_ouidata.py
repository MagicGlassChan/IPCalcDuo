#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从 Wireshark manuf 生成 IPCalcDuo 的离线 OUI 表，仅使用 Python 标准库。"""

import argparse
import gzip
import hashlib
import http.client
import io
import json
import re
import struct
from pathlib import Path
from urllib.parse import urljoin, urlsplit

ROOT = Path(__file__).resolve().parent.parent
SOURCE_URL = "https://www.wireshark.org/download/automated/data/manuf.gz"
ALLOWED_HOSTS = {"www.wireshark.org", "wireshark.org"}
MAX_GZIP = 8 * 1024 * 1024
MAX_SOURCE = 32 * 1024 * 1024
USER_AGENT = "IPCalcDuo-Build/1.9 (+https://github.com/MagicGlassChan/IPCalcDuo)"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def download(url=SOURCE_URL):
    for _ in range(6):
        parts = urlsplit(url)
        if (parts.scheme != "https" or parts.hostname not in ALLOWED_HOSTS
                or parts.port not in (None, 443) or parts.username is not None):
            raise ValueError("不受信任的 OUI 下载地址或重定向：" + url)
        connection = http.client.HTTPSConnection(parts.hostname, 443, timeout=30)
        path = parts.path or "/"
        if parts.query:
            path += "?" + parts.query
        connection.request("GET", path, headers={"User-Agent": USER_AGENT})
        response = connection.getresponse()
        if response.status in (301, 302, 303, 307, 308):
            location = response.getheader("Location")
            response.close()
            connection.close()
            if not location:
                raise RuntimeError("重定向缺少 Location")
            url = urljoin(url, location)
            continue
        if response.status != 200:
            response.close()
            connection.close()
            raise RuntimeError("OUI 下载 HTTP %d" % response.status)
        data = response.read(MAX_GZIP + 1)
        response.close()
        connection.close()
        if len(data) > MAX_GZIP:
            raise ValueError("OUI 压缩文件超过大小限制")
        return data
    raise RuntimeError("OUI 下载重定向次数过多")


def parse_manuf(raw):
    text = gzip.GzipFile(fileobj=io.BytesIO(raw)).read(MAX_SOURCE + 1)
    if len(text) > MAX_SOURCE:
        raise ValueError("OUI 解压文件超过大小限制")
    source = text.decode("utf-8")
    tables = {24: {}, 28: {}, 36: {}}
    dictionary = ["?"]
    indices = {}
    for line_number, line in enumerate(source.splitlines(), 1):
        if not line or line.startswith("#"):
            continue
        columns = line.split("\t")
        if len(columns) < 3:
            raise ValueError("manuf 第 %d 行格式无效" % line_number)
        block = columns[0].strip()
        vendor = columns[2].strip() or columns[1].strip()
        match = re.fullmatch(r"([0-9A-Fa-f:.-]+)(?:/(24|28|36))?", block)
        if not match or not vendor:
            raise ValueError("manuf 第 %d 行内容无效" % line_number)
        digits = re.sub(r"[^0-9A-Fa-f]", "", match.group(1))
        bits = int(match.group(2) or 24)
        padding = len(digits) * 4 - bits
        if ((bits == 24 and len(digits) != 6)
                or padding < 0 or len(digits) > 12):
            raise ValueError("manuf 第 %d 行地址长度无效" % line_number)
        key = int(digits, 16) >> padding
        if vendor not in indices:
            if len(dictionary) >= 65535:
                raise ValueError("OUI 厂商字典超过 u16 索引上限")
            indices[vendor] = len(dictionary)
            dictionary.append(vendor)
        org_index = indices[vendor]
        previous = tables[bits].get(key)
        if previous is not None and previous != org_index:
            raise ValueError("manuf 第 %d 行存在冲突前缀" % line_number)
        tables[bits][key] = org_index
    return raw, source, tables, dictionary


def encode_table(table, bits):
    output = bytearray(struct.pack("<I", len(table)))
    for key in sorted(table):
        org_index = table[key]
        if bits == 36:
            output += key.to_bytes(5, "little")
            output += struct.pack("<H", org_index)
        else:
            output += struct.pack("<IH", key, org_index)
    return bytes(output)


def generate(raw):
    compressed, source, tables, dictionary = parse_manuf(raw)
    files = {
        "t24.bin": encode_table(tables[24], 24),
        "t28.bin": encode_table(tables[28], 28),
        "t36.bin": encode_table(tables[36], 36),
        "dict-org.txt": ("\n".join(dictionary) + "\n").encode("utf-8"),
    }
    manifest = {
        "schemaVersion": 1,
        "source": SOURCE_URL,
        "sourceGzipSha256": sha256(compressed),
        "sourceSha256": sha256(source.encode("utf-8")),
        "counts": {str(bits): len(tables[bits]) for bits in (24, 28, 36)},
        "vendorCount": len(dictionary) - 1,
    }
    files["manifest.json"] = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    return files


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dest", type=Path, default=ROOT / "assets")
    parser.add_argument("--check", action="store_true", help="只检查，不写文件")
    parser.add_argument("--source-file", type=Path, help="使用已下载的 manuf.gz，避免重复请求上游")
    args = parser.parse_args()
    raw = args.source_file.read_bytes() if args.source_file else download()
    if len(raw) > MAX_GZIP:
        raise ValueError("OUI 压缩文件超过大小限制")
    generated = generate(raw)
    target = args.dest / "oui"
    if args.check:
        stale = [name for name, data in generated.items()
                 if not (target / name).is_file() or (target / name).read_bytes() != data]
        if stale:
            raise SystemExit("OUI 数据不是最新上游内容：" + ", ".join(stale))
        print("OUI 数据与当前上游一致")
        return
    target.mkdir(parents=True, exist_ok=True)
    for name, data in generated.items():
        temporary = target / (name + ".tmp")
        temporary.write_bytes(data)
        temporary.replace(target / name)
    counts = json.loads(generated["manifest.json"])["counts"]
    print("OUI 数据已更新：" + ", ".join("%s=%d" % (bits, counts[bits]) for bits in ("24", "28", "36")))


if __name__ == "__main__":
    main()
