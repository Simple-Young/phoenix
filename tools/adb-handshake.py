#!/usr/bin/env python3
"""把 Phoneix AdbClient 的握手原样对着板子跑一遍（电脑上验证用）。

和 App 完全一样的字节与时序：先读 0.6 秒；每轮发一帧 CNXN（24 字节的头和 28 字节的负载分两次 USB 传输）
再听 3 秒，最长 30 秒；连上后发 OPEN reboot:efex（头和负载也分开）。

    python3 -I tools/adb-handshake.py            # 握手并发 reboot:efex
    python3 -I tools/adb-handshake.py --no-reboot  # 只握手

运行前把 adb server 停掉（adb kill-server），不然接口被它占着。
"""
import struct
import sys
import time

import usb.core
import usb.util

CNXN, AUTH, OPEN, OKAY, CLSE, WRTE = 0x4E584E43, 0x48545541, 0x4E45504F, 0x59414B4F, 0x45534C43, 0x45545257
A_VERSION = 0x01000001
MAX_PAYLOAD = 256 * 1024
IDENTITY = b"host::features=shell_v2,cmd\0"
NAMES = {CNXN: "CNXN", AUTH: "AUTH", OPEN: "OPEN", OKAY: "OKAY", CLSE: "CLSE", WRTE: "WRTE"}

t0 = time.monotonic()


def log(text):
    print(f"[{time.monotonic() - t0:6.2f}s] {text}", flush=True)


# 对方的协议版本：握手之前按自己的算；0x01000001 起只有 CNXN / AUTH 带校验和，更老的设备每条都带
peer_version = [A_VERSION]


def header(command, arg0, arg1, payload):
    check = sum(payload) & 0xFFFFFFFF if command in (CNXN, AUTH) or peer_version[0] < 0x01000001 else 0
    return struct.pack("<6I", command, arg0, arg1, len(payload), check, command ^ 0xFFFFFFFF)


def is_timeout(error):
    text = str(error).lower()
    return "timeout" in text or "timed out" in text or error.errno == 110 or error.backend_errno == -7


def main():
    reboot = "--no-reboot" not in sys.argv
    device = interface = None
    for candidate in usb.core.find(find_all=True):
        try:
            config = candidate.get_active_configuration()
        except Exception as e:  # noqa: BLE001
            log(f"读配置失败 {candidate.idVendor:04x}:{candidate.idProduct:04x}: {e}")
            continue
        for itf in config:
            if (itf.bInterfaceClass, itf.bInterfaceSubClass, itf.bInterfaceProtocol) == (0xFF, 0x42, 0x01):
                device, interface = candidate, itf
    if device is None:
        sys.exit("没找到 ADB 接口的设备")

    number = interface.bInterfaceNumber
    if device.is_kernel_driver_active(number):
        device.detach_kernel_driver(number)
    usb.util.claim_interface(device, number)
    out = usb.util.find_descriptor(interface, custom_match=lambda e: usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_OUT)
    into = usb.util.find_descriptor(interface, custom_match=lambda e: usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_IN)
    log(f"设备 {device.idVendor:04x}:{device.idProduct:04x} 接口 {number} IN {into.bEndpointAddress:#04x} OUT {out.bEndpointAddress:#04x} speed={device.speed}")

    buffer = bytearray()

    def send(command, arg0, arg1, payload):
        out.write(header(command, arg0, arg1, payload), 2000)
        if payload:
            out.write(payload, 2000)

    def read_message(deadline):
        """一条完整消息；到 deadline 没有就返回 None；设备掉了抛 USBError"""
        while True:
            if len(buffer) >= 24:
                command, arg0, arg1, length, check, magic = struct.unpack_from("<6I", buffer, 0)
                if magic != command ^ 0xFFFFFFFF:
                    raise RuntimeError(f"数据流错乱: {bytes(buffer[:24]).hex()}")
                if len(buffer) >= 24 + length:
                    payload = bytes(buffer[24:24 + length])
                    del buffer[:24 + length]
                    return command, arg0, arg1, payload
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            try:
                data = bytes(into.read(4096, int(min(remaining, 2.0) * 1000)))
            except usb.core.USBError as e:
                if is_timeout(e):
                    continue
                raise
            if data:
                buffer.extend(data)

    # 刚连上先读一小会儿
    m = read_message(time.monotonic() + 0.6)
    if m:
        log(f"先读到 {NAMES.get(m[0], hex(m[0]))} arg0={m[1]} arg1={m[2]} 负载={m[3][:80]!r}")
    else:
        log("先读 0.6 秒：没有数据（正常）")

    deadline = time.monotonic() + 30
    connected = None
    attempts = 0
    while time.monotonic() < deadline and connected is None:
        attempts += 1
        try:
            send(CNXN, A_VERSION, MAX_PAYLOAD, IDENTITY)
            log(f"-> CNXN #{attempts}（头 24 字节、负载 28 字节分两次写）")
        except usb.core.USBError as e:
            log(f"CNXN 写入失败: {e}")
        until = min(time.monotonic() + 3, deadline)
        while time.monotonic() < until:
            m = read_message(until)
            if m is None:
                log("   这 3 秒没有应答")
                break
            log(f"<- {NAMES.get(m[0], hex(m[0]))} arg0={m[1]} arg1={m[2]} 负载={m[3][:120]!r}")
            if m[0] == CNXN:
                connected = m
                break
            if m[0] == AUTH:
                log("设备要求授权：这块板子的 adbd 需要 RSA 认证")
                return
    if connected is None:
        log("30 秒内设备没有回 CNXN")
        return
    peer_version[0] = connected[1]
    log(f"连上了：version={connected[1]:#x} maxdata={connected[2]} 身份={connected[3]!r}")

    if not reboot:
        return
    try:
        send(OPEN, 1, 0, b"reboot:efex\0")
        log("-> OPEN reboot:efex（头、负载分两次写）")
    except usb.core.USBError as e:
        log(f"OPEN 写入失败: {e}")
        return
    deadline = time.monotonic() + 3
    while time.monotonic() < deadline:
        try:
            m = read_message(deadline)
        except usb.core.USBError as e:
            log(f"读的时候设备断开了（{e.__class__.__name__}）：多半已经在重启")
            return
        except RuntimeError as e:
            log(f"数据流错乱：{e}")
            return
        if m is None:
            log("3 秒内没有应答：算已发出（设备应该正在重启）")
            return
        log(f"<- {NAMES.get(m[0], hex(m[0]))} arg0={m[1]} arg1={m[2]} 负载={m[3][:120]!r}")
        if m[0] == OKAY and m[2] == 1:
            try:
                send(CLSE, 1, m[1], b"")
            except usb.core.USBError as e:
                log(f"回 CLSE 失败（设备可能已经在重启）: {e}")
            log("设备应答 OKAY：reboot:efex 已接受")
            return
        if m[0] == CLSE and m[2] == 1:
            log("设备回了 CLSE：没有 reboot 服务或拒绝了命令")
            return


if __name__ == "__main__":
    try:
        main()
    finally:
        # 不让 pyusb 在退出时顺手发 SET_CONFIGURATION（那会复位接口）
        usb.util.dispose_resources = lambda *a, **k: None
