#!/usr/bin/env python3
"""Download the frida-server build that matches a connected Android device.

Uses only the Python standard library. The resulting binary is placed in
host/frida-server-<abi>; the bridge pushes it automatically on the next run.
"""

from __future__ import annotations

import argparse
import lzma
import os
import stat
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

ARCH = {
    "arm64-v8a": "arm64",
    "armeabi-v7a": "arm",
    "armeabi": "arm",
    "x86_64": "x86_64",
    "x86": "x86",
}


def run(args: list[str]) -> str:
    result = subprocess.run(args, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode != 0:
        raise RuntimeError(result.stdout.strip() or f"command failed: {args[0]}")
    return result.stdout


def adb_devices(adb: str) -> list[str]:
    out = run([adb, "devices", "-l"])
    devices: list[str] = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    devices.sort(key=lambda item: (":" in item, item))
    return devices


def frida_version(explicit: str) -> str:
    if explicit:
        return explicit
    try:
        return run(["frida", "--version"]).strip().splitlines()[0]
    except Exception:
        pass
    try:
        import frida  # type: ignore

        return str(frida.__version__)
    except Exception as exc:
        raise RuntimeError("não foi possível descobrir a versão do Frida; use --version") from exc


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device", default="auto", help="serial ADB (padrão: primeiro online)")
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"))
    parser.add_argument("--version", default="", help="versão do Frida (padrão: frida --version)")
    parser.add_argument("--output", default="", help="arquivo de saída")
    args = parser.parse_args()

    try:
        version = frida_version(args.version)
        devices = adb_devices(args.adb) if args.device in ("auto", "") else [args.device]
        if not devices:
            raise RuntimeError("nenhum dispositivo ADB online")
        device = devices[0]
        abi = run([args.adb, "-s", device, "shell", "getprop", "ro.product.cpu.abi"]).strip()
        if abi not in ARCH:
            raise RuntimeError(f"ABI não suportada: {abi!r}")
        arch = ARCH[abi]
        name = f"frida-server-{version}-android-{arch}.xz"
        url = f"https://github.com/frida/frida/releases/download/{version}/{name}"
        out = Path(args.output) if args.output else Path(__file__).resolve().parent.parent / "host" / f"frida-server-{abi}"
        print(f"device:  {device} ({abi})")
        print(f"frida:   {version}")
        print(f"url:     {url}")
        with urllib.request.urlopen(url, timeout=60) as response:
            packed = response.read()
        print(f"download: {len(packed) / (1024 * 1024):.1f} MiB")
        raw = lzma.decompress(packed)
        out.write_bytes(raw)
        out.chmod(out.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
        print(f"salvo:   {out} ({len(raw) / (1024 * 1024):.1f} MiB)")
        print("O bridge envia esse binário automaticamente quando o dispositivo não tiver frida-server.")
        return 0
    except urllib.error.HTTPError as exc:
        print(f"download falhou: HTTP {exc.code}. Confira a versão do Frida e o asset {name}.", file=sys.stderr)
        return 1
    except Exception as exc:
        print(f"[fetch-frida-server] {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
