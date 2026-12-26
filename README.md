# flipper-bt-bridge

Claude Code in Termux controls a Flipper Zero over Bluetooth. No PC needed, no root needed.

```
Claude Code -> MCP server (proot container) -> 127.0.0.1:8765 + token -> Flipper Bridge app -> Bluetooth -> Flipper
```

Needs Android 12+, [Termux](https://f-droid.org/packages/com.termux/) with Claude Code, and a Flipper Zero.

## Setup

### 1. Pair the Flipper
1. Flipper: **Settings > Bluetooth > ON**.
2. Close the official Flipper app on the phone and disconnect it. The Flipper accepts one connection.
3. Phone: **Settings > Bluetooth > Pair new device**, pick the Flipper, type the code it shows.
   Already paired with the official app? Then skip this.

### 2. Install the app
1. In the phone's browser, sign in to GitHub and open this repo's **Actions** tab.
2. Open the newest green **build** run on branch **main** and download **flipper-bridge-apk** under *Artifacts*.
3. Unzip it in the file manager, tap `app-debug.apk` and allow the install.
4. Open **Flipper Bridge** and allow both permissions.
5. Pick your Flipper, tap **Start**, then **Copy token**. The status says "Waiting for Claude".

### 3. Install the MCP server
In Termux:

```sh
pkg update && pkg install git proot-distro
cd ~ && git clone https://github.com/combustion-robotics/flipper-bt-bridge
proot-distro install --name flipper python:3.13-slim
proot-distro login --shared-home flipper -- pip install -r /root/flipper-bt-bridge/adapter/requirements.txt
```

The container only holds the MCP server. Claude Code stays in Termux.

### 4. Save the token
Run this, paste the token, press Enter (nothing is shown while you paste):

```sh
read -rs T && (umask 077; echo "$T" > ~/.flipper-bridge-token); unset T
```

### 5. Test the connection

```sh
proot-distro login --shared-home flipper -- python /root/flipper-bt-bridge/adapter/flipper_bridge_mcp.py --check
```

Expected:

```
1. Bluetooth connection: OK
2. Device info: OK (<name>, firmware <version>)
```

### 6. Add it to Claude Code

```sh
claude mcp add --scope user flipper -- proot-distro login --shared-home flipper -- python /root/flipper-bt-bridge/adapter/flipper_bridge_mcp.py
```

Start `claude`, check that `/mcp` lists **flipper** as connected, then ask: *"Show my Flipper's device info."*

## Daily use
1. Flipper Bluetooth on, official Flipper app closed.
2. Open **Flipper Bridge**, tap **Start**.
3. In Termux run `termux-wake-lock`, then `claude`. The wake lock keeps it working with the screen off.

The app connects to the Flipper when Claude first uses it and disconnects when Claude exits.

## Problems

| Problem | Fix |
|---|---|
| the Flipper Bridge app is not running | Open the app, tap **Start** |
| wrong token | Tap **Copy token** and repeat step 4 |
| another client is connected | Close other Claude sessions that use the Flipper. After an aborted connection, wait a minute |
| no answer from the Flipper | Flipper Bluetooth on? Official app closed? No Bluetooth remote app open on the Flipper? |
| subscribe, status ... | Forget the Flipper in Android settings and pair it again |
| `/mcp` shows a timeout | Start Claude with `MCP_TIMEOUT=60000 claude` |
| the app stops in the background | Set its battery use to **Unrestricted** in Android settings |
| an app update does not install | Uninstall the old one first, then repeat step 4 (new token) |

## Limits
- Bluetooth has no Flipper CLI, so `cli_run`, `nfc_cli` and `subghz_tx_file` do not work.
  On Momentum this means no Sub-GHz transmit.
- File transfers are much slower than over USB.

## Security
- The port is only reachable from the phone itself, and only with the token. The token is never sent
  over the connection, only a one-time proof of it.
- The token is in the app's private storage and in `~/.flipper-bridge-token`. Nothing secret is in this repo.
- To get a new token, clear the app's data in Android settings and repeat step 4.

## Credits
GPL-3.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE).
- [Flipper-Zero-MCP](https://github.com/Cir0cuit/Flipper-Zero-MCP) (GPL-3.0): the MCP server
- [Flipper Android App](https://github.com/flipperdevices/Flipper-Android-App) (MIT): Bluetooth reference
