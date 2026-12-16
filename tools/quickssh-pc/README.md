# QuickSSH PC Bridge (`quickssh-pc` & `quickssh-mcp`)

Zero-dependency Python 3 bridge allowing desktop terminals and AI Agents (Antigravity, Codex, Claude Code, OpenCode, Cursor) to view and edit QuickSSH configurations on your Android phone automatically.

## Automatic Transport Priority

Every command tries channels in order (override with `--via adb|ssh|jump`):

1. **USB / Wireless ADB (`adb forward`)** — zero IP drift, works even when the phone is on cellular data, and auto-launches QuickSSH if the gateway is stopped.
2. **LAN Built-in SSH (`8025`) + mDNS (`_quickssh._tcp.local.`)** — automatically discovers the phone's current LAN IP when DHCP changes it.
3. **Jump Host Reverse Tunnel (`ssh -J`)** — reaches the phone from another network via a QuickSSH resident `REMOTE` tunnel.

## First-Time Pairing (No Manual Token / Key Copy)

1. Open QuickSSH on your phone -> **Settings** -> **PC Agent Pairing & Background** -> tap **Pair New Computer (6-digit Code)**.
2. Run on your computer:

```powershell
quickssh-pc pair <6-digit-code>
```

   - If router AP isolation blocks mDNS, pass `--host <phone-ip>:<pair-port>` (shown on the phone card).
   - If connected over USB/Wireless ADB, pass `--adb-port <pair-port>`.
3. Tap **Allow** on the phone confirmation dialog. Your PC's SSH public key is installed into QuickSSH's `authorized_keys`, the gateway + built-in SSH server are enabled, and the bearer token is saved locally to `~/.config/quickssh-pc/config.json`.

## Common Commands

```powershell
quickssh-pc discover                              # Scan ADB devices & LAN mDNS phones
quickssh-pc status                                # Probe active channel & phone gateway
quickssh-pc tree                                  # List folders / servers / workspaces / tunnels
quickssh-pc add-tunnel gpu-box/train 8888 --name jupyter
quickssh-pc import-ssh-config --filter "gpu*"     # Dry-run preview from ~/.ssh/config
quickssh-pc import-ssh-config --filter "gpu*" --apply
quickssh-pc call servers/create '{"name":"dev","host":"10.0.0.8","username":"ubuntu"}'
quickssh-pc export ws.json
quickssh-pc apply ws.json --dry-run
quickssh-pc apply ws.json
```

## Register as a Local stdio MCP Server

Point any MCP client at `quickssh-mcp.cmd` (or `python D:/D_disk/Code/QuickSSH/tools/quickssh-pc/quickssh_mcp.py`):

```json
{
  "mcpServers": {
    "quickssh-phone": {
      "command": "quickssh-mcp.cmd",
      "args": []
    }
  }
}
```
