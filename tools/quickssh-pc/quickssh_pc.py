#!/usr/bin/env python3
"""
QuickSSH PC Bridge CLI (zero external dependencies, Python 3.9+ stdlib only).

Bridges desktop AI agents and terminal users to QuickSSH running on Android over the
best available transport:
  1. USB / Wireless ADB (`adb forward`, auto-wakes QuickSSH if stopped)
  2. Built-in SSH server over LAN (`0.0.0.0:8025` + automatic mDNS `_quickssh._tcp.local.` discovery)
  3. Resident reverse SSH tunnel through a configured jump host (`ssh -J`)

All workspace edits talk to QuickSSH's loopback-only `/api/v2` gateway with the stored
bearer token; credentials are never logged or exposed over mDNS.
"""

from __future__ import annotations

import argparse
import contextlib
import fnmatch
import json
import os
import platform
import random
import shutil
import socket
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional, Tuple


MDNS_GROUP = "224.0.0.251"
MDNS_PORT = 5353
MDNS_SERVICE_TYPE = "_quickssh._tcp.local."
DEFAULT_BRIDGE_PORT = 8024
DEFAULT_SSH_PORT = 8025
DEFAULT_SSH_USER = "quickssh"


@dataclass
class PcBridgeConfig:
    deviceName: str = ""
    bridgeToken: str = ""
    bridgePort: int = DEFAULT_BRIDGE_PORT
    sshPort: int = DEFAULT_SSH_PORT
    sshUser: str = DEFAULT_SSH_USER
    lastLanIp: str = ""
    hostKeyFingerprint: str = ""
    adbSerial: str = ""
    jumpHost: str = ""
    jumpRemotePort: int = 0
    preferredTransport: str = "auto"
    identityFile: str = ""

    @classmethod
    def from_dict(cls, data: Dict[str, Any]) -> "PcBridgeConfig":
        valid = {k: v for k, v in data.items() if k in cls.__dataclass_fields__}
        return cls(**valid)


@dataclass
class DiscoveredPhone:
    service_name: str
    device_name: str
    ip: str
    ssh_port: int = 0
    bridge_port: int = 0
    pair_port: int = 0
    fingerprint: str = ""
    txt: Dict[str, str] = field(default_factory=dict)


@dataclass
class AdbDevice:
    serial: str
    state: str
    model: str = ""
    transport_id: str = ""


@dataclass
class BridgeEndpoint:
    base_url: str
    transport: str
    detail: str
    local_port: int


def default_config_path() -> Path:
    override = os.environ.get("QUICKSSH_PC_CONFIG", "").strip()
    if override:
        return Path(override).expanduser()
    return Path.home() / ".config" / "quickssh-pc" / "config.json"


