#!/usr/bin/env python3
"""
QuickSSH PC stdio MCP server (zero external dependencies, Python 3.9+ stdlib).

Exposes QuickSSH's Android workspace configuration tools to any desktop MCP client
(Antigravity, Claude Code, Codex, OpenCode, Cursor, etc.) while automatically routing
requests over USB/Wireless ADB -> LAN SSH + mDNS -> Jump host reverse tunnel.
"""

from __future__ import annotations

import json
import sys
import urllib.parse
from dataclasses import asdict
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from quickssh_pc import (
    bridge_api_call,
    build_workspace_document_from_ssh_config,
    discover_mdns,
    find_adb,
    list_adb_devices,
    load_config,
    open_bridge_channel,
    parse_ssh_config,
    probe_bridge_status,
    run_pairing,
)

SERVER_VERSION = "1.0.0"
SUPPORTED_PROTOCOL_VERSIONS = ("2025-03-26", "2024-11-05")

TOOLS: List[Dict[str, Any]] = [
    {
        "name": "quickssh_pc_discover",
        "description": "Discover Android phones running QuickSSH via USB/Wireless ADB and LAN mDNS (_quickssh._tcp.local.).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "timeout": {"type": "number", "description": "mDNS discovery timeout in seconds (default 2.5)"}
            },
        },
    },
    {
        "name": "quickssh_pc_status",
        "description": "Probe the best available transport (ADB -> LAN SSH+mDNS -> Jump tunnel) and check QuickSSH gateway status on the phone.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "via": {"type": "string", "enum": ["auto", "adb", "ssh", "jump"], "description": "Optional transport override"}
            },
        },
    },
    {
        "name": "quickssh_pc_pair",
        "description": "Pair this computer with QuickSSH using the 6-digit code displayed in QuickSSH Settings. Installs this PC's SSH public key and saves the bridge token after the user taps Allow on the phone.",
        "inputSchema": {
            "type": "object",
            "required": ["code"],
            "properties": {
                "code": {"type": "string", "description": "6-digit pairing code displayed on the phone"},
                "host": {"type": "string", "description": "Optional direct IP:PORT when mDNS is blocked"},
                "adbPort": {"type": "integer", "description": "Optional phone pairing port to forward over ADB"},
                "clientName": {"type": "string", "description": "Optional PC display name"},
            },
        },
    },
    {
        "name": "quickssh_tree",
        "description": "Read the full QuickSSH hierarchy on the phone (folders, servers, workspaces, port-forward tunnels) with IDs.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "quickssh_export",
        "description": "Export the phone's QuickSSH configuration as a declarative quickssh-workspace/v1 JSON document (without secrets).",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "quickssh_apply",
        "description": "Apply a declarative quickssh-workspace/v1 document atomically on the phone. Always call with dryRun=true first to preview changes.",
        "inputSchema": {
            "type": "object",
            "required": ["document", "dryRun"],
            "properties": {
                "document": {"type": "object", "description": "quickssh-workspace/v1 JSON object"},
                "dryRun": {"type": "boolean", "description": "true to plan only, false to write"},
                "prune": {"type": "boolean", "description": "When true, delete items absent from document"},
            },
        },
    },
    {
        "name": "quickssh_call",
        "description": "Invoke a granular QuickSSH /api/v2/<resource>/<action> endpoint (servers/workspaces/folders/tunnels create|update|delete).",
        "inputSchema": {
            "type": "object",
            "required": ["action", "params"],
            "properties": {
                "action": {
                    "type": "string",
                    "enum": [
                        "servers/create",
                        "servers/update",
                        "servers/delete",
                        "workspaces/create",
                        "workspaces/update",
                        "workspaces/delete",
                        "folders/create",
                        "folders/update",
                        "folders/delete",
                        "tunnels/create",
                        "tunnels/update",
                        "tunnels/delete",
                    ],
                },
                "params": {"type": "object", "description": "Action JSON payload"},
            },
        },
    },
    {
        "name": "quickssh_devices",
        "description": "List SSH targets discovered on the phone (QuickSSH DB, Termux ssh config, known_hosts).",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "quickssh_guide",
        "description": "Fetch QuickSSH's built-in workspace schema and operational rules from the phone.",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "quickssh_pc_preview_ssh_config_import",
        "description": "Read this computer's ~/.ssh/config, convert matching hosts to quickssh-workspace/v1, and run a dry-run diff against the phone (never writes).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "sshConfigPath": {"type": "string", "description": "Path to ssh config (default ~/.ssh/config)"},
                "filter": {"type": "string", "description": "Optional glob filter on alias/host"},
                "folder": {"type": "string", "description": "Optional target QuickSSH folder name"},
                "defaultUser": {"type": "string", "description": "Fallback SSH username (default root)"},
            },
        },
    },
]


