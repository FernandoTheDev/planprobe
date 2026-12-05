#!/usr/bin/env python3
"""Plan Probe host bridge.

Watches the app's logcat request channel, attaches Frida to the selected target
process, loads the Billing module and forwards the resulting JSON back to the
device. Works with USB phones, rooted emulators (Waydroid, AVD, Genymotion,
BlueStacks) and network ADB devices.
"""

from __future__ import annotations

import argparse
import base64
import json
import logging
import os
import queue
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Any

try:  # The Python API is preferred; the CLI is a supported fallback.
    import frida  # type: ignore[import-not-found]
except ImportError:  # pragma: no cover - depends on the host install
    frida = None

PACKAGE_RE = re.compile(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+\Z")
PRODUCT_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,99}\Z")
APP_PACKAGE = "com.kilocode.planprobe"
RESULT_ACTION = f"{APP_PACKAGE}.LIVE_RESULT"
REMOTE_FRIDA = "/data/local/tmp/frida-server"
REMOTE_MODULE = "/data/local/tmp/module.apk"
ABI_ALIASES = {
    "arm64-v8a": "arm64",
    "armeabi-v7a": "arm",
    "armeabi": "arm",
    "x86_64": "x86_64",
    "x86": "x86",
}

LOG = logging.getLogger("planprobe")


def creation_flags() -> int:
    return getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0


def run(args: list[str], *, timeout: float = 20, check: bool = True) -> subprocess.CompletedProcess[str]:
    LOG.debug("run: %s", " ".join(args))
    try:
        result = subprocess.run(
            args,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            timeout=timeout,
            creationflags=creation_flags(),
        )
    except FileNotFoundError as exc:
        raise RuntimeError(f"executável não encontrado: {args[0]}") from exc
    except subprocess.TimeoutExpired as exc:
        raise RuntimeError(f"tempo esgotado: {args[0]}") from exc
    if check and result.returncode != 0:
        detail = (result.stdout or "").strip()
        raise RuntimeError(detail or f"{args[0]} saiu com código {result.returncode}")
    return result


def first_line(text: str) -> str:
    for line in text.splitlines():
        line = line.strip()
        if line:
            return line
    return ""