def load_config(path: Optional[Path] = None) -> PcBridgeConfig:
    cfg_path = path or default_config_path()
    if not cfg_path.is_file():
        return PcBridgeConfig()
    try:
        data = json.loads(cfg_path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            return PcBridgeConfig.from_dict(data)
    except Exception:
        pass
    return PcBridgeConfig()


def save_config(cfg: PcBridgeConfig, path: Optional[Path] = None) -> Path:
    cfg_path = path or default_config_path()
    cfg_path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(asdict(cfg), indent=2, ensure_ascii=False) + "\n"
    cfg_path.write_text(text, encoding="utf-8")
    try:
        os.chmod(cfg_path, 0o600)
    except OSError:
        pass
    return cfg_path


def masked_config_dict(cfg: PcBridgeConfig) -> Dict[str, Any]:
    d = asdict(cfg)
    tok = d.get("bridgeToken") or ""
    d["bridgeToken"] = f"{tok[:4]}...{tok[-4:]}" if len(tok) >= 12 else ("<set>" if tok else "")
    d["hasToken"] = bool(tok)
    return d


# ---------------------------------------------------------------------------
# Pure stdlib mDNS (RFC 6762 / 6763) discovery for `_quickssh._tcp.local.`
# ---------------------------------------------------------------------------

def _encode_dns_name(name: str) -> bytes:
    parts = [p for p in name.strip(".").split(".") if p]
    out = bytearray()
    for part in parts:
        encoded = part.encode("utf-8")
        out.append(len(encoded))
        out.extend(encoded)
    out.append(0)
    return bytes(out)


def _decode_dns_name(packet: bytes, offset: int) -> Tuple[str, int]:
    labels: List[str] = []
    jumped = False
    original_next = offset
    seen_offsets = set()

    while offset < len(packet):
        if offset in seen_offsets:
            break
        seen_offsets.add(offset)
        length = packet[offset]
        if length == 0:
            offset += 1
            if not jumped:
                original_next = offset
            break
        if (length & 0xC0) == 0xC0:
            if offset + 1 >= len(packet):
                break
            pointer = ((length & 0x3F) << 8) | packet[offset + 1]
            if not jumped:
                original_next = offset + 2
                jumped = True
            offset = pointer
            continue
        offset += 1
        end = offset + length
        if end > len(packet):
            break
        labels.append(packet[offset:end].decode("utf-8", errors="replace"))
        offset = end
        if not jumped:
            original_next = offset

    return ".".join(labels), original_next


def build_mdns_query(name: str, qtype: int = 12, unicast_response: bool = True) -> bytes:
    """Build a minimal mDNS query packet (QTYPE 12=PTR, 16=TXT, 33=SRV, 255=ANY)."""
    header = struct.pack("!HHHHHH", 0, 0, 1, 0, 0, 0)
    qclass = 0x8001 if unicast_response else 0x0001
    question = _encode_dns_name(name) + struct.pack("!HH", qtype, qclass)
    return header + question


def parse_mdns_packet(packet: bytes) -> List[Dict[str, Any]]:
    """Parse answer and additional RRs from a raw DNS/mDNS packet."""
    if len(packet) < 12:
        return []
    _txid, _flags, qdcount, ancount, nscount, arcount = struct.unpack("!HHHHHH", packet[:12])
    offset = 12

    for _ in range(qdcount):
        _, offset = _decode_dns_name(packet, offset)
        offset += 4
        if offset > len(packet):
            return []

    records: List[Dict[str, Any]] = []
    total_rrs = ancount + nscount + arcount
    for _ in range(total_rrs):
        if offset >= len(packet):
            break
        rr_name, offset = _decode_dns_name(packet, offset)
        if offset + 10 > len(packet):
            break
        rtype, rclass, ttl, rdlength = struct.unpack("!HHIH", packet[offset : offset + 10])
        offset += 10
        rdata_start = offset
        rdata_end = offset + rdlength
        if rdata_end > len(packet):
            break

        rec: Dict[str, Any] = {
            "name": rr_name,
            "type": rtype,
            "class": rclass & 0x7FFF,
            "ttl": ttl,
        }
        if rtype == 12:  # PTR
            target, _ = _decode_dns_name(packet, rdata_start)
            rec["ptr"] = target
        elif rtype == 33 and rdlength >= 6:  # SRV
            priority, weight, port = struct.unpack("!HHH", packet[rdata_start : rdata_start + 6])
            target, _ = _decode_dns_name(packet, rdata_start + 6)
            rec["priority"] = priority
            rec["weight"] = weight
            rec["port"] = port
            rec["target"] = target
        elif rtype == 16:  # TXT
            txt_map: Dict[str, str] = {}
            pos = rdata_start
            while pos < rdata_end:
                seg_len = packet[pos]
                pos += 1
                if pos + seg_len > rdata_end:
                    break
                item = packet[pos : pos + seg_len].decode("utf-8", errors="replace")
                pos += seg_len
                if "=" in item:
                    k, v = item.split("=", 1)
                    txt_map[k] = v
                elif item:
                    txt_map[item] = ""
            rec["txt"] = txt_map
        elif rtype == 1 and rdlength == 4:  # A
            rec["ip"] = socket.inet_ntoa(packet[rdata_start:rdata_end])

        records.append(rec)
        offset = rdata_end

    return records


def _local_ipv4_addresses() -> List[str]:
    ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.connect(("8.8.8.8", 80))
            ip = probe.getsockname()[0]
            if ip and not ip.startswith("127.") and ip not in ips:
                ips.insert(0, ip)
    except OSError:
        pass
    return ips or ["0.0.0.0"]


def discover_mdns(timeout: float = 2.5, service_type: str = MDNS_SERVICE_TYPE) -> List[DiscoveredPhone]:
    """
    Send QU-bit mDNS PTR queries on an ephemeral UDP socket (avoids port 5353 conflicts on
    Windows) and assemble `_quickssh._tcp.local.` instances.
    """
    ptr_instances: Dict[str, str] = {}  # instance_fqdn -> sender_ip
    srvs: Dict[str, Tuple[int, str]] = {}  # instance_fqdn -> (port, host_target)
    txts: Dict[str, Dict[str, str]] = {}  # instance_fqdn -> txt_dict
    hosts: Dict[str, str] = {}  # host_fqdn.lower() -> ipv4

    sockets: List[socket.socket] = []
    for bind_ip in _local_ipv4_addresses():
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
            if bind_ip != "0.0.0.0":
                try:
                    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(bind_ip))
                except OSError:
                    pass
            sock.bind((bind_ip, 0))
            sock.setblocking(False)
            sockets.append(sock)
        except OSError:
            pass

    if not sockets:
        return []

    query_ptr = build_mdns_query(service_type, qtype=12, unicast_response=True)
    queried_instances: set[str] = set()
    service_norm = service_type.strip(".").lower()

    def broadcast(pkt: bytes) -> None:
        for sock in sockets:
            try:
                sock.sendto(pkt, (MDNS_GROUP, MDNS_PORT))
            except OSError:
                pass

    try:
        broadcast(query_ptr)
        deadline = time.monotonic() + timeout
        second_sent = False

        while time.monotonic() < deadline:
            now = time.monotonic()
            if not second_sent and deadline - now < timeout * 0.65:
                broadcast(query_ptr)
                second_sent = True

            for sock in sockets:
                while True:
                    try:
                        data, addr = sock.recvfrom(8192)
                    except BlockingIOError:
                        break
                    except OSError:
                        break

                    sender_ip = addr[0]
                    for rec in parse_mdns_packet(data):
                        rname = rec["name"].strip(".")
                        rtype = rec["type"]
                        if rtype == 12 and rname.lower() == service_norm:
                            inst = rec.get("ptr", "").strip(".")
                            if inst:
                                ptr_instances[inst] = sender_ip
                        elif rtype == 33:
                            srvs[rname] = (int(rec["port"]), rec["target"].strip("."))
                        elif rtype == 16:
                            txts[rname] = rec.get("txt", {})
                        elif rtype == 1 and rec.get("ip"):
                            hosts[rname.lower()] = rec["ip"]

            # Follow up any PTR instances missing SRV or TXT records.
            for inst in list(ptr_instances.keys()):
                if inst not in queried_instances and (inst not in srvs or inst not in txts):
                    queried_instances.add(inst)
                    broadcast(build_mdns_query(inst, qtype=33, unicast_response=True))
                    broadcast(build_mdns_query(inst, qtype=16, unicast_response=True))

            time.sleep(0.05)
    finally:
        for sock in sockets:
            try:
                sock.close()
            except OSError:
                pass

    phones: List[DiscoveredPhone] = []
    seen_keys: set[Tuple[str, int, int]] = set()
    all_instances = set(ptr_instances.keys()) | {
        k for k in srvs.keys() if k.lower().endswith("." + service_norm)
    }

    for inst in sorted(all_instances):
        txt = txts.get(inst, {})
        srv_port, srv_host = srvs.get(inst, (0, ""))
        ip = hosts.get(srv_host.lower(), "") or ptr_instances.get(inst, "")
        if not ip:
            continue
        ssh_port = _safe_int(txt.get("ssh_port"), srv_port if not txt else 0)
        bridge_port = _safe_int(txt.get("bridge_port"), DEFAULT_BRIDGE_PORT)
        pair_port = _safe_int(txt.get("pair_port"), 0)
        service_short = inst[: -(len(service_norm) + 1)] if inst.lower().endswith("." + service_norm) else inst
        device_name = txt.get("device") or service_short
        fp = txt.get("fp", "")

        dedupe_key = (ip, ssh_port, pair_port)
        if dedupe_key in seen_keys:
            continue
        seen_keys.add(dedupe_key)
        phones.append(
            DiscoveredPhone(
                service_name=service_short,
                device_name=device_name,
                ip=ip,
                ssh_port=ssh_port,
                bridge_port=bridge_port,
                pair_port=pair_port,
                fingerprint=fp,
                txt=txt,
            )
        )
    return phones


