#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Fetch or re-verify IPCalcDuo GeoLite packs using only Python stdlib."""

import argparse
import hashlib
import http.client
import io
import json
import re
import shutil
import sys
import time
import zipfile
from pathlib import Path
from urllib.parse import urljoin, urlsplit

MANIFEST_URL = (
    "https://github.com/MagicGlassChan/ipcalcduo.GeoLite.mmdb/"
    "releases/download/data-latest/manifest.json"
)
PACKAGE_URL_PREFIX = (
    "https://github.com/MagicGlassChan/ipcalcduo.GeoLite.mmdb/"
    "releases/download/data-latest/"
)
ALLOWED_HOSTS = {"github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"}
EXPECTED_FILES = {
    "geo/country.bin", "geo/cn.bin", "geo/asn.bin", "geo/asnorg.bin",
    "geo/dict-country.txt", "geo/dict-cnregion.txt", "geo/dict-cncity.txt", "geo/dict-org.txt",
}
HEX64 = re.compile(r"^[0-9a-f]{64}$")
VERSION = re.compile(r"^[0-9A-Za-z._-]{1,64}$")
USER_AGENT = "IPCalcDuo-Build/1.9 (+https://github.com/MagicGlassChan)"
MAX_MANIFEST = 64 * 1024
MAX_PACKAGE = 16 * 1024 * 1024
MAX_FILE = 8 * 1024 * 1024


def open_https(url):
    for _ in range(6):
        parts = urlsplit(url)
        if (parts.scheme.lower() != "https" or parts.hostname not in ALLOWED_HOSTS
                or parts.port not in (None, 443) or parts.username is not None):
            raise ValueError("Untrusted download URL or redirect: " + url)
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
                raise RuntimeError("Redirect without Location")
            url = urljoin(url, location)
            continue
        if response.status != 200:
            response.close()
            connection.close()
            raise RuntimeError("HTTP %d for %s" % (response.status, url))
        return connection, response
    raise RuntimeError("Too many redirects")


def download(url, limit):
    connection, response = open_https(url)
    deadline = time.monotonic() + 120
    chunks = []
    total = 0
    try:
        while True:
            if time.monotonic() > deadline:
                raise TimeoutError("Download deadline exceeded")
            chunk = response.read(min(65536, limit + 1 - total))
            if not chunk:
                break
            total += len(chunk)
            if total > limit:
                raise RuntimeError("Download exceeds size limit")
            chunks.append(chunk)
    finally:
        response.close()
        connection.close()
    return b"".join(chunks)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def latest_epoch(manifest):
    sources = manifest.get("sources") or {}
    return max(int((sources.get("city") or {}).get("buildEpoch", 0)),
               int((sources.get("asn") or {}).get("buildEpoch", 0)))


def validate_manifest(raw):
    manifest = json.loads(raw.decode("utf-8"))
    if manifest.get("schemaVersion") != 1:
        raise ValueError("Unsupported schemaVersion")
    if not VERSION.fullmatch(str(manifest.get("version", ""))):
        raise ValueError("Invalid data version")
    package = manifest.get("package") or {}
    if not str(package.get("url", "")).startswith(PACKAGE_URL_PREFIX):
        raise ValueError("Unexpected package URL")
    if package.get("file") != package.get("url", "")[len(PACKAGE_URL_PREFIX):]:
        raise ValueError("Package file and URL do not match")
    if not re.fullmatch(r"data-[0-9A-Za-z._-]+\.zip", str(package.get("file", ""))):
        raise ValueError("Invalid package file name")
    if not isinstance(package.get("size"), int) or not 0 < package["size"] <= MAX_PACKAGE:
        raise ValueError("Invalid package size")
    if not HEX64.fullmatch(str(package.get("sha256", ""))):
        raise ValueError("Invalid package SHA-256")
    files = manifest.get("files")
    if not isinstance(files, list) or len(files) != len(EXPECTED_FILES):
        raise ValueError("Unexpected file count")
    paths = set()
    for item in files:
        path = item.get("path")
        if path not in EXPECTED_FILES or path in paths:
            raise ValueError("Unexpected or duplicate package entry: " + str(path))
        paths.add(path)
        if not isinstance(item.get("size"), int) or not 0 < item["size"] <= MAX_FILE:
            raise ValueError("Invalid file size: " + path)
        if not HEX64.fullmatch(str(item.get("sha256", ""))):
            raise ValueError("Invalid file SHA-256: " + path)
    if paths != EXPECTED_FILES or latest_epoch(manifest) <= 0:
        raise ValueError("Package files or source build times are incomplete")
    return manifest


