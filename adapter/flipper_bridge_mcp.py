"""Flipper Zero MCP server that talks to the Flipper through the Flipper Bridge Android app.

Runs the unmodified Flipper-Zero-MCP server (GPL-3.0, github.com/Cir0cuit/Flipper-Zero-MCP) and
gives its Bluetooth transport a TCP connection in place of a Bluetooth one.

Usage: flipper_bridge_mcp.py          run the MCP server (stdio)
       flipper_bridge_mcp.py --check  test the connection and exit
"""

import asyncio
import hmac
import logging
import os
import socket
import sys
from pathlib import Path

from flipper_zero_mcp.ble import CHAR_FLOW_CONTROL_UUID, CHAR_FROM_FLIPPER_UUID, CHAR_TO_FLIPPER_UUID
from flipper_zero_mcp.device import FlipperDevice
from flipper_zero_mcp.errors import FlipperError, FlipperUnsupported
from flipper_zero_mcp.server import BleBackend, create_server

PORT = 8765
TOKEN_FILE = Path.home() / ".flipper-bridge-token"
NO_ADDRESS = "00:00:00:00:00:00"  # the app knows the real one, the server only wants some value
UNLIMITED = b"\x7f\xff\xff\xff"  # the app does the real flow control


class BridgeClient:
    """The part of bleak's BleakClient that the server uses, over the app's TCP port."""

    mtu_size = 414

    def __init__(self, _address, on_disconnect):
        self._on_disconnect = on_disconnect
        self._callbacks = {}
        self._reader = self._writer = self._task = None

    async def connect(self):
        try:
            token = TOKEN_FILE.read_text().strip()
        except OSError:
            raise ConnectionError(f"cannot read the token file {TOKEN_FILE}") from None
        sock = socket.socket()
        sock.setblocking(False)
        # Small buffer, so writes wait for Bluetooth and the server's timeouts stay right.
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 2048)
        try:
            await asyncio.get_running_loop().sock_connect(sock, ("127.0.0.1", PORT))
        except OSError:
            sock.close()
            raise ConnectionError("the Flipper Bridge app is not running: open it and tap Start") from None
        self._reader, self._writer = await asyncio.open_connection(sock=sock)
        self._writer.transport.set_write_buffer_limits(0)
        nonce = (await self._reader.readline()).strip()
        self._writer.write(hmac.new(token.encode(), nonce, "sha256").hexdigest().encode() + b"\n")
        reply = (await self._reader.readline()).decode(errors="replace").strip()
        if reply != "OK":
            await self.disconnect()
            raise ConnectionError(reply.removeprefix("ERR ") or "the Flipper Bridge app closed the connection")

    async def disconnect(self):
        if self._task:
            self._task.cancel()
        if self._writer:
            self._writer.close()

    async def start_notify(self, uuid, callback):
        self._callbacks[uuid] = callback
        if uuid == CHAR_FROM_FLIPPER_UUID:
            self._task = asyncio.create_task(self._read_loop(callback))

    async def read_gatt_char(self, uuid):
        if uuid != CHAR_FLOW_CONTROL_UUID:
            raise FlipperUnsupported("not available through the bridge app")
        return UNLIMITED

    async def write_gatt_char(self, uuid, data, response=True):
        if uuid != CHAR_TO_FLIPPER_UUID:
            return  # only used to reset a broken link; the disconnect that follows does that too
        self._writer.write(data)
        await self._writer.drain()
        self._callbacks[CHAR_FLOW_CONTROL_UUID](None, UNLIMITED)

    async def _read_loop(self, callback):
        try:
            while data := await self._reader.read(4096):
                callback(None, data)
        except OSError:
            pass
        self._on_disconnect(self)


def open_device(_address=NO_ADDRESS):
    # The app tries for up to about 50 s.
    return FlipperDevice.open_ble(NO_ADDRESS, client_factory=BridgeClient, connect_timeout=60)


def _use_app(*_args):
    raise FlipperUnsupported("not needed here: pair in Android settings and pick the Flipper in the bridge app")


def make_server():
    os.environ["FLIPPER_ZERO_TRANSPORT"] = "ble"
    os.environ["FLIPPER_ZERO_BLE_ADDRESS"] = NO_ADDRESS
    return create_server(ble=BleBackend(open=open_device, scan=_use_app, pair=_use_app, unpair=_use_app))


def check():
    try:
        device = open_device()
        print("1. Bluetooth connection: OK")
        try:
            info = device.device_info()
        finally:
            device.close()
    except FlipperError as exc:
        sys.exit(f"FAILED: {exc}")
    print(f"2. Device info: OK ({info.get('hardware_name')}, firmware {info.get('firmware_version')})")


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        check()
    else:
        logging.basicConfig(level=logging.WARNING, stream=sys.stderr)
        make_server().run()
