#!/usr/bin/env python3
"""Unit tests for quickssh_pc.py and quickssh_mcp.py (pure stdlib)."""

from __future__ import annotations

import http.server
import io
import json
import socket
import struct
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import quickssh_mcp
import quickssh_pc


class TestMdnsCodec(unittest.TestCase):
    def test_query_and_parse_ptr_srv_txt_a_records(self) -> None:
        query = quickssh_pc.build_mdns_query("_quickssh._tcp.local.", qtype=12, unicast_response=True)
        # Header (12 bytes) + encoded name + qtype (2) + qclass (2)
        self.assertGreater(len(query), 20)
        qtype, qclass = struct.unpack("!HH", query[-4:])
        self.assertEqual(qtype, 12)
        self.assertEqual(qclass, 0x8001)

        # Build a synthetic mDNS response with PTR, SRV, TXT, A records (including pointer compression).
        svc_name = quickssh_pc._encode_dns_name("_quickssh._tcp.local.")
        inst_name = quickssh_pc._encode_dns_name("QuickSSH-Xiaomi._quickssh._tcp.local.")
        host_name = quickssh_pc._encode_dns_name("xiaomi.local.")

        # Header: 0 questions, 1 answer (PTR), 0 NS, 3 additional (SRV, TXT, A)
        pkt = bytearray(struct.pack("!HHHHHH", 0, 0x8400, 0, 1, 0, 3))

        # Answer 1: PTR -> inst_name
        pkt.extend(svc_name)
        pkt.extend(struct.pack("!HHIH", 12, 1, 120, len(inst_name)))
        inst_offset = len(pkt)
        pkt.extend(inst_name)

        # Additional 1: SRV (name via compression pointer to inst_offset)
        srv_rdata = struct.pack("!HHH", 0, 0, 8025) + host_name
        pkt.extend(struct.pack("!H", 0xC000 | inst_offset))
        pkt.extend(struct.pack("!HHIH", 33, 0x8001, 120, len(srv_rdata)))
        pkt.extend(srv_rdata)

        # Additional 2: TXT
        txt_entries = [b"v=1", b"device=Xiaomi 14", b"ssh_port=8025", b"bridge_port=8024", b"pair_port=43210"]
        txt_rdata = b"".join(bytes([len(e)]) + e for e in txt_entries)
        pkt.extend(struct.pack("!H", 0xC000 | inst_offset))
        pkt.extend(struct.pack("!HHIH", 16, 0x8001, 120, len(txt_rdata)))
        pkt.extend(txt_rdata)

        # Additional 3: A
        a_rdata = socket.inet_aton("192.168.1.42")
        pkt.extend(host_name)
        pkt.extend(struct.pack("!HHIH", 1, 0x8001, 120, 4))
        pkt.extend(a_rdata)

        records = quickssh_pc.parse_mdns_packet(bytes(pkt))
        self.assertEqual(len(records), 4)
        self.assertEqual(records[0]["type"], 12)
        self.assertEqual(records[0]["ptr"], "QuickSSH-Xiaomi._quickssh._tcp.local")
        self.assertEqual(records[1]["type"], 33)
        self.assertEqual(records[1]["name"], "QuickSSH-Xiaomi._quickssh._tcp.local")
        self.assertEqual(records[1]["port"], 8025)
        self.assertEqual(records[1]["target"], "xiaomi.local")
        self.assertEqual(records[2]["type"], 16)
        self.assertEqual(records[2]["txt"]["device"], "Xiaomi 14")
        self.assertEqual(records[2]["txt"]["pair_port"], "43210")
        self.assertEqual(records[3]["type"], 1)
        self.assertEqual(records[3]["ip"], "192.168.1.42")


class TestSshConfigConversion(unittest.TestCase):
    def test_parse_ssh_config_skips_wildcards_and_maps_fields(self) -> None:
        sample = """
        # Global defaults
        Host *
            ServerAliveInterval 30

        Host gpu-a100 gpu-alt
            HostName 10.0.0.9
            Port 2222
            User ubuntu
            IdentityFile ~/.ssh/id_ed25519

        Host prod-web
            HostName=203.0.113.10
            User=deploy
        """
        entries = quickssh_pc.parse_ssh_config(sample)
        self.assertEqual(len(entries), 3)
        self.assertEqual(entries[0]["alias"], "gpu-a100")
        self.assertEqual(entries[0]["host"], "10.0.0.9")
        self.assertEqual(entries[0]["port"], 2222)
        self.assertEqual(entries[0]["user"], "ubuntu")
        self.assertEqual(entries[2]["alias"], "prod-web")
        self.assertEqual(entries[2]["port"], 22)

        doc = quickssh_pc.build_workspace_document_from_ssh_config(
            entries, filter_pattern="gpu*", folder_name="Cluster"
        )
        self.assertEqual(doc["format"], "quickssh-workspace/v1")
        self.assertEqual(doc["folders"], ["Cluster"])
        self.assertEqual(len(doc["servers"]), 2)
        self.assertEqual(doc["servers"][0]["authType"], "PRIVATE_KEY")
        self.assertEqual(doc["servers"][0]["workspaces"][0]["folder"], "Cluster")

    def test_find_workspace_in_tree(self) -> None:
        tree = {
            "servers": [
                {"name": "gpu-box", "workspaces": [{"id": 11, "name": "train"}, {"id": 12, "name": "eval"}]},
                {"name": "nas", "workspaces": [{"id": 21, "name": "home"}]},
            ]
        }
        ws, _ = quickssh_pc.find_workspace_in_tree(tree, "12")
        self.assertEqual(ws["name"], "eval")
        ws2, _ = quickssh_pc.find_workspace_in_tree(tree, "gpu-box/train")
        self.assertEqual(ws2["id"], 11)
        ws3, _ = quickssh_pc.find_workspace_in_tree(tree, "nas")
        self.assertEqual(ws3["id"], 21)
        ambig, cands = quickssh_pc.find_workspace_in_tree(tree, "gpu-box")
        self.assertIsNone(ambig)
        self.assertEqual(len(cands), 2)


