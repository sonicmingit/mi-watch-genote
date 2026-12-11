"""Windows setup window for the first configuration and key rotation."""

import queue
import re
import shutil
import threading
import tkinter as tk
from tkinter import ttk

try:
    from pairing import PairingError, list_devices, provision
except ModuleNotFoundError as error:
    if error.name != "cryptography":
        raise
    raise SystemExit("缺少 cryptography。请先按 README 安装 desktop/requirements.txt。") from None


SERVICES = {
    "getnote": ("得到大脑", (("client_id", "Client ID", False), ("api_key", "API Key", True))),
    "xfyun": ("讯飞录音文件转写", (
        ("app_id", "App ID", False), ("api_key", "API Key", True), ("api_secret", "API Secret / secretKey", True),
    )),
}
STATUS_TEXT = {
    "verified": "已保存，已验证",
    "configured": "已保存，等待首次转写验证",
    "rejected": "凭据或权限校验失败，原配置保留",
    "unavailable": "手表暂无法验证服务，原配置保留",
    "storage_error": "手表存储失败，请检查手表",
}


class ConfigureWindow:
    def __init__(self, root):
        self.root = root
        self.adb_path = shutil.which("adb")
        self.events = queue.Queue()
        self.devices = []
        self.entries = {}
        self.session = None
        self.cancel_requested = threading.Event()
        self.busy = False
        self.closing = False

        root.title("手表速记 · API 配置")
        root.minsize(520, 500)
        root.protocol("WM_DELETE_WINDOW", self.close)
        body = ttk.Frame(root, padding=20)
        body.pack(fill="both", expand=True)
        body.columnconfigure(0, weight=1)
        ttk.Label(body, text="手表速记 · API 配置", font=("Microsoft YaHei UI", 16, "bold")).grid(sticky="w")
        ttk.Label(body, text="填写想更新的服务，然后在手表上核对配对码并确认。", wraplength=470).grid(sticky="w", pady=(4, 14))

        device_row = ttk.Frame(body)
        device_row.grid(sticky="ew", pady=(0, 10))
        device_row.columnconfigure(0, weight=1)
        self.device = ttk.Combobox(device_row, state="readonly")
        self.device.grid(row=0, column=0, sticky="ew")
        self.refresh = ttk.Button(device_row, text="刷新设备", command=self.refresh_devices)
        self.refresh.grid(row=0, column=1, padx=(8, 0))

        for service, (label, fields) in SERVICES.items():
            group = ttk.LabelFrame(body, text=label, padding=10)
            group.grid(sticky="ew", pady=4)
            group.columnconfigure(1, weight=1)
            for row, (name, title, masked) in enumerate(fields):
                ttk.Label(group, text=title).grid(row=row, column=0, sticky="w", padx=(0, 12), pady=3)
                entry = ttk.Entry(group, show="●" if masked else "")
                entry.grid(row=row, column=1, sticky="ew", pady=3)
                self.entries[service, name] = entry

        buttons = ttk.Frame(body)
        buttons.grid(sticky="ew", pady=(12, 0))
        self.send = ttk.Button(buttons, text="开始配对", command=self.start)
        self.send.pack(side="left")
        self.cancel = ttk.Button(buttons, text="取消配对", command=self.cancel_pairing, state="disabled")
        self.cancel.pack(side="left", padx=(8, 0))

        self.code = ttk.Label(body, font=("Consolas", 18, "bold"))
        self.code.grid(sticky="w", pady=(10, 0))
        self.status = ttk.Label(body, text="", wraplength=470, justify="left")
        self.status.grid(sticky="w", pady=(5, 0))
        self.root.after(50, self.read_events)
        self.refresh_devices()

    def set_busy(self, busy):
        self.busy = busy
        self.send.configure(state="disabled" if busy or not self.devices else "normal")
        self.refresh.configure(state="disabled" if busy else "normal")
        self.device.configure(state="disabled" if busy else "readonly")
        self.cancel.configure(state="normal" if busy else "disabled")
        for entry in self.entries.values():
            entry.configure(state="disabled" if busy else "normal")

    def collect_credentials(self):
        values = {}
        for service, (label, fields) in SERVICES.items():
            credentials = {name: self.entries[service, name].get().strip() for name, _, _ in fields}
            if not any(credentials.values()):
                continue
            if not all(re.fullmatch(r"[!-~]{1,512}", value) for value in credentials.values()):
                raise PairingError(f"请完整填写 {label} 的字段，凭据内不能有空格或换行。")
            values[service] = credentials
        if not values:
            raise PairingError("请至少填写一项服务。")
        return values

    def refresh_devices(self):
        if not self.adb_path:
            self.status.configure(text="没有找到 ADB，请将 Android Platform Tools 加入 PATH 后重新打开。")
            self.send.configure(state="disabled")
            return
        self.refresh.configure(state="disabled")
        self.send.configure(state="disabled")
        self.status.configure(text="正在读取已授权的 ADB 设备…")

        def run():
            try:
                self.events.put(("devices", list_devices(self.adb_path)))
            except PairingError as error:
                self.events.put(("devices_error", str(error)))

        threading.Thread(target=run, daemon=True).start()

    def start(self):
        index = self.device.current()
        if not 0 <= index < len(self.devices):
            self.status.configure(text="请选择要配置的手表。")
            return
        try:
            credentials = self.collect_credentials()
        except PairingError as error:
            self.status.configure(text=str(error))
            return
        serial, model = self.devices[index]
        self.cancel_requested.clear()
        for entry in self.entries.values():
            entry.delete(0, "end")
        self.set_busy(True)
        self.status.configure(text="正在连接所选手表…")

        def on_session(session):
            self.session = session
            if self.cancel_requested.is_set():
                session.cancel()
            self.events.put(("pairing", session.code))

        def run():
            try:
                results = provision(self.adb_path, serial, model, credentials, on_session,
                                    lambda: self.events.put(("claimed", None)))
                self.events.put(("done", "\n".join(
                    f"{SERVICES[service][0]}：{STATUS_TEXT[status]}" for service, status in results.items()
                )))
            except PairingError as error:
                self.events.put(("done", str(error)))
            except Exception:
                self.events.put(("done", "配置工具无法完成连接，请检查 Python 依赖和手表状态。"))
            finally:
                credentials.clear()
                self.session = None

        threading.Thread(target=run).start()

    def cancel_pairing(self):
        session = self.session
        if session is not None and not session.cancel():
            self.status.configure(text="手表正在保存并返回结果。")
            return
        self.cancel_requested.set()
        self.cancel.configure(state="disabled")
        self.status.configure(text="正在关闭本次配对…")

    def close(self):
        if self.busy:
            self.closing = True
            self.cancel_pairing()
        else:
            self.root.destroy()

    def read_events(self):
        while not self.events.empty():
            name, value = self.events.get_nowait()
            if name == "devices":
                self.devices = value
                self.device.configure(values=[f"{model} · {serial}" for serial, model in value])
                self.device.set("")
                if len(value) == 1:
                    self.device.current(0)
                self.set_busy(False)
                self.status.configure(text="选择要配置的手表。" if value else "未发现已授权设备。请连接手表并允许 ADB 调试。")
            elif name == "devices_error":
                self.devices = []
                self.device.configure(values=[])
                self.device.set("")
                self.set_busy(False)
                self.status.configure(text=value)
            elif name == "pairing" and not self.cancel_requested.is_set():
                self.code.configure(text=f"配对码  {value[:4]}  {value[4:]}")
                self.status.configure(text="请核对手表上的配对码，在手表上点「确认」。")
            elif name == "claimed":
                self.cancel.configure(state="disabled")
                self.status.configure(text="手表已确认，正在校验并保存凭据。")
            elif name == "done":
                self.set_busy(False)
                self.code.configure(text="")
                self.status.configure(text=value)
                if self.closing:
                    self.root.destroy()
                    return
        self.root.after(50, self.read_events)


if __name__ == "__main__":
    app = tk.Tk()
    ConfigureWindow(app)
    app.mainloop()
