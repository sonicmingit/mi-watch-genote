"""One-use, locally bound credential transfer shared by the Windows UI and protocol checks."""

import hashlib
import hmac
import json
import secrets
import socket
import ssl
import struct
import subprocess
import tempfile
import threading
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID


COMPONENT = "cn.sonic.watchnote/.PairingActivity"
PACKAGE = COMPONENT.split("/", 1)[0]
PROTOCOL = 1
SESSION_SECONDS = 150
MAX_FRAME = 8192
STATUSES = {"verified", "configured", "rejected", "unavailable", "storage_error"}
ADB_FLAGS = getattr(subprocess, "CREATE_NO_WINDOW", 0)


class PairingError(Exception):
    pass


def adb(adb_path, *args, timeout=8):
    try:
        return subprocess.run(
            (adb_path, *args), capture_output=True, encoding="utf-8", errors="replace",
            timeout=timeout, creationflags=ADB_FLAGS, check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise PairingError("ADB 无法运行或设备响应超时。") from error


def list_devices(adb_path):
    result = adb(adb_path, "devices", "-l")
    if result.returncode:
        raise PairingError("无法读取 ADB 设备列表。")
    devices = []
    for line in result.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            model = next((part[6:] for part in parts[2:] if part.startswith("model:")), "Android")
            devices.append((parts[0], model))
    return devices


def _read_exact(stream, count, deadline):
    payload = bytearray()
    while len(payload) < count:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError
        stream.settimeout(remaining)
        chunk = stream.recv(count - len(payload))
        if not chunk:
            raise EOFError
        payload.extend(chunk)
    return payload


def _receive(stream, deadline):
    size, = struct.unpack("!I", _read_exact(stream, 4, deadline))
    if not 0 < size <= MAX_FRAME:
        raise ValueError("frame size")
    message = json.loads(_read_exact(stream, size, deadline))
    if not isinstance(message, dict) or message.get("protocol") != PROTOCOL:
        raise ValueError("protocol")
    return message


def _send(stream, message):
    payload = json.dumps(message, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(payload) > MAX_FRAME:
        raise ValueError("frame size")
    stream.sendall(struct.pack("!I", len(payload)) + payload)


def _temporary_tls():
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Watch Note Setup")])
    now = datetime.now(timezone.utc)
    cert = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(hours=1)).not_valid_after(now + timedelta(hours=1))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    with tempfile.TemporaryDirectory(prefix="watchnote-tls-") as directory:
        cert_path = Path(directory, "cert.pem")
        key_path = Path(directory, "key.pem")
        passphrase = secrets.token_bytes(32)
        cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        key_path.write_bytes(key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.BestAvailableEncryption(passphrase),
        ))
        context.load_cert_chain(cert_path, key_path, password=passphrase)
    return context, cert.fingerprint(hashes.SHA256()).hex()