class Bridge:
    def __init__(self, options: argparse.Namespace) -> None:
        self.options = options
        self.device = resolve_device(options)
        self.adb = [options.adb, "-s", self.device]
        self.frida_cli = options.frida
        self.template_path = Path(options.template).expanduser()
        if not self.template_path.is_file():
            raise RuntimeError(f"template Frida não encontrado: {self.template_path}")
        self.template = self.template_path.read_text(encoding="utf-8")
        self.lines: queue.Queue[str] = queue.Queue()
        self.logcat: subprocess.Popen[str] | None = None
        self._seen_lines: set[str] = set()
        self._seen_order: list[str] = []
        self.frida_device: Any = None
        self.active: dict[str, Any] | None = None
        self.stop = threading.Event()
        self.abi = ""

    # ---------------------------------------------------------------- device
    def ensure_device(self) -> None:
        if ":" in self.device and self.options.connect:
            run([self.options.adb, "connect", self.device], check=False)
        state = run(self.adb + ["get-state"], check=False).stdout.strip()
        if state != "device":
            raise RuntimeError(f"dispositivo ADB não está online: {self.device} ({state or 'sem estado'})")

        self.abi = first_line(run(self.adb + ["shell", "getprop", "ro.product.cpu.abi"], check=False).stdout)
        model = first_line(run(self.adb + ["shell", "getprop", "ro.product.model"], check=False).stdout)
        android = first_line(run(self.adb + ["shell", "getprop", "ro.build.version.release"], check=False).stdout)
        LOG.info("dispositivo %s · %s · Android %s · %s", self.device, model or "?", android or "?", self.abi or "?")

        self.ensure_frida_server()
        self.ensure_module()
        run(self.adb + ["forward", "--remove", "tcp:27043"], check=False)
        run(self.adb + ["forward", "tcp:27043", "tcp:27042"])

        if frida is not None:
            try:
                self.frida_device = frida.get_device_manager().add_remote_device("127.0.0.1:27043")
            except Exception as exc:  # pragma: no cover - device dependent
                raise RuntimeError(f"não foi possível abrir o dispositivo Frida: {exc}") from exc
        mode = "python-api" if frida is not None else f"cli:{self.frida_cli}"
        LOG.info("bridge pronto (modo %s); aguardando seleções no app", mode)

    def ensure_frida_server(self) -> None:
        pid = self.remote_pidof("frida-server")
        if pid:
            LOG.info("frida-server já está rodando (pid %s)", pid)
            return
        if not self.remote_file(REMOTE_FRIDA):
            local = self.find_local_frida()
            if local is None:
                raise RuntimeError(
                    "frida-server não está no dispositivo e nenhum binário local foi encontrado.\n"
                    "Baixe o frida-server da sua versão do Frida e coloque em host/frida-server "
                    "ou use --frida-binary <arquivo>."
                )
            LOG.info("enviando %s para %s", local, REMOTE_FRIDA)
            run(self.adb + ["push", str(local), REMOTE_FRIDA])
            self.su(f"chmod 0755 {REMOTE_FRIDA}")

        if not self.try_start_frida():
            raise RuntimeError(
                "frida-server não iniciou. Verifique se o dispositivo tem root "
                "(Magisk/KernelSU/APatch) e se o app pode receber su."
            )
        LOG.info("frida-server iniciado")

    def try_start_frida(self) -> bool:
        commands = [
            (["shell", "su", "-c", f"{REMOTE_FRIDA} -D"], "su"),
            (["shell", REMOTE_FRIDA + " -D"], "shell"),
        ]
        for command, label in commands:
            LOG.debug("tentando iniciar frida-server via %s", label)
            run(self.adb + command, check=False, timeout=15)
            if self.wait_frida(12):
                return True
        LOG.debug("tentando adb root para emuladores")
        run([self.options.adb, "root"], check=False, timeout=15)
        time.sleep(1.5)
        run(self.adb + ["shell", REMOTE_FRIDA + " -D"], check=False, timeout=15)
        return self.wait_frida(12)

    def wait_frida(self, seconds: int) -> bool:
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if self.remote_pidof("frida-server"):
                return True
            time.sleep(0.4)
        return False

    def ensure_module(self) -> None:
        if self.remote_file(REMOTE_MODULE):
            return
        local = self.find_local_module()
        if local is None:
            raise RuntimeError(
                "module.apk não está no dispositivo. Gere com tools/build-module.sh "
                "(ou build.ps1) e passe --module <arquivo>, ou copie build/module.apk para host/."
            )
        LOG.info("enviando %s para %s", local, REMOTE_MODULE)
        run(self.adb + ["push", str(local), REMOTE_MODULE])

    def find_local_frida(self) -> Path | None:
        candidates: list[Path] = []
        if self.options.frida_binary:
            candidates.append(Path(self.options.frida_binary).expanduser())
        env = os.environ.get("FRIDA_SERVER")
        if env:
            candidates.append(Path(env).expanduser())
        here = Path(__file__).resolve().parent
        abi = ABI_ALIASES.get(self.abi, self.abi)
        for name in (f"frida-server-{self.abi}", f"frida-server-{abi}", "frida-server"):
            candidates.append(here / name)
            candidates.append(here.parent / "build" / name)
        for candidate in candidates:
            if candidate.is_file():
                return candidate
        return None

    def find_local_module(self) -> Path | None:
        candidates: list[Path] = []
        if self.options.module:
            candidates.append(Path(self.options.module).expanduser())
        here = Path(__file__).resolve().parent
        candidates.extend([
            here / "module.apk",
            here.parent / "build" / "module.apk",
            here.parent / "module.apk",
        ])
        for candidate in candidates:
            if candidate.is_file():
                return candidate
        return None

    def remote_file(self, path: str) -> bool:
        return run(self.adb + ["shell", "test", "-r", path], check=False).returncode == 0

    def remote_pidof(self, name: str) -> str:
        out = run(self.adb + ["shell", "pidof", name], check=False, timeout=8).stdout.strip()
        if out:
            return out.split()[0]
        ps_out = run(self.adb + ["shell", "ps", "-A"], check=False, timeout=12).stdout
        for line in ps_out.splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[-1] == name and parts[0].isdigit():
                return parts[0]
        return ""

    def su(self, command: str) -> subprocess.CompletedProcess[str]:
        return run(self.adb + ["shell", "su", "-c", command], check=False, timeout=20)

    # ---------------------------------------------------------------- logcat
    def start_logcat(self) -> None:
        # A single long-lived `adb logcat` pipe can silently stall when the
        # device transport blips (common on Waydroid/TCP). Poll a short dump
        # instead and de-duplicate, so the bridge always recovers.
        threading.Thread(target=self._poll_logcat, daemon=True).start()
        LOG.info("escutando requests do app via logcat")

    def _poll_logcat(self) -> None:
        command = self.adb + [
            "logcat", "-d", "-v", "raw", "-t", "400",
            "-s", "PlanProbeBridge:I", "PlanProbeLive:I", "*:S",
        ]
        while not self.stop.is_set():
            try:
                result = subprocess.run(
                    command, text=True, stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL, timeout=8,
                    creationflags=creation_flags(),
                )
            except Exception as exc:
                LOG.debug("logcat poll falhou: %s", exc)
                self.stop.wait(1.0)
                continue
            if result.returncode != 0:
                LOG.debug("logcat poll exit=%s", result.returncode)
            for raw in result.stdout.splitlines():
                line = raw.rstrip()
                if not line or line.startswith("---------"):
                    continue
                if line in self._seen_lines:
                    continue
                self._seen_lines.add(line)
                self._seen_order.append(line)
                if len(self._seen_order) > 4000:
                    old = self._seen_order.pop(0)
                    self._seen_lines.discard(old)
                self.lines.put(line)
            self.stop.wait(0.6)


    # ---------------------------------------------------------------- request
    def decode_request(self, line: str) -> dict[str, Any] | None:
        marker = "REQUEST:"
        index = line.find(marker)
        if index < 0:
            return None
        encoded = line[index + len(marker):].strip().split()
        if not encoded:
            return None
        try:
            raw = base64.urlsafe_b64decode(encoded[0] + "=" * (-len(encoded[0]) % 4))
            request = json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise RuntimeError(f"request inválido do app: {exc}") from exc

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
            raise RuntimeError(f"package inválido no request: {package!r}")
        if not request_id or not isinstance(ids, list):
            raise RuntimeError("request sem requestId ou productIds válidos")
        clean_ids = list(dict.fromkeys(str(item) for item in ids if PRODUCT_RE.fullmatch(str(item))))[:100]
        if mode == "launch":
            if not PRODUCT_RE.fullmatch(target_product):
                raise RuntimeError("request de checkout com targetProduct inválido")
        elif not clean_ids and not passive_capture:
            raise RuntimeError("request sem IDs válidos e com captura passiva desativada")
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
            pid = self.remote_pidof(package)
            if pid:
                return pid
            time.sleep(0.3)
        raise RuntimeError(f"processo alvo não iniciou: {package}")

    def save_result(self, payload: dict[str, Any]) -> None:
        if not self.options.out_dir:
            return
        out_dir = Path(self.options.out_dir).expanduser()
        out_dir.mkdir(parents=True, exist_ok=True)
        pkg = str(payload.get("packageName", "unknown")).replace("/", "_")
        req = str(payload.get("requestId", "unknown"))[:8]
        stamp = time.strftime("%Y%m%d-%H%M%S")
        target = out_dir / f"{pkg}-{req}-{stamp}.json"
        target.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
        LOG.info("resultado salvo em %s", target)

    def attach(self, request: dict[str, Any]) -> None:
        package = str(request["packageName"])
        pid = self.target_pid(package)
        config = dict(request)
        config["moduleApk"] = REMOTE_MODULE
        script_source = self.template.replace("__PLANPROBE_CONFIG__", json.dumps(config, separators=(",", ":")))

        if self.frida_device is not None:
            session = self.frida_device.attach(int(pid))
            script = session.create_script(script_source)
            state = {"got_result": False}

            def on_message(message: dict[str, Any], _data: Any) -> None:
                if message.get("type") == "send":
                    body = message.get("payload")
                    if isinstance(body, dict):
                        kind = body.get("type")
                        if kind == "planprobe_result":
                            payload = body.get("payload")
                            if isinstance(payload, dict):
                                state["got_result"] = True
                                if self.active is not None:
                                    self.active["got_result"] = True
                                self.save_result(payload)
                                LOG.info(
                                    "resultado: %s produto(s), %s ID(s) capturado(s)%s",
                                    len(payload.get("products", [])),
                                    len(payload.get("capturedIds", [])),
                                    f" erro={payload.get('error')}" if payload.get("error") else "",
                                )
                        elif kind == "planprobe_done":
                            self.lines.put(f"QUERY_DONE:{request['requestId']}")
                elif message.get("type") == "error":
                    desc = message.get("description") or str(message)
                    LOG.error("erro no script Frida: %s", desc)
                    if self.active and self.active["request"]["requestId"] == request["requestId"]:
                        self.send_error(request, f"Erro no script Frida: {desc}")
                        self.complete(str(request["requestId"]))

            script.on("message", on_message)

            def on_detached(reason: str, _crash: Any = None) -> None:
                LOG.debug("sessão Frida encerrada: %s", reason)
                if self.active and self.active["request"]["requestId"] == request["requestId"]:
                    if state["got_result"] or self.active.get("got_result"):
                        self.complete(str(request["requestId"]))
                    else:
                        self.send_error(request, f"Sessão Frida encerrada: {reason}")
                        self.complete(str(request["requestId"]))

            try:
                session.on("detached", on_detached)
            except Exception:
                pass
            script.load()
            self.active = {
                "request": request,
                "mode": "api",
                "session": session,
                "script": script,
                "got_result": state["got_result"],
                "started": time.monotonic(),
            }
        else:
            js_file = tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".js",
                                                  prefix="planprobe-", delete=False)
            js_file.write(script_source)
            js_file.close()
            log_file = tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".log",
                                                   prefix="planprobe-frida-", delete=False)
            log_path = log_file.name
            log_file.close()
            command = [self.frida_cli, "-H", "127.0.0.1:27043", "-p", pid, "-l", js_file.name]
            process = subprocess.Popen(
                command,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=open(log_path, "a", encoding="utf-8"),
                creationflags=creation_flags(),
            )
            self.active = {
                "request": request,
                "mode": "cli",
                "process": process,
                "started": time.monotonic(),
                "js": js_file.name,
                "log": log_path,
            }

        LOG.info(
            "injetado em %s pid=%s ids=%s passive=%s inapp=%s",
            package, pid, len(request["productIds"]), request["passiveCapture"], request["queryInapp"],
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
        LOG.error("consulta falhou: %s", message)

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
        LOG.info("consulta concluída para %s", request["packageName"])
        self.active = None

    def poll_active(self) -> None:
        if not self.active:
            return
        request = self.active["request"]
        if time.monotonic() - float(self.active["started"]) > self.options.timeout:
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

    def run(self) -> int:
        self.ensure_device()
        self.start_logcat()
        try:
            while not self.stop.is_set():
                self.poll_active()
                try:
                    line = self.lines.get(timeout=0.5)
                except queue.Empty:
                    continue
                done = re.search(r"QUERY_DONE:([A-Za-z0-9_-]+)", line)
                if done:
                    run(self.adb + ["shell", "am", "start", "-n",
                                    f"{APP_PACKAGE}/.ScannerActivity"], check=False)
                    self.complete(done.group(1))
                    continue
                if "REQUEST:" not in line:
                    continue
                request = None
                try:
                    request = self.decode_request(line)
                    if request is None:
                        continue
                    LOG.info(
                        "request %s: %s (%s ids, passive=%s)",
                        request["mode"], request["packageName"],
                        len(request["productIds"]), request["passiveCapture"],
                    )
                    if self.active:
                        self.send_error(request, "Outra consulta ainda está em andamento.")
                        continue
                    self.attach(request)
                except Exception as exc:  # keep the bridge alive across bad requests
                    if request:
                        self.send_error(request, str(exc))
                    else:
                        LOG.debug("linha de request ignorada: %s", exc)
        finally:
            self.stop.set()
            if self.active:
                self.complete(str(self.active["request"]["requestId"]))
            if self.logcat and self.logcat.poll() is None:
                self.logcat.terminate()
        return 0

    def probe(self) -> None:
        self.ensure_device()
        root = self.su("id").stdout.strip()
        print(f"device:      {self.device}")
        print(f"abi:         {self.abi}")
        print(f"root:        {'uid=0' if 'uid=0' in root else 'não confirmado'}")
        print(f"frida:       {REMOTE_FRIDA} ({'ok' if self.remote_file(REMOTE_FRIDA) else 'ausente'})")
        print(f"frida pid:   {self.remote_pidof('frida-server') or 'parado'}")
        print(f"module:      {REMOTE_MODULE} ({'ok' if self.remote_file(REMOTE_MODULE) else 'ausente'})")
        print(f"template:    {self.template_path}")


def resolve_device(options: argparse.Namespace) -> str:
    requested = (options.device or "").strip()
    if requested and requested.lower() not in ("auto", ""):
        return requested
    out = run([options.adb, "devices", "-l"], check=False).stdout
    devices: list[str] = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    if not devices:
        raise RuntimeError(
            "nenhum dispositivo ADB online. Conecte o celular (USB ou adb connect IP:5555) "
            "e autorize a depuração."
        )
    devices.sort(key=lambda item: (":" in item, item))
    LOG.info("dispositivo auto selecionado: %s", devices[0])
    return devices[0]


def default_frida_cli() -> str:
    return os.environ.get("FRIDA") or shutil.which("frida") or "frida"


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Plan Probe host bridge: injeta a consulta de Play Billing via Frida.",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument("--device", default=os.environ.get("PLANPROBE_DEVICE", "auto"),
                        help="serial ADB, IP:porta ou 'auto' para o primeiro dispositivo online")
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"), help="executável adb")
    parser.add_argument("--frida", default=default_frida_cli(),
                        help="executável frida (fallback quando o módulo Python não está instalado)")
    parser.add_argument("--template", default=str(Path(__file__).with_name("query-live.template.js")),
                        help="template JavaScript do Frida")
    parser.add_argument("--module", default=os.environ.get("PLANPROBE_MODULE", ""),
                        help="APK do módulo Billing (padrão: host/module.apk ou build/module.apk)")
    parser.add_argument("--frida-binary", default=os.environ.get("FRIDA_SERVER_BINARY", ""),
                        help="frida-server local para enviar ao dispositivo se necessário")
    parser.add_argument("--out-dir", default=os.environ.get("PLANPROBE_OUT_DIR", ""),
                        help="diretório opcional para salvar os JSONs no host")
    parser.add_argument("--timeout", type=int, default=90, help="segundos até abortar uma consulta")
    parser.add_argument("--no-connect", dest="connect", action="store_false",
                        help="não tentar adb connect em endereços IP")
    parser.add_argument("--probe", action="store_true",
                        help="checar dispositivo, root, frida e módulo e sair")
    parser.add_argument("--list-devices", action="store_true", help="listar dispositivos ADB e sair")
    parser.add_argument("--verbose", action="store_true", help="log detalhado")
    parser.add_argument("--log-file", default="", help="gravar log em arquivo")
    return parser.parse_args(argv)


