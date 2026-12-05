#!/usr/bin/env python3
"""Attach the live Play Billing query to packages selected in Plan Probe."""

from __future__ import annotations

import argparse
import base64
import json
import os
import queue
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Any

try:
    import frida  # type: ignore[import-not-found]
except ImportError:
    frida = None


PACKAGE_RE = re.compile(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+\Z")
PRODUCT_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,99}\Z")
APP_PACKAGE = "com.kilocode.planprobe"
RESULT_ACTION = f"{APP_PACKAGE}.LIVE_RESULT"
REMOTE_FRIDA = "/data/local/tmp/frida-server"
REMOTE_MODULE = "/data/local/tmp/module.apk"


def run(args: list[str], *, timeout: int = 20, check: bool = True) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(args, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
    if check and result.returncode != 0:
        raise RuntimeError(result.stdout.strip() or f"command exited {result.returncode}: {args[0]}")
    return result


class Bridge:
    def __init__(self, options: argparse.Namespace) -> None:
        self.options = options
        self.adb = [options.adb, "-s", options.device]
        self.frida_cli = options.frida
        self.template = Path(options.template).read_text(encoding="utf-8")
        self.active: dict[str, Any] | None = None
        self.lines: queue.Queue[str] = queue.Queue()
        self.logcat: subprocess.Popen[str] | None = None
        self.frida_device: Any = None

    def vprint(self, message: str) -> None:
        if self.options.verbose:
            print(f"[bridge:debug] {message}", flush=True)

    def ensure_device(self) -> None:
        if ":" in self.options.device:
            run([self.options.adb, "connect", self.options.device], check=False)
        state = run(self.adb + ["get-state"]).stdout.strip()
        if state != "device":
            raise RuntimeError(f"ADB device is not online: {self.options.device} ({state})")
        run(self.adb + ["forward", "--remove", "tcp:27043"], check=False)
        run(self.adb + ["forward", "tcp:27043", "tcp:27042"])
        server_pid = run(self.adb + ["shell", "pidof", "frida-server"], check=False).stdout.strip()
        if not server_pid:
            server_exists = run(self.adb + ["shell", "test", "-x", REMOTE_FRIDA], check=False).returncode == 0
            if not server_exists:
                raise RuntimeError(f"frida-server not found or not executable at {REMOTE_FRIDA}")
            run(self.adb + ["shell", "su", "-c", f"{REMOTE_FRIDA} -D"], timeout=15)
            for _ in range(20):
                time.sleep(0.25)
                server_pid = run(self.adb + ["shell", "pidof", "frida-server"], check=False).stdout.strip()
                if server_pid:
                    break
            if not server_pid:
                raise RuntimeError("frida-server did not start with root privileges")
        module_exists = run(self.adb + ["shell", "test", "-r", REMOTE_MODULE], check=False).returncode == 0
        if not module_exists:
            raise RuntimeError(f"Billing module is missing at {REMOTE_MODULE}")

        mode = "python-api" if frida is not None else f"cli:{self.frida_cli}"
        if frida is not None:
            self.frida_device = frida.get_device_manager().add_remote_device("127.0.0.1:27043")
        print(
            f"[bridge] device={self.options.device} frida-server pid={server_pid} mode={mode}; listening",
            flush=True,
        )

    def start_logcat(self) -> None:
        self.logcat = subprocess.Popen(
            self.adb + ["logcat", "-T", "1", "-v", "raw", "-s", "PlanProbeBridge:I", "PlanProbeLive:I", "*:S"],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            bufsize=1,
        )
        assert self.logcat.stdout is not None
        threading.Thread(target=self._read_logcat, daemon=True).start()

    def _read_logcat(self) -> None:
        assert self.logcat is not None and self.logcat.stdout is not None
        for line in self.logcat.stdout:
            self.lines.put(line.rstrip())

    def decode_request(self, line: str) -> dict[str, Any] | None:
        marker = "REQUEST:"
        index = line.find(marker)
        if index < 0:
            return None
        encoded = line[index + len(marker):].strip().split()[0]
        try:
            raw = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4))
            request = json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise RuntimeError(f"invalid app request: {exc}") from exc
        mode = str(request.get("mode", "query"))
        package = str(request.get("packageName", ""))
        request_id = str(request.get("requestId", ""))
        ids = request.get("productIds") or []
        query_inapp = bool(request.get("queryInapp", True))
        passive_capture = bool(request.get("passiveCapture", False))
        target_product = str(request.get("targetProduct", ""))
        target_type = str(request.get("targetType", "subs"))
        target_base_plan = str(request.get("targetBasePlan", ""))
        target_offer_id = str(request.get("targetOfferId", ""))
        if not PACKAGE_RE.fullmatch(package):
            raise RuntimeError(f"invalid package name in app request: {package!r}")
        if not request_id or not isinstance(ids, list):
            raise RuntimeError("request has no requestId or valid productIds list")
        clean_ids = list(dict.fromkeys(str(item) for item in ids if PRODUCT_RE.fullmatch(str(item))))[:100]
        if mode == "launch":
            if not PRODUCT_RE.fullmatch(target_product):
                raise RuntimeError("launch request has invalid targetProduct")
        elif not clean_ids and not passive_capture:
            raise RuntimeError("request contains no valid product IDs and passiveCapture is disabled")
        return {
            "mode": mode,
            "requestId": request_id,
            "packageName": package,
            "productIds": clean_ids,
            "queryInapp": query_inapp,
            "passiveCapture": passive_capture,
            "targetProduct": target_product,
            "targetType": target_type,
            "targetBasePlan": target_base_plan,
            "targetOfferId": target_offer_id,
        }

    def target_pid(self, package: str) -> str:
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            ps_out = run(self.adb + ["shell", "ps", "-A", "-o", "PID,NAME"], check=False).stdout
            for raw_line in ps_out.splitlines():
                parts = raw_line.strip().split()
                if len(parts) == 2 and parts[0].isdigit() and parts[1] == package:
                    return parts[0]
            output = run(self.adb + ["shell", "pidof", package], check=False).stdout.strip()
            if output:
                return output.split()[0]
            time.sleep(0.25)
        raise RuntimeError(f"target process did not start: {package}")

    def save_result_if_configured(self, payload: dict[str, Any]) -> None:
        if not self.options.out_dir:
            return
        out_dir = Path(self.options.out_dir)
        out_dir.mkdir(parents=True, exist_ok=True)
        pkg = str(payload.get("packageName", "unknown")).replace("/", "_")
        req = str(payload.get("requestId", "unknown"))[:8]
        out_file = out_dir / f"{pkg}-{req}.json"
        out_file.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
        self.vprint(f"saved result to {out_file}")

    def attach(self, request: dict[str, Any]) -> None:
        package = str(request["packageName"])
        pid = self.target_pid(package)
        config = dict(request)
        config["moduleApk"] = REMOTE_MODULE
        script_source = self.template.replace("__PLANPROBE_CONFIG__", json.dumps(config, separators=(",", ":")))

        if self.frida_device is not None:
            session = self.frida_device.attach(int(pid))
            script = session.create_script(script_source)

            def on_message(message: dict[str, Any], _data: Any) -> None:
                mtype = message.get("type")
                if mtype == "send":
                    body = message.get("payload")
                    if isinstance(body, dict):
                        kind = body.get("type")
                        if kind == "planprobe_result":
                            payload = body.get("payload")
                            if isinstance(payload, dict):
                                self.save_result_if_configured(payload)
                                self.vprint(
                                    f"received result via RPC: products={len(payload.get('products', []))} "
                                    f"captured={len(payload.get('capturedIds', []))}"
                                )
                        elif kind == "planprobe_done":
                            self.lines.put(f"QUERY_DONE:{request['requestId']}")
                elif mtype == "error":
                    desc = message.get("description") or str(message)
                    self.vprint(f"frida script error: {desc}")
                    if self.active and self.active["request"]["requestId"] == request["requestId"]:
                        self.send_error(request, f"Erro no script Frida: {desc}")
                        self.complete(str(request["requestId"]))

            script.on("message", on_message)
            script.load()
            self.active = {
                "request": request,
                "mode": "api",
                "session": session,
                "script": script,
                "started": time.monotonic(),
            }
        else:
            js_file = tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".js", prefix="planprobe-", delete=False)
            js_file.write(script_source)
            js_file.close()
            log_file = tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".log", prefix="planprobe-frida-", delete=False)
            log_path = log_file.name
            log_file.close()
            command = [self.frida_cli, "-H", "127.0.0.1:27043", "-p", pid, "-l", js_file.name]
            process = subprocess.Popen(
                command,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=open(log_path, "a", encoding="utf-8"),
            )
            self.active = {
                "request": request,
                "mode": "cli",
                "process": process,
                "started": time.monotonic(),
                "js": js_file.name,
                "log": log_path,
            }

        print(
            f"[bridge] injected query into {package} pid={pid}; ids={len(request['productIds'])} "
            f"passive={request['passiveCapture']} inapp={request['queryInapp']}",
            flush=True,
        )

    def send_error(self, request: dict[str, Any], message: str) -> None:
        result = {
            "requestId": request.get("requestId", ""),
            "packageName": request.get("packageName", ""),
            "error": message,
            "responseCode": -1,
            "products": [],
            "capturedIds": [],
            "batchErrors": [],
            "unreturnedIds": request.get("productIds", []),
        }
        encoded = base64.b64encode(json.dumps(result, ensure_ascii=False).encode("utf-8")).decode("ascii")
        run(
            self.adb + [
                "shell", "am", "broadcast", "-n", f"{APP_PACKAGE}/.LiveResultReceiver",
                "-a", RESULT_ACTION, "--es", "result_b64", encoded,
            ],
            check=False,
        )
        run(self.adb + ["shell", "am", "start", "-n", f"{APP_PACKAGE}/.ScannerActivity"], check=False)
        print(f"[bridge] query failed: {message}", file=sys.stderr, flush=True)

    def complete(self, request_id: str) -> None:
        if not self.active:
            return
        request = self.active["request"]
        if request_id != request["requestId"]:
            return
        if self.active.get("mode") == "api":
            for attr, method in (("script", "unload"), ("session", "detach")):
                obj = self.active.get(attr)
                if obj is not None:
                    try:
                        getattr(obj, method)()
                    except Exception:
                        pass
        else:
            process = self.active["process"]
            if process.poll() is None:
                process.terminate()
            for key in ("js", "log"):
                try:
                    os.unlink(str(self.active[key]))
                except OSError:
                    pass
        print(f"[bridge] query finished for {request['packageName']}", flush=True)
        self.active = None

    def poll_active(self) -> None:
        if not self.active:
            return
        request = self.active["request"]
        if time.monotonic() - float(self.active["started"]) > 90:
            self.send_error(request, "Timeout esperando a resposta do Google Play Billing.")
            self.complete(str(request["requestId"]))
            return
        if self.active.get("mode") == "cli":
            process = self.active["process"]
            if process.poll() is not None:
                log_path = str(self.active["log"])
                try:
                    details = Path(log_path).read_text(encoding="utf-8", errors="replace")[-1800:].strip()
                except OSError:
                    details = ""
                self.send_error(request, "Frida encerrou antes da resposta." + (" " + details if details else ""))
                self.complete(str(request["requestId"]))

    def run(self) -> None:
        self.ensure_device()
        self.start_logcat()
        try:
            while True:
                self.poll_active()
                try:
                    line = self.lines.get(timeout=0.5)
                except queue.Empty:
                    continue
                done = re.search(r"QUERY_DONE:([A-Za-z0-9_-]+)", line)
                if done:
                    self.complete(done.group(1))
                    continue
                if "REQUEST:" not in line:
                    continue
                request = None
                try:
                    request = self.decode_request(line)
                    if request is None:
                        continue
                    if self.active:
                        self.send_error(request, "Outra consulta ainda está em andamento.")
                        continue
                    self.attach(request)
                except Exception as exc:
                    request = request or {"requestId": "", "packageName": "", "productIds": []}
                    self.send_error(request, str(exc))
        except KeyboardInterrupt:
            print("\n[bridge] stopping", flush=True)
        finally:
            if self.active:
                self.complete(str(self.active["request"]["requestId"]))
            if self.logcat and self.logcat.poll() is None:
                self.logcat.terminate()


