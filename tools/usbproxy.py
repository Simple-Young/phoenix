#!/usr/bin/env python3
"""把接在电脑上的全志 FEL / FES 设备（1f3a:efe8）的一对 bulk 端点通过 TCP 暴露出来，
让电脑上的 JVM 直接跑 Phoneix 的烧录代码（RealBoardTest）。

    python3 -I usbproxy.py [端口，默认 8787]

每行一条命令，每条命令一行应答：
    OPEN                     找到设备并占用接口；设备不在回 ERR not found
    PRESENT                  设备此刻在不在：OK 1 / OK 0
    W <timeout_ms> <hex>     写入；OK <字节数>，超时 ERR timeout，设备没了 ERR no device
    R <timeout_ms> <maxlen>  读；OK <hex>，没读到 EMPTY，设备没了 ERR no device
    CLOSE                    释放接口
    Q                        退出

所有传输的首包都会记到 stderr，便于和 App 的帧日志对照。
"""
import socket
import sys
import threading
import time

import usb.core
import usb.util

VID, PID = 0x1f3a, 0xefe8


def is_timeout(error):
    text = str(error).lower()
    return "timeout" in text or "timed out" in text or error.errno == 110 or error.backend_errno == -7


def is_gone(error):
    text = str(error).lower()
    return "no device" in text or "such device" in text or error.errno == 19 or error.backend_errno == -4


class Board:
    def __init__(self):
        self.dev = None
        self.out = None
        self.into = None
        self.number = None

    def open(self):
        self.close()
        dev = usb.core.find(idVendor=VID, idProduct=PID)
        if dev is None:
            raise RuntimeError("not found")
        config = dev.get_active_configuration()
        interface = config[(0, 0)]
        endpoints = list(interface)
        out = next((e for e in endpoints if usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_OUT), None)
        into = next((e for e in endpoints if usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_IN), None)
        if out is None or into is None:
            raise RuntimeError("no bulk endpoints")
        if dev.is_kernel_driver_active(interface.bInterfaceNumber):
            dev.detach_kernel_driver(interface.bInterfaceNumber)
        usb.util.claim_interface(dev, interface.bInterfaceNumber)
        self.dev, self.out, self.into, self.number = dev, out, into, interface.bInterfaceNumber
        note(f"opened: speed={dev.speed} OUT {out.bEndpointAddress:#04x} IN {into.bEndpointAddress:#04x} maxpacket={out.wMaxPacketSize}")
        return f"OK {dev.speed} {out.wMaxPacketSize}"

    def present(self):
        return usb.core.find(idVendor=VID, idProduct=PID) is not None

    def close(self):
        if self.dev is not None:
            try:
                usb.util.release_interface(self.dev, self.number)
            except Exception as e:  # noqa: BLE001
                note(f"release: {e}")
            self.dev = self.out = self.into = None

    def write(self, data, timeout_ms):
        try:
            note(f"W {len(data):>6}  {data[:28].hex()}{'…' if len(data) > 28 else ''}")
            return f"OK {self.out.write(data, timeout_ms)}"
        except usb.core.USBError as e:
            if is_timeout(e):
                note(f"W timed out after {timeout_ms} ms")
                return "ERR timeout"
            if is_gone(e):
                note("W device gone")
                return "ERR no device"
            note(f"W error {e}")
            return f"ERR {e}"

    def read(self, maxlen, timeout_ms):
        try:
            data = bytes(self.into.read(maxlen, timeout_ms))
        except usb.core.USBError as e:
            if is_timeout(e):
                return "EMPTY"
            if is_gone(e):
                note("R device gone")
                return "ERR no device"
            note(f"R error {e}")
            return f"ERR {e}"
        note(f"R {len(data):>6}  {data[:28].hex()}{'…' if len(data) > 28 else ''}")
        return f"OK {data.hex()}" if data else "EMPTY"


t0 = time.monotonic()


def note(text):
    print(f"[{time.monotonic() - t0:8.3f}s] {text}", file=sys.stderr, flush=True)


def serve(connection, board):
    reader = connection.makefile("r", encoding="ascii")
    writer = connection.makefile("w", encoding="ascii")
    for line in reader:
        line = line.strip()
        if not line:
            continue
        parts = line.split(" ", 2)
        try:
            if parts[0] == "OPEN":
                reply = board.open()
            elif parts[0] == "PRESENT":
                reply = "OK 1" if board.present() else "OK 0"
            elif parts[0] == "W":
                reply = board.write(bytes.fromhex(parts[2]), int(parts[1]))
            elif parts[0] == "R":
                reply = board.read(int(parts[2]), int(parts[1]))
            elif parts[0] == "CLOSE":
                board.close()
                reply = "OK"
            elif parts[0] == "Q":
                break
            else:
                reply = "ERR unknown command"
        except Exception as e:  # noqa: BLE001
            note(f"error: {e}")
            reply = f"ERR {e}"
        writer.write(reply + "\n")
        writer.flush()
    board.close()
    connection.close()


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8787
    # 不让 pyusb 在对象回收时顺手改动设备的配置
    usb.util.dispose_resources = lambda *a, **k: None
    board = Board()
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", port))
    server.listen(1)
    note(f"listening on 127.0.0.1:{port}; board present: {board.present()}")
    while True:
        connection, _ = server.accept()
        note("client connected")
        threading.Thread(target=serve, args=(connection, board), daemon=True).start()


if __name__ == "__main__":
    main()