def _tool_result(text: str, is_error: bool = False) -> Dict[str, Any]:
    return {
        "content": [{"type": "text", "text": text}],
        "isError": is_error,
    }


def dispatch_tool(name: str, args: Dict[str, Any]) -> Dict[str, Any]:
    try:
        if name == "quickssh_pc_discover":
            timeout = float(args.get("timeout", 2.5))
            adb_path = find_adb()
            payload = {
                "ok": True,
                "adbPath": adb_path or "",
                "adbDevices": [asdict(d) for d in list_adb_devices(adb_path)],
                "mdnsPhones": [asdict(p) for p in discover_mdns(timeout=timeout)],
            }
            return _tool_result(json.dumps(payload, indent=2, ensure_ascii=False))

        if name == "quickssh_pc_pair":
            res = run_pairing(
                code=str(args.get("code", "")),
                host_spec=str(args.get("host", "")),
                adb_pair_port=int(args.get("adbPort", 0) or 0),
                client_name=str(args.get("clientName", "")),
            )
            return _tool_result(json.dumps(res, indent=2, ensure_ascii=False))

        cfg = load_config()
        via = str(args.get("via", "auto"))

        if name == "quickssh_pc_status":
            with open_bridge_channel(cfg, via=via) as ep:
                status = probe_bridge_status(ep.base_url, timeout=3.0) or {}
                out = {
                    "ok": True,
                    "transport": ep.transport,
                    "detail": ep.detail,
                    "hasToken": bool(cfg.bridgeToken),
                    "phoneStatus": status,
                }
                return _tool_result(json.dumps(out, indent=2, ensure_ascii=False))

        if not cfg.bridgeToken:
            return _tool_result(
                "No QuickSSH bridge token saved on this PC. Ask the user to tap 'Pair New Computer' in QuickSSH Settings and call quickssh_pc_pair with the 6-digit code.",
                is_error=True,
            )

        with open_bridge_channel(cfg, via=via) as ep:
            if name == "quickssh_tree":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/tree")
            elif name == "quickssh_export":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/export")
            elif name == "quickssh_devices":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/devices")
            elif name == "quickssh_guide":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/skill")
            elif name == "quickssh_apply":
                doc = args.get("document")
                if not isinstance(doc, dict):
                    return _tool_result("'document' must be a JSON object", is_error=True)
                if "dryRun" not in args or not isinstance(args["dryRun"], bool):
                    return _tool_result("'dryRun' must be a boolean (true to plan, false to write)", is_error=True)
                qp: Dict[str, str] = {}
                if args["dryRun"]:
                    qp["dryRun"] = "1"
                if args.get("prune") is True:
                    qp["prune"] = "1"
                qs = ("?" + urllib.parse.urlencode(qp)) if qp else ""
                code, text = bridge_api_call(ep, cfg.bridgeToken, "POST", f"/api/v2/apply{qs}", body=doc)
            elif name == "quickssh_call":
                action = str(args.get("action", "")).strip()
                params = args.get("params")
                if not isinstance(params, dict):
                    return _tool_result("'params' must be a JSON object", is_error=True)
                code, text = bridge_api_call(ep, cfg.bridgeToken, "POST", f"/api/v2/{action.lstrip('/')}", body=params)
            elif name == "quickssh_pc_preview_ssh_config_import":
                ssh_path = Path(str(args.get("sshConfigPath") or (Path.home() / ".ssh" / "config"))).expanduser()
                if not ssh_path.is_file():
                    return _tool_result(f"SSH config not found: {ssh_path}", is_error=True)
                entries = parse_ssh_config(ssh_path.read_text(encoding="utf-8", errors="replace"))
                doc = build_workspace_document_from_ssh_config(
                    entries,
                    filter_pattern=str(args.get("filter", "")),
                    folder_name=str(args.get("folder", "")),
                    default_user=str(args.get("defaultUser", "root")),
                )
                code, text = bridge_api_call(ep, cfg.bridgeToken, "POST", "/api/v2/apply?dryRun=1", body=doc)
                wrapped = {
                    "ok": code == 200,
                    "dryRun": True,
                    "matchedHosts": len(doc["servers"]),
                    "document": doc,
                    "phonePreview": json.loads(text) if text.strip().startswith("{") else text,
                }
                return _tool_result(json.dumps(wrapped, indent=2, ensure_ascii=False), is_error=(code != 200))
            else:
                return _tool_result(f"Unknown tool: {name}", is_error=True)

        failed = code != 200
        if not failed and text.strip().startswith("{"):
            try:
                if json.loads(text).get("ok") is False:
                    failed = True
            except Exception:
                pass
        return _tool_result(text.strip(), is_error=failed)

    except Exception as exc:
        return _tool_result(f"{exc.__class__.__name__}: {exc}", is_error=True)