def default_frida_cli() -> str:
    env_frida = os.environ.get("FRIDA")
    if env_frida:
        return env_frida
    in_path = shutil.which("frida")
    if in_path:
        return in_path
    return str(Path.home() / "google/work/venv/bin/frida")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Wait for Plan Probe selections and query live Play Billing offers via Frida.")
    parser.add_argument("--device", default=os.environ.get("PLANPROBE_DEVICE", "192.168.240.112:5555"),
                        help="ADB serial (default: PLANPROBE_DEVICE or Waydroid 192.168.240.112:5555)")
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"), help="adb executable")
    parser.add_argument("--frida", default=default_frida_cli(), help="Frida CLI executable (fallback if frida python pkg is absent)")
    parser.add_argument("--template", default=str(Path(__file__).with_name("query-live.template.js")),
                        help="Frida JavaScript template")
    parser.add_argument("--out-dir", default=os.environ.get("PLANPROBE_OUT_DIR", ""),
                        help="Optional directory to save JSON results on the host")
    parser.add_argument("--verbose", action="store_true", help="Enable verbose bridge logging")
    return parser.parse_args()


def main() -> int:
    options = parse_args()
    if not shutil.which(options.adb):
        print(f"adb not found: {options.adb}", file=sys.stderr)
        return 2
    if frida is None and not Path(options.frida).is_file() and not shutil.which(options.frida):
        print(f"frida Python module not found and frida CLI not found: {options.frida}", file=sys.stderr)
        return 2
    try:
        Bridge(options).run()
    except Exception as exc:
        print(f"[bridge] {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
