"""Runs the adapter against a Python stand-in for the Android app with a simulated Flipper behind it."""

import asyncio
import hmac
import socket
import threading

import pytest
from flipper_zero_mcp.ble import CHAR_FLOW_CONTROL_UUID, CHAR_FROM_FLIPPER_UUID, CHAR_TO_FLIPPER_UUID
from flipper_zero_mcp.errors import FlipperDisconnected
from flipper_zero_mcp.testing.fake_ble import FakeBlePeripheral
from mcp import Client

import flipper_bridge_mcp as bridge


class FakeApp:
    """Does what the Android app does: login, then bytes to and from the Flipper with flow control."""

    def __init__(self, peripheral, token="secret", write_delay=0.0):
        self.peripheral, self.token, self.write_delay = peripheral, token, write_delay
        self.loop = asyncio.new_event_loop()
        sock = socket.socket()
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 2048)  # small, like in the app
        sock.bind(("127.0.0.1", 0))
        self.port = sock.getsockname()[1]
        self.loop.run_until_complete(asyncio.start_server(self.handle, sock=sock, limit=1024))
        threading.Thread(target=self.loop.run_forever, daemon=True).start()

    async def handle(self, reader, writer):
        writer.write(b"nonce\n")
        if (await reader.readline()).strip().decode() != hmac.new(self.token.encode(), b"nonce", "sha256").hexdigest():
            writer.write(b"ERR wrong token\n")
            return writer.close()
        credits, refilled = 0, asyncio.Event()

        def on_credit(_sender, data):
            nonlocal credits
            credits = int.from_bytes(data, "big")
            refilled.set()

        ble = self.peripheral.client_factory(self.peripheral.address, lambda _client: writer.close())
        await ble.connect()
        await ble.start_notify(CHAR_FROM_FLIPPER_UUID, lambda _sender, data: writer.write(bytes(data)))
        await ble.start_notify(CHAR_FLOW_CONTROL_UUID, on_credit)
        await asyncio.sleep(0.2)
        credits = credits or int.from_bytes(await ble.read_gatt_char(CHAR_FLOW_CONTROL_UUID), "big")
        writer.write(b"OK\n")
        try:
            while data := await reader.read(1024):
                while data:
                    while not credits:
                        refilled.clear()
                        await refilled.wait()
                    n = min(len(data), credits, ble.mtu_size - 3)
                    credits -= n
                    await asyncio.sleep(self.write_delay)
                    await ble.write_gatt_char(CHAR_TO_FLIPPER_UUID, data[:n], response=True)
                    data = data[n:]
        except Exception:
            pass
        await ble.disconnect()
        writer.close()


@pytest.fixture
def peripheral():
    with FakeBlePeripheral() as fake:
        yield fake


@pytest.fixture
def app(peripheral, tmp_path, monkeypatch):
    token_file = tmp_path / "token"
    token_file.write_text("secret\n")
    monkeypatch.setattr(bridge, "TOKEN_FILE", token_file)
    fake = FakeApp(peripheral)
    monkeypatch.setattr(bridge, "PORT", fake.port)
    return fake


def test_hmac_matches_the_kotlin_side():
    assert hmac.new(b"secret", b"nonce", "sha256").hexdigest() == "042df25f9d1981866dfcab8bce6f4e3721168616b0a02d94a879c29e9f710b58"


def test_check(app, capsys):
    bridge.check()
    out = capsys.readouterr().out
    assert "1. Bluetooth connection: OK" in out and "2. Device info: OK" in out


def test_wrong_token(app):
    bridge.TOKEN_FILE.write_text("guess")
    with pytest.raises(FlipperDisconnected, match="wrong token"):
        bridge.open_device()


def test_app_not_running(app, monkeypatch):
    monkeypatch.setattr(bridge, "PORT", 1)
    with pytest.raises(FlipperDisconnected, match="tap Start"):
        bridge.open_device()


def test_large_file_and_reconnect(app, peripheral):
    data = bytes(range(256)) * 80
    for _ in range(2):
        device = bridge.open_device()
        try:
            device.storage_write("/ext/test.bin", data)
            assert device.storage_read("/ext/test.bin") == data
        finally:
            device.close()
    assert not peripheral.overruns


def test_slow_bluetooth_holds_the_writer_back(app):
    """The server must see a slow link while sending, or it times out waiting for the reply."""
    app.write_delay = 0.05
    device = bridge.open_device()
    try:
        device.transport.default_timeout = 2.0
        device.storage_write("/ext/test.bin", bytes(40_000))  # about 5 s on this link
    finally:
        device.close()


def test_link_loss(app, peripheral):
    device = bridge.open_device()
    try:
        peripheral.drop_link()
        with pytest.raises(FlipperDisconnected):
            device.device_info()
    finally:
        device.close()


def test_mcp_tool_call(app):
    async def run():
        async with Client(bridge.make_server()) as client:
            return await client.call_tool("device_info", {})

    result = asyncio.run(run())
    assert not result.is_error, result