def _safe_int(value: Any, default: int = 0) -> int:
    try:
        return int(str(value).strip())
    except Exception:
        return default


# ---------------------------------------------------------------------------
# ADB discovery & forwarding helpers
# ---------------------------------------------------------------------------

def find_adb() -> Optional[str]:
    direct = shutil.which("adb")
    if direct:
        return direct
    candidates: List[Path] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(env_key, "").strip()
        if root:
            candidates.append(Path(root) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb"))
    if os.name == "nt":
        local_app = os.environ.get("LOCALAPPDATA", "")
        if local_app:
            candidates.append(Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
        candidates.append(Path.home() / "AppData" / "Local" / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    else:
        candidates.append(Path.home() / "Android" / "Sdk" / "platform-tools" / "adb")
        candidates.append(Path.home() / "Library" / "Android" / "sdk" / "platform-tools" / "adb")

    for cand in candidates:
        if cand.is_file():
            return str(cand)
    return None


def list_adb_devices(adb_path: Optional[str] = None) -> List[AdbDevice]:
    adb = adb_path or find_adb()
    if not adb:
        return []
    try:
        proc = subprocess.run(
            [adb, "devices", "-l"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except Exception:
        return []
    if proc.returncode != 0:
        return []

    devices: List[AdbDevice] = []
    for raw_line in proc.stdout.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("List of devices") or line.startswith("*"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        kv: Dict[str, str] = {}
        for token in parts[2:]:
            if ":" in token:
                k, v = token.split(":", 1)
                kv[k] = v
        devices.append(
            AdbDevice(
                serial=serial,
                state=state,
                model=kv.get("model", ""),
                transport_id=kv.get("transport_id", ""),
            )
        )
    return devices


def pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def tcp_reachable(host: str, port: int, timeout: float = 1.2) -> bool:
    if not host or port <= 0:
        return False
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def http_request(
    url: str,
    method: str = "GET",
    body: Optional[bytes] = None,
    headers: Optional[Dict[str, str]] = None,
    timeout: float = 10.0,
) -> Tuple[int, str]:
    req_headers = dict(headers or {})
    if body is not None and "Content-Type" not in req_headers:
        req_headers["Content-Type"] = "application/json; charset=utf-8"
    req = urllib.request.Request(url=url, data=body, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return int(resp.status), resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as e:
        payload = e.read().decode("utf-8", errors="replace") if e.fp else str(e)
        return int(e.code), payload


def probe_bridge_status(base_url: str, timeout: float = 1.5) -> Optional[Dict[str, Any]]:
    try:
        code, text = http_request(f"{base_url.rstrip('/')}/api/status", timeout=timeout)
        if code == 200:
            data = json.loads(text)
            if isinstance(data, dict) and data.get("app") == "QuickSSH":
                return data
    except Exception:
        pass
    return None


def default_ssh_public_key_path() -> Optional[Path]:
    ssh_dir = Path.home() / ".ssh"
    for name in ("id_ed25519.pub", "id_ecdsa.pub", "id_rsa.pub"):
        p = ssh_dir / name
        if p.is_file():
            return p
    return None


def _ssh_base_args(cfg: PcBridgeConfig) -> List[str]:
    args = [
        "ssh",
        "-o",
        "BatchMode=yes",
        "-o",
        "ConnectTimeout=5",
        "-o",
        "StrictHostKeyChecking=accept-new",
        "-o",
        "ServerAliveInterval=15",
    ]
    if cfg.identityFile:
        args.extend(["-i", cfg.identityFile])
    return args


def _try_fetch_token_over_ssh(cfg: PcBridgeConfig, host: str, port: int, jump_host: str = "") -> str:
    cmd = _ssh_base_args(cfg)
    if jump_host:
        cmd.extend(["-J", jump_host])
    cmd.extend(["-p", str(port), f"{cfg.sshUser or DEFAULT_SSH_USER}@{host}", "cat .config/quickssh/bridge.token"])
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=6, check=False)
        if proc.returncode == 0:
            tok = proc.stdout.strip()
            if len(tok) >= 16:
                return tok
    except Exception:
        pass
    return ""


# ---------------------------------------------------------------------------
# Multi-transport bridge session (ADB -> LAN SSH+mDNS -> Jump reverse tunnel)
# ---------------------------------------------------------------------------

@contextlib.contextmanager
def open_bridge_channel(
    cfg: PcBridgeConfig,
    via: str = "auto",
    wake_app: bool = True,
    config_path: Optional[Path] = None,
) -> Iterator[BridgeEndpoint]:
    """
    Opens a local loopback endpoint forwarded to QuickSSH's 127.0.0.1:<bridgePort>
    using the highest-priority working transport and tears down temporary forwards on exit.
    """
    mode = (via or cfg.preferredTransport or "auto").lower()
    if mode == "auto":
        order = ["adb", "ssh", "jump"]
    else:
        order = [mode]

    errors: List[str] = []

    for transport in order:
        if transport == "adb":
            ep, cleanup, err = _try_open_adb(cfg, wake_app=wake_app)
            if ep is not None:
                try:
                    yield ep
                    return
                finally:
                    cleanup()
            elif err:
                errors.append(f"adb: {err}")

        elif transport == "ssh":
            ep, cleanup, err = _try_open_lan_ssh(cfg, config_path=config_path)
            if ep is not None:
                try:
                    yield ep
                    return
                finally:
                    cleanup()
            elif err:
                errors.append(f"ssh: {err}")

        elif transport == "jump":
            ep, cleanup, err = _try_open_jump_ssh(cfg, config_path=config_path)
            if ep is not None:
                try:
                    yield ep
                    return
                finally:
                    cleanup()
            elif err:
                errors.append(f"jump: {err}")

    joined = "; ".join(errors) if errors else "no transport matched"
    raise RuntimeError(
        f"Unable to reach QuickSSH on your phone ({joined}). "
        "Connect via USB/Wireless ADB, enable QuickSSH Built-in SSH/Gateway on the same Wi-Fi, "
        "or run `quickssh-pc pair <6-digit-code>`."
    )


def _try_open_adb(cfg: PcBridgeConfig, wake_app: bool) -> Tuple[Optional[BridgeEndpoint], Any, str]:
    adb = find_adb()
    if not adb:
        return None, lambda: None, "adb binary not found"

    online = [d for d in list_adb_devices(adb) if d.state == "device"]
    if not online:
        return None, lambda: None, "no online ADB device"

    chosen = next((d for d in online if cfg.adbSerial and d.serial == cfg.adbSerial), online[0])
    local_port = pick_free_port()
    bridge_port = cfg.bridgePort or DEFAULT_BRIDGE_PORT

    fwd = subprocess.run(
        [adb, "-s", chosen.serial, "forward", f"tcp:{local_port}", f"tcp:{bridge_port}"],
        capture_output=True,
        text=True,
        timeout=5,
        check=False,
    )
    if fwd.returncode != 0:
        return None, lambda: None, f"adb forward failed: {fwd.stderr.strip() or fwd.stdout.strip()}"

    def cleanup() -> None:
        try:
            subprocess.run(
                [adb, "-s", chosen.serial, "forward", "--remove", f"tcp:{local_port}"],
                capture_output=True,
                timeout=3,
                check=False,
            )
        except Exception:
            pass

    base_url = f"http://127.0.0.1:{local_port}"
    if probe_bridge_status(base_url, timeout=1.5):
        return BridgeEndpoint(base_url, "adb", f"{chosen.serial} ({chosen.model or 'android'})", local_port), cleanup, ""

    if wake_app:
        try:
            subprocess.run(
                [adb, "-s", chosen.serial, "shell", "am", "start", "-n", "com.quickssh.app/.MainActivity"],
                capture_output=True,
                timeout=5,
                check=False,
            )
            deadline = time.monotonic() + 6.0
            while time.monotonic() < deadline:
                if probe_bridge_status(base_url, timeout=1.0):
                    return (
                        BridgeEndpoint(base_url, "adb", f"{chosen.serial} (auto-woke QuickSSH)", local_port),
                        cleanup,
                        "",
                    )
                time.sleep(0.4)
        except Exception:
            pass

    cleanup()
    return None, lambda: None, f"device {chosen.serial} connected but QuickSSH bridge :{bridge_port} is not listening"


def _spawn_ssh_forward(
    cfg: PcBridgeConfig,
    host: str,
    ssh_port: int,
    jump_host: str = "",
) -> Tuple[Optional[BridgeEndpoint], Any, str]:
    if not shutil.which("ssh"):
        return None, lambda: None, "ssh client not found in PATH"

    local_port = pick_free_port()
    bridge_port = cfg.bridgePort or DEFAULT_BRIDGE_PORT
    ssh_user = cfg.sshUser or DEFAULT_SSH_USER
    cmd = _ssh_base_args(cfg)
    if jump_host:
        cmd.extend(["-J", jump_host])
    cmd.extend(
        [
            "-N",
            "-T",
            "-o",
            "ExitOnForwardFailure=yes",
            "-L",
            f"127.0.0.1:{local_port}:127.0.0.1:{bridge_port}",
            "-p",
            str(ssh_port),
            f"{ssh_user}@{host}",
        ]
    )

    proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)

    def cleanup() -> None:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                proc.kill()

    base_url = f"http://127.0.0.1:{local_port}"
    deadline = time.monotonic() + 7.0
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            err_text = (proc.stderr.read() if proc.stderr else "").strip()
            cleanup()
            return None, lambda: None, f"ssh exited ({proc.returncode}): {err_text or 'auth/connect error'}"
        if probe_bridge_status(base_url, timeout=1.0):
            detail = f"{ssh_user}@{host}:{ssh_port}" + (f" via {jump_host}" if jump_host else "")
            return BridgeEndpoint(base_url, "jump" if jump_host else "ssh", detail, local_port), cleanup, ""
        time.sleep(0.25)

    cleanup()
    return None, lambda: None, f"timed out waiting for SSH forward to {host}:{ssh_port}"


def _try_open_lan_ssh(cfg: PcBridgeConfig, config_path: Optional[Path]) -> Tuple[Optional[BridgeEndpoint], Any, str]:
    target_ip = cfg.lastLanIp
    ssh_port = cfg.sshPort or DEFAULT_SSH_PORT

    if not (target_ip and tcp_reachable(target_ip, ssh_port, timeout=1.2)):
        phones = [p for p in discover_mdns(timeout=2.0) if p.ssh_port > 0]
        if phones:
            chosen = phones[0]
            if cfg.deviceName:
                for p in phones:
                    if p.device_name.lower() == cfg.deviceName.lower():
                        chosen = p
                        break
            target_ip = chosen.ip
            ssh_port = chosen.ssh_port
            if chosen.bridge_port > 0:
                cfg.bridgePort = chosen.bridge_port
            cfg.lastLanIp = target_ip
            cfg.sshPort = ssh_port
            if not cfg.deviceName:
                cfg.deviceName = chosen.device_name
            save_config(cfg, config_path)
        elif not target_ip:
            return None, lambda: None, "no saved LAN IP and mDNS found no QuickSSH device"
        else:
            return None, lambda: None, f"saved LAN IP {target_ip}:{ssh_port} unreachable and mDNS found nothing"

    ep, cleanup, err = _spawn_ssh_forward(cfg, target_ip, ssh_port)
    if ep is not None and not cfg.bridgeToken:
        fetched = _try_fetch_token_over_ssh(cfg, target_ip, ssh_port)
        if fetched:
            cfg.bridgeToken = fetched
            save_config(cfg, config_path)
    return ep, cleanup, err


def _try_open_jump_ssh(cfg: PcBridgeConfig, config_path: Optional[Path]) -> Tuple[Optional[BridgeEndpoint], Any, str]:
    if not cfg.jumpHost or cfg.jumpRemotePort <= 0:
        return None, lambda: None, "jumpHost/jumpRemotePort not configured"
    ep, cleanup, err = _spawn_ssh_forward(cfg, "127.0.0.1", cfg.jumpRemotePort, jump_host=cfg.jumpHost)
    if ep is not None and not cfg.bridgeToken:
        fetched = _try_fetch_token_over_ssh(cfg, "127.0.0.1", cfg.jumpRemotePort, jump_host=cfg.jumpHost)
        if fetched:
            cfg.bridgeToken = fetched
            save_config(cfg, config_path)
    return ep, cleanup, err


# ---------------------------------------------------------------------------
# Bridge API call helpers
# ---------------------------------------------------------------------------

def bridge_api_call(
    endpoint: BridgeEndpoint,
    token: str,
    method: str,
    path: str,
    body: Optional[Any] = None,
    timeout: float = 15.0,
) -> Tuple[int, str]:
    headers: Dict[str, str] = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    raw_body: Optional[bytes] = None
    if body is not None:
        if isinstance(body, (dict, list)):
            raw_body = json.dumps(body, ensure_ascii=False).encode("utf-8")
        elif isinstance(body, str):
            raw_body = body.encode("utf-8")
        elif isinstance(body, bytes):
            raw_body = body
    url = f"{endpoint.base_url.rstrip('/')}/{path.lstrip('/')}"
    return http_request(url, method=method, body=raw_body, headers=headers, timeout=timeout)


# ---------------------------------------------------------------------------
# Pairing client (`quickssh-pc pair <6-digit-code>`)
# ---------------------------------------------------------------------------

def run_pairing(
    code: str,
    host_spec: str = "",
    adb_pair_port: int = 0,
    client_name: str = "",
    include_key: bool = True,
    key_path: str = "",
    timeout: float = 120.0,
    config_path: Optional[Path] = None,
) -> Dict[str, Any]:
    cleaned_code = "".join(ch for ch in code if ch.isdigit())
    if len(cleaned_code) != 6:
        raise ValueError("Pairing code must be 6 digits (e.g. 482917)")

    public_key: Optional[str] = None
    identity_file = ""
    if include_key:
        pub = Path(key_path).expanduser() if key_path else default_ssh_public_key_path()
        if pub and pub.is_file():
            public_key = pub.read_text(encoding="utf-8").strip().splitlines()[0].strip()
            priv = pub.with_suffix("")
            if priv.is_file():
                identity_file = str(priv)

    pair_base_url = ""
    adb_cleanup = lambda: None
    discovered_ip = ""

    if adb_pair_port > 0:
        adb = find_adb()
        if not adb:
            raise RuntimeError("adb not found for --adb-port pairing")
        online = [d for d in list_adb_devices(adb) if d.state == "device"]
        if not online:
            raise RuntimeError("No online ADB device found")
        serial = online[0].serial
        local_port = pick_free_port()
        subprocess.run(
            [adb, "-s", serial, "forward", f"tcp:{local_port}", f"tcp:{adb_pair_port}"],
            check=True,
            capture_output=True,
            timeout=5,
        )
        pair_base_url = f"http://127.0.0.1:{local_port}"

        def _rm() -> None:
            subprocess.run(
                [adb, "-s", serial, "forward", "--remove", f"tcp:{local_port}"],
                capture_output=True,
                timeout=3,
                check=False,
            )

        adb_cleanup = _rm
    elif host_spec:
        if ":" not in host_spec:
            raise ValueError("--host must be in IP:PORT format (shown on the phone's pairing card)")
        h, p = host_spec.rsplit(":", 1)
        discovered_ip = h.strip("[]")
        pair_base_url = f"http://{host_spec}"
    else:
        phones = [p for p in discover_mdns(timeout=3.0) if p.pair_port > 0]
        if not phones:
            raise RuntimeError(
                "No phone with an active QuickSSH pairing window found via mDNS. "
                "Tap 'Pair New Computer' in QuickSSH Settings first, or pass --host <phone-ip>:<pair-port>."
            )
        phone = phones[0]
        discovered_ip = phone.ip
        pair_base_url = f"http://{phone.ip}:{phone.pair_port}"

    effective_name = client_name.strip() or f"{platform.node() or 'PC'} ({os.environ.get('USERNAME') or os.environ.get('USER') or 'user'})"
    req_payload: Dict[str, Any] = {
        "code": cleaned_code,
        "clientName": effective_name,
    }
    if public_key:
        req_payload["publicKey"] = public_key

    try:
        status_code, text = http_request(
            f"{pair_base_url}/pair/request",
            method="POST",
            body=json.dumps(req_payload).encode("utf-8"),
            timeout=10.0,
        )
        resp = json.loads(text) if text.strip().startswith("{") else {"ok": False, "error": text}
        if status_code not in (200, 202) or not resp.get("ok"):
            raise RuntimeError(f"Pairing request rejected ({status_code}): {resp.get('error', text)}")

        request_id = resp["requestId"]
        request_secret = resp["requestSecret"]
        phone_name = resp.get("deviceName", "QuickSSH phone")
        print(
            f"Pairing request sent to {phone_name} ({pair_base_url}). "
            "Tap 'Allow' on your phone to complete pairing...",
            file=sys.stderr,
            flush=True,
        )

        deadline = time.monotonic() + timeout
        query = urllib.parse.urlencode({"id": request_id, "secret": request_secret})
        while time.monotonic() < deadline:
            time.sleep(0.8)
            poll_code, poll_text = http_request(f"{pair_base_url}/pair/status?{query}", method="GET", timeout=8.0)
            poll_json = json.loads(poll_text) if poll_text.strip().startswith("{") else {}
            state = poll_json.get("status", "")
            if poll_code == 200 and state == "pending":
                continue
            if poll_code == 200 and state == "approved":
                grant = poll_json["grant"]
                cfg = load_config(config_path)
                cfg.deviceName = grant.get("deviceName") or cfg.deviceName
                cfg.bridgeToken = grant.get("bridgeToken") or cfg.bridgeToken
                cfg.bridgePort = int(grant.get("bridgePort") or DEFAULT_BRIDGE_PORT)
                cfg.sshPort = int(grant.get("sshPort") or DEFAULT_SSH_PORT)
                cfg.sshUser = grant.get("sshUser") or DEFAULT_SSH_USER
                if grant.get("hostKeyFingerprint"):
                    cfg.hostKeyFingerprint = grant["hostKeyFingerprint"]
                lan_addrs = grant.get("lanAddresses") or []
                if discovered_ip and not discovered_ip.startswith("127."):
                    cfg.lastLanIp = discovered_ip
                elif lan_addrs:
                    cfg.lastLanIp = lan_addrs[0]
                if identity_file:
                    cfg.identityFile = identity_file
                saved_at = save_config(cfg, config_path)
                return {
                    "ok": True,
                    "deviceName": cfg.deviceName,
                    "lastLanIp": cfg.lastLanIp,
                    "sshPort": cfg.sshPort,
                    "bridgePort": cfg.bridgePort,
                    "publicKeyInstalled": bool(grant.get("publicKeyInstalled")),
                    "configPath": str(saved_at),
                }
            raise RuntimeError(f"Pairing did not succeed ({poll_code}, {state}): {poll_json.get('error', poll_text)}")

        raise TimeoutError(f"Timed out after {int(timeout)}s waiting for approval on phone")
    finally:
        adb_cleanup()


# ---------------------------------------------------------------------------
# PC `~/.ssh/config` parser -> QuickSSH workspace document converter
# ---------------------------------------------------------------------------

def parse_ssh_config(text: str) -> List[Dict[str, Any]]:
    """
    Parse standard OpenSSH client config entries, skipping wildcard patterns (`*`, `?`, `!`).
    Returns a list of host dicts with keys: alias, host, port, user, identityFile, proxyJump.
    """
    entries: List[Dict[str, Any]] = []
    current_aliases: List[str] = []
    current_props: Dict[str, str] = {}

    def flush() -> None:
        nonlocal current_aliases, current_props
        for alias in current_aliases:
            if any(ch in alias for ch in ("*", "?", "!")):
                continue
            hostname = current_props.get("hostname", alias)
            if not hostname or any(ch in hostname for ch in ("*", "?")):
                continue
            entries.append(
                {
                    "alias": alias,
                    "host": hostname,
                    "port": _safe_int(current_props.get("port"), 22),
                    "user": current_props.get("user", ""),
                    "identityFile": current_props.get("identityfile", ""),
                    "proxyJump": current_props.get("proxyjump", ""),
                }
            )
        current_aliases = []
        current_props = {}

    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        # Handle both `Key Value` and `Key=Value`
        if "=" in line and (line.find("=") < line.find(" ") if " " in line else True):
            key, val = line.split("=", 1)
        else:
            parts = line.split(None, 1)
            if len(parts) < 2:
                continue
            key, val = parts[0], parts[1]
        key_l = key.strip().lower()
        val_clean = val.strip().strip('"')
        if key_l == "host":
            flush()
            current_aliases = [tok for tok in val.split() if tok]
        elif key_l == "match":
            flush()
        elif current_aliases and key_l not in current_props:
            current_props[key_l] = val_clean
    flush()
    return entries


def build_workspace_document_from_ssh_config(
    entries: List[Dict[str, Any]],
    filter_pattern: str = "",
    folder_name: str = "",
    default_user: str = "root",
) -> Dict[str, Any]:
    servers: List[Dict[str, Any]] = []
    for entry in entries:
        alias = entry["alias"]
        if filter_pattern and not (
            fnmatch.fnmatch(alias.lower(), filter_pattern.lower())
            or fnmatch.fnmatch(entry["host"].lower(), filter_pattern.lower())
        ):
            continue
        auth_type = "PRIVATE_KEY" if entry.get("identityFile") else "PASSWORD"
        ws: Dict[str, Any] = {
            "name": alias,
            "persistentSessionMode": "auto",
        }
        if folder_name:
            ws["folder"] = folder_name
        servers.append(
            {
                "name": alias,
                "host": entry["host"],
                "port": entry.get("port", 22),
                "username": entry.get("user") or default_user,
                "authType": auth_type,
                "workspaces": [ws],
            }
        )
    doc: Dict[str, Any] = {
        "format": "quickssh-workspace/v1",
        "servers": servers,
    }
    if folder_name:
        doc["folders"] = [folder_name]
    return doc


def find_workspace_in_tree(tree: Dict[str, Any], query: str) -> Tuple[Optional[Dict[str, Any]], List[Dict[str, Any]]]:
    """Resolve a workspace by numeric id, exact name, `server/workspace`, or unique substring."""
    all_ws: List[Dict[str, Any]] = []
    for srv in tree.get("servers", []):
        srv_name = srv.get("name", "")
        for ws in srv.get("workspaces", []):
            enriched = dict(ws)
            enriched["_serverName"] = srv_name
            all_ws.append(enriched)

    if query.isdigit():
        target_id = int(query)
        for ws in all_ws:
            if int(ws.get("id", -1)) == target_id:
                return ws, [ws]

    q_lower = query.strip().lower()
    exact = [
        ws
        for ws in all_ws
        if ws.get("name", "").lower() == q_lower
        or f"{ws['_serverName']}/{ws.get('name', '')}".lower() == q_lower
        or ws["_serverName"].lower() == q_lower
    ]
    if len(exact) == 1:
        return exact[0], exact

    partial = [
        ws
        for ws in all_ws
        if q_lower in ws.get("name", "").lower()
        or q_lower in f"{ws['_serverName']}/{ws.get('name', '')}".lower()
    ]
    if len(partial) == 1:
        return partial[0], partial
    return None, exact or partial


# ---------------------------------------------------------------------------
# CLI entrypoint
# ---------------------------------------------------------------------------

def _read_json_arg(arg: str) -> str:
    if arg == "-":
        return sys.stdin.read()
    p = Path(arg)
    if p.is_file():
        return p.read_text(encoding="utf-8")
    return arg


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        prog="quickssh-pc",
        description="Multi-transport PC bridge for QuickSSH Android (ADB -> LAN SSH+mDNS -> Jump tunnel)",
    )
    parser.add_argument("--via", choices=["auto", "adb", "ssh", "jump"], default="auto", help="Force transport channel")
    parser.add_argument("--no-wake", action="store_true", help="Do not auto-launch QuickSSH over ADB if gateway is stopped")

    sub = parser.add_subparsers(dest="cmd", required=True)

    p_disc = sub.add_parser("discover", help="Scan ADB devices and LAN mDNS QuickSSH phones")
    p_disc.add_argument("--timeout", type=float, default=2.5, help="mDNS discovery timeout in seconds")

    p_pair = sub.add_parser("pair", help="Pair this PC using the 6-digit code shown in QuickSSH Settings")
    p_pair.add_argument("code", help="6-digit pairing code shown on phone")
    p_pair.add_argument("--host", default="", help="Optional direct IP:PORT if mDNS is blocked by router")
    p_pair.add_argument("--adb-port", type=int, default=0, help="Forward pairing port over USB/Wireless ADB")
    p_pair.add_argument("--name", default="", help="Friendly PC name shown in phone approval dialog")
    p_pair.add_argument("--key", default="", help="Path to SSH public key (.pub)")
    p_pair.add_argument("--no-key", action="store_true", help="Pair without installing an SSH public key")
    p_pair.add_argument("--timeout", type=float, default=120.0, help="Approval wait timeout in seconds")

    sub.add_parser("status", help="Probe best transport and check QuickSSH gateway status")
    sub.add_parser("tree", help="Show full hierarchy (folders, servers, workspaces, tunnels) with IDs")

    p_exp = sub.add_parser("export", help="Export declarative quickssh-workspace/v1 JSON document")
    p_exp.add_argument("output", nargs="?", default="", help="Optional output file path")

    p_app = sub.add_parser("apply", help="Apply a quickssh-workspace/v1 JSON document (use --dry-run first)")
    p_app.add_argument("file", help="JSON file path or '-' for stdin")
    p_app.add_argument("--dry-run", action="store_true", help="Plan changes without writing")
    p_app.add_argument("--prune", action="store_true", help="Delete unlisted items (use with caution)")

    p_call = sub.add_parser("call", help="Call a granular /api/v2/<resource>/<action> endpoint")
    p_call.add_argument("action", help="e.g. servers/create, workspaces/update, tunnels/create, folders/create")
    p_call.add_argument("payload", help="JSON string, file path, or '-' for stdin")

    sub.add_parser("devices", help="List SSH targets discovered on the phone")
    sub.add_parser("skill", help="Fetch the full QuickSSH workspace skill guide from the phone")

    p_tun = sub.add_parser("add-tunnel", help="Quickly add a port-forward tunnel preset to a phone workspace")
    p_tun.add_argument("workspace", help="Workspace ID, workspace name, or server/workspace")
    p_tun.add_argument("remote_port", type=int, help="Remote port to forward")
    p_tun.add_argument("--local-port", type=int, default=0, help="Phone local port (0 = auto; required for REMOTE)")
    p_tun.add_argument("--remote-host", default="127.0.0.1", help="Target host seen from SSH server (default 127.0.0.1)")
    p_tun.add_argument("--name", default="", help="Tunnel preset name")
    p_tun.add_argument("--note", default="", help="Optional note")
    p_tun.add_argument("--direction", choices=["LOCAL", "REMOTE"], default="LOCAL")
    p_tun.add_argument("--auto-start", action="store_true", help="Make tunnel resident (auto-start & reconnect)")

    p_imp = sub.add_parser("import-ssh-config", help="Preview or import PC ~/.ssh/config hosts into QuickSSH")
    p_imp.add_argument("--ssh-config", default=str(Path.home() / ".ssh" / "config"))
    p_imp.add_argument("--filter", default="", help="Optional glob filter on alias/host (e.g. gpu*)")
    p_imp.add_argument("--folder", default="", help="Assign imported workspaces to a QuickSSH folder")
    p_imp.add_argument("--default-user", default="root", help="Fallback SSH username when omitted in ssh config")
    p_imp.add_argument("--apply", action="store_true", help="Actually write to phone (default is dry-run preview)")

    p_cfg = sub.add_parser("config", help="View or edit saved PC bridge settings")
    cfg_sub = p_cfg.add_subparsers(dest="cfg_cmd", required=True)
    cfg_sub.add_parser("show", help="Show current PC bridge configuration (token masked)")
    p_cfg_set = cfg_sub.add_parser("set", help="Set a PC bridge configuration field")
    p_cfg_set.add_argument("key", choices=list(PcBridgeConfig.__dataclass_fields__.keys()))
    p_cfg_set.add_argument("value")

    args = parser.parse_args(argv)

    try:
        if args.cmd == "config":
            cfg = load_config()
            if args.cfg_cmd == "show":
                out = masked_config_dict(cfg)
                out["configPath"] = str(default_config_path())
                print(json.dumps(out, indent=2, ensure_ascii=False))
                return 0
            field_type = PcBridgeConfig.__dataclass_fields__[args.key].type
            val: Any = int(args.value) if field_type is int or field_type == "int" else args.value
            setattr(cfg, args.key, val)
            saved = save_config(cfg)
            print(json.dumps({"ok": True, "configPath": str(saved), "config": masked_config_dict(cfg)}, indent=2, ensure_ascii=False))
            return 0

        if args.cmd == "discover":
            adb_path = find_adb()
            adb_devices = [asdict(d) for d in list_adb_devices(adb_path)]
            mdns_phones = [asdict(p) for p in discover_mdns(timeout=args.timeout)]
            print(
                json.dumps(
                    {
                        "ok": True,
                        "adbPath": adb_path or "",
                        "adbDevices": adb_devices,
                        "mdnsPhones": mdns_phones,
                    },
                    indent=2,
                    ensure_ascii=False,
                )
            )
            return 0

        if args.cmd == "pair":
            res = run_pairing(
                code=args.code,
                host_spec=args.host,
                adb_pair_port=args.adb_port,
                client_name=args.name,
                include_key=not args.no_key,
                key_path=args.key,
                timeout=args.timeout,
            )
            print(json.dumps(res, indent=2, ensure_ascii=False))
            return 0

        cfg = load_config()
        with open_bridge_channel(cfg, via=args.via, wake_app=not args.no_wake) as ep:
            if args.cmd == "status":
                phone_status = probe_bridge_status(ep.base_url, timeout=3.0) or {}
                out = {
                    "ok": True,
                    "transport": ep.transport,
                    "detail": ep.detail,
                    "hasToken": bool(cfg.bridgeToken),
                    "phoneStatus": phone_status,
                }
                print(json.dumps(out, indent=2, ensure_ascii=False))
                return 0

            if not cfg.bridgeToken:
                raise RuntimeError(
                    "No bridge token saved on this PC. Run `quickssh-pc pair <6-digit-code>` "
                    "or `quickssh-pc config set bridgeToken <token>`."
                )

            if args.cmd == "tree":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/tree")
                print(text.rstrip())
                return 0 if code == 200 else 1

            if args.cmd == "export":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/export")
                if code != 200:
                    print(text.rstrip(), file=sys.stderr)
                    return 1
                if args.output:
                    Path(args.output).write_text(text, encoding="utf-8")
                    print(json.dumps({"ok": True, "exportedTo": args.output}, ensure_ascii=False))
                else:
                    print(text.rstrip())
                return 0

            if args.cmd == "apply":
                raw = _read_json_arg(args.file)
                qp: Dict[str, str] = {}
                if args.dry_run:
                    qp["dryRun"] = "1"
                if args.prune:
                    qp["prune"] = "1"
                qs = ("?" + urllib.parse.urlencode(qp)) if qp else ""
                code, text = bridge_api_call(ep, cfg.bridgeToken, "POST", f"/api/v2/apply{qs}", body=raw)
                print(text.rstrip())
                return 0 if code == 200 else 1

            if args.cmd == "call":
                raw = _read_json_arg(args.payload)
                code, text = bridge_api_call(ep, cfg.bridgeToken, "POST", f"/api/v2/{args.action.lstrip('/')}", body=raw)
                print(text.rstrip())
                return 0 if code == 200 else 1

            if args.cmd == "devices":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/devices")
                print(text.rstrip())
                return 0 if code == 200 else 1

            if args.cmd == "skill":
                code, text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/skill")
                print(text.rstrip())
                return 0 if code == 200 else 1

            if args.cmd == "add-tunnel":
                t_code, t_text = bridge_api_call(ep, cfg.bridgeToken, "GET", "/api/v2/tree")
                if t_code != 200:
                    print(t_text.rstrip(), file=sys.stderr)
                    return 1
                tree_data = json.loads(t_text)
                ws, candidates = find_workspace_in_tree(tree_data, args.workspace)
                if ws is None:
                    names = [f"{c['id']}: {c['_serverName']}/{c['name']}" for c in candidates]
                    raise RuntimeError(
                        f"Workspace '{args.workspace}' not uniquely matched. Candidates: {names or 'none'}"
                    )
                payload: Dict[str, Any] = {
                    "workspaceId": ws["id"],
                    "remoteHost": args.remote_host,
                    "remotePort": args.remote_port,
                    "localPort": args.local_port,
                    "direction": args.direction,
                    "autoStart": bool(args.auto_start),
                }
                if args.name:
                    payload["name"] = args.name
                if args.note:
                    payload["note"] = args.note
                c_code, c_text = bridge_api_call(ep, cfg.bridgeToken, "POST", "/api/v2/tunnels/create", body=payload)
                print(c_text.rstrip())
                return 0 if c_code == 200 else 1

            if args.cmd == "import-ssh-config":
                ssh_cfg_path = Path(args.ssh_config).expanduser()
                if not ssh_cfg_path.is_file():
                    raise RuntimeError(f"SSH config file not found: {ssh_cfg_path}")
                entries = parse_ssh_config(ssh_cfg_path.read_text(encoding="utf-8", errors="replace"))
                doc = build_workspace_document_from_ssh_config(
                    entries,
                    filter_pattern=args.filter,
                    folder_name=args.folder,
                    default_user=args.default_user,
                )
                qs = "" if args.apply else "?dryRun=1"
                code, text = bridge_api_call(ep, cfg.bridgeToken, "POST", f"/api/v2/apply{qs}", body=doc)
                result = {
                    "ok": code == 200,
                    "dryRun": not args.apply,
                    "matchedHosts": len(doc["servers"]),
                    "document": doc,
                    "phoneResponse": json.loads(text) if text.strip().startswith("{") else text,
                }
                print(json.dumps(result, indent=2, ensure_ascii=False))
                return 0 if code == 200 else 1

    except Exception as exc:
        print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False), file=sys.stderr)
        return 1

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