class TestPairingEndToEnd(unittest.TestCase):
    def test_run_pairing_against_mock_phone_server(self) -> None:
        polls = {"count": 0}
        received_submit = {}

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                return

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                received_submit.update(body)
                if body.get("code") != "482917":
                    self.send_response(403)
                    self.end_headers()
                    self.wfile.write(b'{"ok":false,"error":"bad code"}')
                    return
                self.send_response(202)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(
                    json.dumps(
                        {
                            "ok": True,
                            "status": "pending",
                            "requestId": "req-1",
                            "requestSecret": "sec-1",
                            "deviceName": "MockPhone",
                        }
                    ).encode("utf-8")
                )

            def do_GET(self):
                polls["count"] += 1
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                if polls["count"] == 1:
                    self.wfile.write(b'{"ok":true,"status":"pending"}')
                else:
                    self.wfile.write(
                        json.dumps(
                            {
                                "ok": True,
                                "status": "approved",
                                "grant": {
                                    "deviceName": "MockPhone",
                                    "sshPort": 8025,
                                    "sshUser": "quickssh",
                                    "bridgePort": 8024,
                                    "bridgeToken": "tok_abcdef1234567890abcdef1234567890",
                                    "hostKeyFingerprint": "SHA256:mockfp",
                                    "lanAddresses": ["192.168.1.90"],
                                    "publicKeyInstalled": True,
                                },
                            }
                        ).encode("utf-8")
                    )

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        try:
            with tempfile.TemporaryDirectory() as tmp:
                cfg_path = Path(tmp) / "config.json"
                pub_path = Path(tmp) / "id_ed25519.pub"
                pub_path.write_text("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITest test@pc\n", encoding="utf-8")
                res = quickssh_pc.run_pairing(
                    code="482 917",
                    host_spec=f"127.0.0.1:{port}",
                    key_path=str(pub_path),
                    timeout=10.0,
                    config_path=cfg_path,
                )
                self.assertTrue(res["ok"])
                self.assertEqual(res["deviceName"], "MockPhone")
                self.assertTrue(res["publicKeyInstalled"])
                self.assertEqual(received_submit["code"], "482917")
                self.assertIn("ssh-ed25519", received_submit["publicKey"])

                saved = quickssh_pc.load_config(cfg_path)
                self.assertEqual(saved.bridgeToken, "tok_abcdef1234567890abcdef1234567890")
                self.assertEqual(saved.lastLanIp, "192.168.1.90")
                self.assertEqual(saved.sshPort, 8025)
        finally:
            server.shutdown()
            server.server_close()


class TestMcpProtocol(unittest.TestCase):
    def test_initialize_tools_list_and_framing(self) -> None:
        init_reply = quickssh_mcp.handle_jsonrpc_message(
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-03-26"}}
        )
        self.assertIsNotNone(init_reply)
        self.assertEqual(init_reply["result"]["serverInfo"]["name"], "quickssh-pc")

        list_reply = quickssh_mcp.handle_jsonrpc_message({"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
        tool_names = [t["name"] for t in list_reply["result"]["tools"]]
        self.assertIn("quickssh_pc_discover", tool_names)
        self.assertIn("quickssh_pc_pair", tool_names)
        self.assertIn("quickssh_apply", tool_names)
        self.assertIn("quickssh_call", tool_names)

        # Notification (no id) returns None.
        self.assertIsNone(quickssh_mcp.handle_jsonrpc_message({"jsonrpc": "2.0", "method": "notifications/initialized"}))

        # Test both Content-Length and NDJSON framing readers.
        framed_body = b'{"jsonrpc":"2.0","id":1,"method":"ping"}'
        framed_stream = io.BytesIO(f"Content-Length: {len(framed_body)}\r\n\r\n".encode("ascii") + framed_body)
        msg1, is_framed1 = quickssh_mcp._read_stdio_message(framed_stream)
        self.assertTrue(is_framed1)
        self.assertEqual(json.loads(msg1)["method"], "ping")

        ndjson_stream = io.BytesIO(b'{"jsonrpc":"2.0","id":2,"method":"ping"}\n')
        msg2, is_framed2 = quickssh_mcp._read_stdio_message(ndjson_stream)
        self.assertFalse(is_framed2)
        self.assertEqual(json.loads(msg2)["id"], 2)

    def test_apply_requires_boolean_dry_run(self) -> None:
        with mock.patch.object(quickssh_mcp, "load_config", return_value=quickssh_pc.PcBridgeConfig(bridgeToken="tok" * 12)), \
             mock.patch.object(quickssh_mcp, "open_bridge_channel") as mock_chan:
            mock_chan.return_value.__enter__.return_value = quickssh_pc.BridgeEndpoint("http://127.0.0.1:18024", "adb", "dev", 18024)
            res = quickssh_mcp.dispatch_tool("quickssh_apply", {"document": {"format": "quickssh-workspace/v1"}})
            self.assertTrue(res["isError"])
            self.assertIn("dryRun", res["content"][0]["text"])


if __name__ == "__main__":
    unittest.main()