def copy_entry(archive, info, target, expected_size):
    digest = hashlib.sha256()
    total = 0
    with archive.open(info, "r") as source, open(target, "wb") as output:
        while True:
            chunk = source.read(min(65536, expected_size + 1 - total))
            if not chunk:
                break
            total += len(chunk)
            if total > expected_size or total > MAX_FILE:
                raise ValueError("Extracted file exceeds size limit")
            output.write(chunk)
            digest.update(chunk)
    return total, digest.hexdigest()


def validate_directory(directory):
    raw = (directory / "manifest.json").read_bytes()
    if len(raw) > MAX_MANIFEST:
        raise ValueError("Local manifest is too large")
    manifest = validate_manifest(raw)
    for item in manifest["files"]:
        path = directory / item["path"][len("geo/"):]
        if not path.is_file() or path.stat().st_size != item["size"]:
            raise ValueError("Local file size mismatch: " + item["path"])
        if sha256_file(path) != item["sha256"]:
            raise ValueError("Local file SHA-256 mismatch: " + item["path"])
    return manifest


def install_verified(manifest, manifest_raw, package_data, destination):
    package = manifest["package"]
    if len(package_data) != package["size"] or sha256(package_data) != package["sha256"]:
        raise ValueError("Package size or SHA-256 mismatch")
    staging = destination / ".geo-staging"
    previous = destination / ".geo-previous"
    final = destination / "geo"
    for path in (staging, previous):
        if path.exists():
            shutil.rmtree(path)
    staging.mkdir(parents=True)
    try:
        with zipfile.ZipFile(io.BytesIO(package_data)) as archive:
            names = archive.namelist()
            if len(names) != len(EXPECTED_FILES) or set(names) != EXPECTED_FILES:
                raise ValueError("Unexpected or duplicate ZIP entries")
            for item in manifest["files"]:
                path = item["path"]
                info = archive.getinfo(path)
                if info.is_dir() or info.file_size != item["size"]:
                    raise ValueError("ZIP entry metadata mismatch: " + path)
                size, digest = copy_entry(archive, info, staging / path[len("geo/"):], item["size"])
                if size != item["size"] or digest != item["sha256"]:
                    raise ValueError("File verification failed: " + path)
        (staging / "manifest.json").write_bytes(manifest_raw)
        validate_directory(staging)
        if final.exists():
            final.rename(previous)
        try:
            staging.rename(final)
        except Exception:
            if previous.exists() and not final.exists():
                previous.rename(final)
            raise
        if previous.exists():
            shutil.rmtree(previous)
    finally:
        if staging.exists():
            shutil.rmtree(staging)
    return final / "manifest.json"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dest", type=Path, required=True)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    if args.verify_only:
        manifest = validate_directory(args.dest / "geo")
        print("Local GeoLite verification passed: " + manifest["version"])
        return
    manifest_raw = download(MANIFEST_URL, MAX_MANIFEST)
    manifest = validate_manifest(manifest_raw)
    package_data = download(manifest["package"]["url"], MAX_PACKAGE)
    manifest_path = install_verified(manifest, manifest_raw, package_data, args.dest)
    print("GeoLite data version: " + manifest["version"])
    print("Package SHA-256: " + manifest["package"]["sha256"])
    print("Verified files: " + str(len(EXPECTED_FILES)))
    print("Manifest: " + str(manifest_path))


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print("GeoLite update failed: " + str(exc), file=sys.stderr)
        sys.exit(1)