def configure_logging(options: argparse.Namespace) -> None:
    level = logging.DEBUG if options.verbose else logging.INFO
    handlers: list[logging.Handler] = [logging.StreamHandler(sys.stdout)]
    if options.log_file:
        handlers.append(logging.FileHandler(options.log_file, encoding="utf-8"))
    logging.basicConfig(
        level=level,
        format="%(asctime)s [%(levelname)s] %(message)s",
        datefmt="%H:%M:%S",
        handlers=handlers,
        force=True,
    )


def main(argv: list[str] | None = None) -> int:
    options = parse_args(argv)
    configure_logging(options)

    if options.list_devices:
        print(run([options.adb, "devices", "-l"], check=False).stdout.strip())
        return 0
    if not shutil.which(options.adb):
        print(f"adb não encontrado: {options.adb}", file=sys.stderr)
        return 2
    if frida is None and not shutil.which(options.frida) and not Path(options.frida).is_file():
        print(
            f"módulo frida ausente e CLI não encontrada: {options.frida}\n"
            "Instale com: pip install frida-tools",
            file=sys.stderr,
        )
        return 2

    try:
        bridge = Bridge(options)
    except Exception as exc:
        print(f"[bridge] {exc}", file=sys.stderr)
        return 1

    if options.probe:
        try:
            bridge.probe()
            return 0
        except Exception as exc:
            print(f"[bridge] {exc}", file=sys.stderr)
            return 1

    def handle_signal(_signum: int, _frame: Any) -> None:
        LOG.info("encerrando…")
        bridge.stop.set()

    signal.signal(signal.SIGINT, handle_signal)
    try:
        signal.signal(signal.SIGTERM, handle_signal)
    except (AttributeError, ValueError):
        pass

    try:
        return bridge.run()
    except Exception as exc:
        LOG.error("%s", exc)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
