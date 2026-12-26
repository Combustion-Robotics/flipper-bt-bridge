# Design: Flipper Bluetooth bridge

**Goal:** Claude Code in Termux controls a Flipper Zero over Bluetooth, with no PC at runtime.

```
Claude Code (Termux) -> MCP server + adapter (proot container) -> 127.0.0.1:8765 -> Android app -> BLE -> Flipper
```

**Rules:** simple, no extra features. No tokens, keys or Bluetooth addresses in git. GPL-3.0.

## Approaches
- **Chosen:** plug an adapter into the unmodified upstream MCP server, pinned to one commit.
- Fork the server: more code to maintain, no benefit.
- Native Termux install of the server: `pydantic-core` has no Termux package and must be compiled.

## TCP protocol
1. App sends a random nonce (hex) and a newline.
2. Client sends `HMAC-SHA256(token, nonce)` (hex) and a newline. The token itself is never sent, so
   another app squatting on the port cannot steal it.
3. App opens the BLE link, then sends `OK` or `ERR <reason>` and a newline.
4. Raw Flipper RPC bytes in both directions until either side closes.

One client at a time. One TCP connection is one BLE connection, so every client gets a fresh RPC
session. The app does the BLE flow control; small socket buffers pass the back-pressure on.

## Tests
Adapter against a fake Flipper, app server on the JVM, then on the phone: BLE connect, device info, MCP.