def handle_jsonrpc_message(msg: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    method = msg.get("method")
    if not isinstance(method, str) or not method:
        return None
    if "id" not in msg:
        return None
    req_id = msg["id"]
    params = msg.get("params") if isinstance(msg.get("params"), dict) else {}

    if method == "initialize":
        requested = str(params.get("protocolVersion", ""))
        version = requested if requested in SUPPORTED_PROTOCOL_VERSIONS else SUPPORTED_PROTOCOL_VERSIONS[0]
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": version,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": "quickssh-pc", "version": SERVER_VERSION},
                "instructions": (
                    "Always read quickssh_tree or quickssh_export first, and run quickssh_apply with "
                    "dryRun=true before applying bulk edits to the user's phone."
                ),
            },
        }
    if method == "ping":
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        tool_name = str(params.get("name", ""))
        if not any(t["name"] == tool_name for t in TOOLS):
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32602, "message": f"Unknown tool: {tool_name}"},
            }
        tool_args = params.get("arguments") if isinstance(params.get("arguments"), dict) else {}
        return {"jsonrpc": "2.0", "id": req_id, "result": dispatch_tool(tool_name, tool_args)}

    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def _read_stdio_message(stream: Any) -> Tuple[Optional[str], bool]:
    """Reads either Content-Length framed JSON-RPC or newline-delimited JSON-RPC."""
    first = stream.readline()
    if not first:
        return None, False
    if isinstance(first, bytes):
        first_str = first.decode("utf-8", errors="replace")
    else:
        first_str = first

    if first_str.lower().startswith("content-length:"):
        length = int(first_str.split(":", 1)[1].strip())
        while True:
            hdr = stream.readline()
            if not hdr:
                break
            hdr_s = hdr.decode("utf-8", errors="replace") if isinstance(hdr, bytes) else hdr
            if hdr_s in ("\r\n", "\n", ""):
                break
        body = stream.read(length)
        return (body.decode("utf-8", errors="replace") if isinstance(body, bytes) else body), True

    return first_str.strip(), False


def _write_stdio_message(stream: Any, payload: Dict[str, Any], use_content_length: bool) -> None:
    encoded = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    if use_content_length:
        header = f"Content-Length: {len(encoded)}\r\n\r\n".encode("ascii")
        stream.write(header + encoded)
    else:
        stream.write(encoded + b"\n")
    stream.flush()


def main() -> int:
    stdin = sys.stdin.buffer
    stdout = sys.stdout.buffer
    while True:
        raw, framed = _read_stdio_message(stdin)
        if raw is None:
            break
        if not raw:
            continue
        try:
            msg = json.loads(raw)
        except Exception as exc:
            _write_stdio_message(
                stdout,
                {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": f"Parse error: {exc}"}},
                framed,
            )
            continue
        if isinstance(msg, dict):
            reply = handle_jsonrpc_message(msg)
            if reply is not None:
                _write_stdio_message(stdout, reply, framed)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