class PairingSession:
    def __init__(self):
        self.nonce = secrets.token_hex(32)
        self.code = hashlib.sha256(bytes.fromhex(self.nonce)).hexdigest()[:8].upper()
        self.cancelled = threading.Event()
        self.claimed = threading.Event()
        self.claim_lock = threading.Lock()
        self.deadline = time.monotonic() + SESSION_SECONDS
        self.tls, self.fingerprint = _temporary_tls()
        self.listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            self.listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            self.listener.bind(("127.0.0.1", 0))
            self.listener.listen(3)
            self.listener.settimeout(0.4)
        except OSError:
            self.listener.close()
            raise
        self.port = self.listener.getsockname()[1]

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.listener.close()

    def cancel(self):
        with self.claim_lock:
            if self.claimed.is_set():
                return False
            self.cancelled.set()
            return True

    def _valid_receipt(self, receipt, credentials):
        results = receipt.get("results")
        return (
            receipt.get("kind") == "result" and isinstance(results, dict)
            and results.keys() == credentials.keys()
            and all(isinstance(value, str) and value in STATUSES for value in results.values())
        )

    def serve(self, credentials, on_claim):
        while not self.cancelled.is_set() and time.monotonic() < self.deadline:
            try:
                connection, _ = self.listener.accept()
            except socket.timeout:
                continue
            with connection:
                connection.settimeout(3)
                try:
                    with self.tls.wrap_socket(connection, server_side=True) as stream:
                        hello = _receive(stream, min(self.deadline, time.monotonic() + 3))
                        nonce = hello.get("nonce")
                        if not isinstance(nonce, str) or not hmac.compare_digest(nonce.encode(), self.nonce.encode()):
                            continue
                        if hello.get("kind") == "cancel":
                            raise PairingError("手表已取消配置。")
                        if hello.get("kind") != "receive":
                            continue
                        with self.claim_lock:
                            if self.cancelled.is_set() or time.monotonic() >= self.deadline:
                                break
                            self.claimed.set()
                        on_claim()
                        stream.settimeout(30)
                        _send(stream, {"protocol": PROTOCOL, "credentials": credentials})
                        receipt = _receive(stream, time.monotonic() + 30)
                        if not self._valid_receipt(receipt, credentials):
                            raise PairingError("回执无效，请查看手表上的配置状态。")
                        return receipt["results"]
                except (OSError, EOFError, ValueError):
                    if self.claimed.is_set():
                        raise PairingError("未确认保存结果，请查看手表上的配置状态。") from None
        if self.cancelled.is_set():
            raise PairingError("电脑已取消配置。")
        raise PairingError("配对已超时，请重新发起。")


def provision(adb_path, serial, model, credentials, on_session, on_claim):
    state = adb(adb_path, "-s", serial, "get-state")
    product = adb(adb_path, "-s", serial, "shell", "getprop", "ro.product.model")
    actual_model = product.stdout.strip().replace(" ", "_")
    if (state.returncode or state.stdout.strip() != "device" or product.returncode or not actual_model
            or (model != "Android" and actual_model != model)):
        raise PairingError("设备已断开或设备型号发生变化，请刷新后重新选择。")
    installed = adb(adb_path, "-s", serial, "shell", "pm", "path", PACKAGE)
    if installed.returncode or not installed.stdout.startswith("package:"):
        raise PairingError("该设备尚未安装手表速记配置版 APK。")

    with PairingSession() as session:
        on_session(session)
        if session.cancelled.is_set():
            raise PairingError("电脑已取消配置。")
        target = f"tcp:{session.port}"
        reversed_port = adb(adb_path, "-s", serial, "reverse", "--no-rebind", "tcp:0", target)
        if reversed_port.returncode:
            raise PairingError("无法建立 ADB 端口映射，请检查手表的调试连接。")
        remote = reversed_port.stdout.strip()
        if not remote.isascii() or not remote.isdecimal() or not 1024 <= int(remote) <= 65535:
            # Recover the mapping from adb if a compatible client returned no port number.
            mappings = adb(adb_path, "-s", serial, "reverse", "--list")
            remote = next((parts[-2][4:] for line in mappings.stdout.splitlines()
                           if len(parts := line.split()) >= 2 and parts[-1] == target
                           and parts[-2].startswith("tcp:")), "")
        if not remote.isascii() or not remote.isdecimal() or not 1024 <= int(remote) <= 65535:
            raise PairingError("ADB 未返回该连接的端口，请检查 reverse 支持。")
        try:
            if session.cancelled.is_set():
                raise PairingError("电脑已取消配置。")
            launched = adb(
                adb_path, "-s", serial, "shell", "am", "start", "-W", "-n", COMPONENT,
                "--ei", "port", remote, "--es", "pin", session.fingerprint,
                "--es", "nonce", session.nonce, "--es", "services", ",".join(sorted(credentials)),
            )
            if launched.returncode or "Status: ok" not in launched.stdout:
                raise PairingError("无法打开手表确认页，请检查安装版本和设备解锁状态。")
            return session.serve(credentials, on_claim)
        finally:
            try:
                mappings = adb(adb_path, "-s", serial, "reverse", "--list", timeout=4)
                if any(line.split()[-2:] == [f"tcp:{remote}", target] for line in mappings.stdout.splitlines()):
                    adb(adb_path, "-s", serial, "reverse", "--remove", f"tcp:{remote}", timeout=4)
            except PairingError:
                pass
