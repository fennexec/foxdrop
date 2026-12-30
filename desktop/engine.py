"""FoxDrop engine for the packaged desktop apps (Linux AppImage, Windows).

It runs the one and only protocol implementation, linux/foxdrop, UNCHANGED, and replaces just the parts that depend on
the operating system: where the key is protected, how network adapters are listed, which file names are legal.
Built as `foxdrop-cli`: the same commands as `foxdrop` (pair, listen, send, devices, …).

With FOXDROP_GUI=1 it talks to the window (gui.py) instead of a terminal: one JSON object per line on stdout,
answers one per line on stdin. If the window goes away (stdin closes) the engine exits.
"""
# Everything linux/foxdrop imports is named here, so that the bundler (PyInstaller) includes it.
import argparse, base64, hashlib, hmac, ipaddress, json, os, queue, re, secrets, select, shutil, socket, ssl  # noqa: E401,F401
import struct, subprocess, sys, tempfile, threading, time, types, urllib.parse  # noqa: E401,F401
import importlib.machinery
import importlib.util
from pathlib import Path

WINDOWS = sys.platform == "win32"
FROZEN = getattr(sys, "frozen", False)
GUI = os.environ.get("FOXDROP_GUI") == "1"


def clean_environment():
    """The bundle's own libraries must not leak into the system tools we start (notify-send, nmcli, xdg-open…)."""
    if FROZEN and not WINDOWS:
        orig = os.environ.pop("LD_LIBRARY_PATH_ORIG", None)
        if orig:
            os.environ["LD_LIBRARY_PATH"] = orig
        elif sys._MEIPASS in os.environ.get("LD_LIBRARY_PATH", ""):
            del os.environ["LD_LIBRARY_PATH"]


def core_file():
    return Path(sys._MEIPASS) / "core" / "foxdrop" if FROZEN else Path(__file__).resolve().parents[1] / "linux" / "foxdrop"


def load_core():
    if WINDOWS:
        os.environ.setdefault("FOXDROP_HOME", str(Path(os.environ["LOCALAPPDATA"]) / "FoxDrop"))
        sys.modules.setdefault("fcntl", _windows_fcntl())
    loader = importlib.machinery.SourceFileLoader("foxdrop_core", str(core_file()))
    core = importlib.util.module_from_spec(importlib.util.spec_from_loader("foxdrop_core", loader))
    sys.dont_write_bytecode = True
    loader.exec_module(core)
    _own_key_generation(core)
    if WINDOWS:
        _adapt_to_windows(core)
    return core


# ----------------------------------------------------------------- identity (both systems)

def _own_key_generation(core):
    """Create the identity with the bundled library instead of the `openssl` program (same key type and certificate
    fields), so nothing has to be installed. Storing the key stays the core's job."""
    original = core.ensure_identity

    def ensure_identity(cfg):
        core.HOME.mkdir(parents=True, exist_ok=True)
        with open(core.HOME / ".identity.lock", "w") as lock:
            core.fcntl.flock(lock, core.fcntl.LOCK_EX)
            if not core.IDCRT.exists() or core.key_store() == "none":
                key, cert = new_identity(re.sub(r"[^A-Za-z0-9 ._-]", "_", cfg["name"]) or "foxdrop")
                core.IDCRT.write_bytes(cert)
                core.store_key(key)
        return original(cfg)
    core.ensure_identity = ensure_identity


def new_identity(cn):
    import datetime
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])
    now = datetime.datetime.now(datetime.timezone.utc)
    # A fixed start date: if this computer's clock is ahead right now (typical when Linux and Windows share a PC), a start
    # of "now" would make other devices refuse the certificate as "not yet valid" even after the clock is corrected.
    # Trust comes from the pinned fingerprint, not from the dates.
    usage = dict.fromkeys(("content_commitment", "key_encipherment", "data_encipherment", "key_agreement",
                           "key_cert_sign", "crl_sign", "encipher_only", "decipher_only"), False)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(datetime.datetime(2020, 1, 1)).not_valid_after(now + datetime.timedelta(days=7300))
            .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), False)
            .add_extension(x509.BasicConstraints(ca=True, path_length=None), True)
            .add_extension(x509.KeyUsage(digital_signature=True, **usage), False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH, ExtendedKeyUsageOID.CLIENT_AUTH]), False)
            .sign(key, hashes.SHA256()))
    return (key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                              serialization.NoEncryption()),
            cert.public_bytes(serialization.Encoding.PEM))


# ----------------------------------------------------------------- Windows

def _windows_fcntl():
    """fcntl.flock for the identity lock file (released when the file is closed)."""
    import msvcrt
    m = types.ModuleType("fcntl")
    m.LOCK_EX = 2

    def flock(f, _how):
        for _ in range(60):
            try:
                f.seek(0)
                return msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
            except OSError:
                time.sleep(0.5)
        raise OSError("another FoxDrop process holds the identity lock")
    m.flock = flock
    return m


def dpapi(data, protect):
    """Windows Data Protection: encrypted for this Windows user on this computer; a copied file is useless elsewhere."""
    import ctypes
    from ctypes import wintypes

    class Blob(ctypes.Structure):
        _fields_ = [("n", wintypes.DWORD), ("p", ctypes.POINTER(ctypes.c_char))]

    def blob(b):
        return Blob(len(b), ctypes.cast(ctypes.create_string_buffer(b, len(b)), ctypes.POINTER(ctypes.c_char)))
    crypt32, kernel32 = ctypes.WinDLL("crypt32", use_last_error=True), ctypes.WinDLL("kernel32")
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    src, salt, out = blob(data), blob(b"foxdrop-identity"), Blob()
    fn = crypt32.CryptProtectData if protect else crypt32.CryptUnprotectData
    if not fn(ctypes.byref(src), None, ctypes.byref(salt), None, None, 0x1, ctypes.byref(out)):     # no UI
        raise OSError(f"Windows Data Protection error {ctypes.get_last_error()}")
    try:
        return ctypes.string_at(out.p, out.n)
    finally:
        kernel32.LocalFree(out.p)


def windows_adapters():
    """[{ip, mask, gateway, type, desc}] of every connected IPv4 adapter (no loopback)."""
    import ctypes
    from ctypes import wintypes

    class IpString(ctypes.Structure):
        pass
    IpString._fields_ = [("next", ctypes.POINTER(IpString)), ("ip", ctypes.c_char * 16), ("mask", ctypes.c_char * 16),
                         ("context", wintypes.DWORD)]

    class Adapter(ctypes.Structure):
        pass
    Adapter._fields_ = [("next", ctypes.POINTER(Adapter)), ("combo", wintypes.DWORD), ("name", ctypes.c_char * 260),
                        ("desc", ctypes.c_char * 132), ("addrlen", wintypes.UINT), ("addr", ctypes.c_ubyte * 8),
                        ("index", wintypes.DWORD), ("type", wintypes.UINT), ("dhcp", wintypes.UINT),
                        ("current", ctypes.c_void_p), ("ips", IpString), ("gateways", IpString), ("dhcpserver", IpString),
                        ("wins", wintypes.BOOL), ("wins1", IpString), ("wins2", IpString),
                        ("obtained", ctypes.c_int64), ("expires", ctypes.c_int64)]
    size, fn = wintypes.ULONG(0), ctypes.WinDLL("iphlpapi").GetAdaptersInfo
    fn(None, ctypes.byref(size))
    if not size.value:
        return []
    buf = ctypes.create_string_buffer(size.value + 4096)
    size = wintypes.ULONG(len(buf))
    if fn(buf, ctypes.byref(size)):
        return []
    out, a = [], ctypes.cast(buf, ctypes.POINTER(Adapter))
    while a:
        ad, node = a.contents, a.contents.ips
        gw = ad.gateways.ip.decode("ascii", "replace")
        while True:
            ip = node.ip.decode("ascii", "replace")
            if ip and ip != "0.0.0.0":
                out.append({"ip": ip, "mask": node.mask.decode("ascii", "replace"), "type": ad.type,
                            "gateway": gw if gw not in ("", "0.0.0.0") else None,
                            "desc": ad.desc.decode("mbcs" if WINDOWS else "latin-1", "replace")})
            if not node.next:
                break
            node = node.next.contents
        a = ad.next
    return out


VPN_OR_TETHER = re.compile(r"\btap\b|tap-|tunnel|wireguard|wintun|\bvpn\b|zerotier|tailscale|remote ndis|usbncm|"
                           r"apple mobile device|bluetooth", re.I)
VIRTUAL = re.compile(r"virtual|vmware|virtualbox|hyper-v|docker|npcap", re.I)


def pairing_adapters(adapters):
    """Real links only: no VPN, no USB tethering; a virtual adapter only if it is the way out (a Hyper-V switch
    bridged onto the real network card takes over that card's address)."""
    return [a for a in adapters if a["type"] in (6, 71) and not VPN_OR_TETHER.search(a["desc"])
            and (a["gateway"] or not VIRTUAL.search(a["desc"]))]


RESERVED = re.compile(r"^(con|prn|aux|nul|conin\$|conout\$|com[0-9\u00b9\u00b2\u00b3]|lpt[0-9\u00b9\u00b2\u00b3])\s*(\.|$)", re.I)


def windows_part(x):
    """One received name made legal on Windows. This is a security rule too: `C:x` would leave the download folder,
    `a.txt:b` would write a hidden stream, `NUL` is a device, and Windows silently drops trailing dots and spaces."""
    x = re.sub(r'[<>:"|?*]', "_", x)
    x = re.sub(r"[. ]+$", lambda m: "_" * len(m.group()), x)
    return "_" + x if RESERVED.match(x) else x


def _windows_socket_module():
    """The socket module with two Windows differences evened out: SO_REUSEADDR there lets any program take over our
    port (exclusive use is what Linux means by it), and a UDP socket reports 'connection reset' when an earlier
    packet found nobody, which only means: no answer yet."""
    class Socket(socket.socket):
        def setsockopt(self, *a):
            if a[:2] == (socket.SOL_SOCKET, socket.SO_REUSEADDR):
                a = (socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            return super().setsockopt(*a)

        def recvfrom(self, *a):
            try:
                return super().recvfrom(*a)
            except ConnectionResetError:
                raise socket.timeout("no answer yet") from None
    m = types.ModuleType("socket")
    m.__dict__.update(socket.__dict__)
    m.socket = Socket
    return m


def _adapt_to_windows(core):
    core.socket = _windows_socket_module()

    # ---- the private key: Data Protection API in the role systemd-creds has on Linux
    def creds(*a, data=None):
        try:
            if "encrypt" in a:
                Path(a[-1]).write_bytes(dpapi(data, True))
                return subprocess.CompletedProcess(a, 0, b"", b"")
            return subprocess.CompletedProcess(a, 0, dpapi(Path(a[-2]).read_bytes(), False), b"")
        except OSError as e:
            return subprocess.CompletedProcess(a, 1, b"", str(e).encode())
    core.creds = creds
    core.creds_ok = lambda: os.environ.get("FOXDROP_KEY_STORE") != "file"

    def load_identity(ctx):
        # OpenSSL only reads keys from files and Windows has no in-memory files: write it encrypted with a one-time
        # password that never leaves this process, and delete it at once.
        from cryptography.hazmat.primitives import serialization
        password = secrets.token_hex(32).encode()
        key = serialization.load_pem_private_key(core.identity_key(), None)
        tmp = core.HOME / f".key-{secrets.token_hex(8)}.tmp"
        try:
            tmp.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                              serialization.BestAvailableEncryption(password)))
            ctx.load_cert_chain(core.IDCRT, tmp, password)
        finally:
            tmp.unlink(missing_ok=True)
    core.load_identity = load_identity

    # ---- network
    def local_ips():
        ads = windows_adapters()
        ips = [a["ip"] for a in sorted(pairing_adapters(ads), key=lambda a: a["gateway"] is None) if core.is_local(a["ip"])]
        return list(dict.fromkeys(ips)) or ["127.0.0.1"]

    def broadcast_addrs():
        out = ["255.255.255.255"]
        for a in windows_adapters():
            try:
                out.append(str(ipaddress.ip_interface(f"{a['ip']}/{a['mask']}").network.broadcast_address))
            except ValueError:
                pass
        return out
    core.local_ips, core.broadcast_addrs = local_ips, broadcast_addrs
    core.default_gateway = lambda: next((a["gateway"] for a in pairing_adapters(windows_adapters()) if a["gateway"]), None)

    # ---- Wi-Fi Direct and the Bluetooth doorbell are Linux-only for now: say nothing about them to other devices
    core.p2p_identity = lambda: {}
    core.direct_any = lambda peer, ring=False: (None, None)
    core.direct_down = lambda: None
    core.doorbell = lambda my_id: None
    core.offer_wifi_direct_setup = lambda: None

    # ---- names
    checked, wire_name = core.safe_parts, core.wire_name
    core.safe_parts = lambda p: [windows_part(x) for x in checked(p)]
    core.wire_name = lambda s, limit=200: wire_name(s.encode("utf-16", "surrogatepass").decode("utf-16", "replace"), limit)

    # ---- received files: marked as "from another computer", like a browser does with downloads, so that Windows
    # checks a program before its first start (stored next to the file on NTFS; other file systems can't, no harm)
    place = core.place

    def place_marked(tmp, dest_root, parts):
        target = place(tmp, dest_root, parts)
        try:
            with open(target + ":Zone.Identifier", "w", encoding="ascii") as f:
                f.write("[ZoneTransfer]\r\nZoneId=3\r\n")
        except OSError:
            pass
        return target
    core.place = place_marked

    # ---- terminal and status
    core.read_line = Answers().line

    def cmd_status(args):
        cfg = core.load_config()
        st = {"enabled": bool(cfg.get("enabled", True)), "receiving": port_taken(core.PORT), "name": cfg["name"],
              "key": {"tpm": "windows"}.get(core.key_store(), core.key_store()), "download_dir": cfg["download_dir"],
              "devices": [{"name": p["name"], "id": p["id"][:16]} for p in core.load_peers()]}
        print(json.dumps(st) if args.json else
              f"FoxDrop is {'on' if st['enabled'] else 'off'}, receiver {'running' if st['receiving'] else 'stopped'}, "
              f"{len(st['devices'])} paired device(s)")
    core.cmd_status = cmd_status


def port_taken(port):
    """Is something listening on our TCP port? Tested by binding: connecting would count as a failed knock."""
    s = socket.socket()
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE if WINDOWS else socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", port))
        return False
    except OSError:
        return True
    finally:
        s.close()


# ----------------------------------------------------------------- talking to the window

class Answers:
    """Lines from stdin, read by a thread (Windows can't select() on stdin). Started on first use."""

    def __init__(self, on_end=None):
        self.q, self.on_end, self.started, self.lock = queue.Queue(), on_end, False, threading.Lock()

    def start(self):
        with self.lock:
            if not self.started:
                self.started = True
                threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in sys.stdin:
            self.q.put(line.rstrip("\r\n"))
        self.q.put(None)
        if self.on_end:
            self.on_end()

    def line(self, timeout):
        self.start()
        try:
            return self.q.get(timeout=max(0, timeout))
        except queue.Empty:
            return None


EMIT_LOCK = threading.Lock()


def emit(ev, **kw):
    with EMIT_LOCK:
        sys.stdout.write(json.dumps({"ev": ev, **kw}) + "\n")
        sys.stdout.flush()


PROGRESS = re.compile(r"^\s*(\d+)%\s+(.*?)\s*$")
SHORT = re.compile(r"^Short code.*?:\s*(\d+-\d{4}-\d{4})")


def attach_gui(core):
    answers = Answers(on_end=lambda: os._exit(0))      # the window is gone: so are we
    answers.start()

    def say(*a, **kw):
        text = " ".join(map(str, a)).strip()
        m, s = PROGRESS.match(text), SHORT.match(text)
        if m:
            emit("progress", pct=int(m.group(1)), name=m.group(2))
        elif text.startswith("foxdrop://pair?"):
            emit("uri", uri=text)
        elif s:
            emit("short", code=s.group(1))
        elif text:
            emit("info", text=text)
    core.print = say
    core.log = lambda *a: emit("log", text=" ".join(map(str, a)).strip())

    def typed_confirm(mine, theirs, timeout, tries=3):
        emit("code", mine=mine, timeout=timeout)
        end = time.time() + timeout
        for left in range(tries - 1, -1, -1):
            got = re.sub(r"\D", "", answers.line(end - time.time()) or "")
            if not got:
                return False
            if hmac.compare_digest(got.encode(), theirs.replace(" ", "").encode()):
                emit("code_ok")
                return True
            emit("code_wrong", left=left, own=got == mine.replace(" ", ""))
        return False
    core.typed_confirm = typed_confirm

    def ask_user(cfg, peer, entries, total):
        rid, end = secrets.token_hex(8), time.time() + 60
        emit("ask", id=rid, name=peer["name"], count=len(entries), total=core.human(total),
             files=["/".join(p) for p, _ in entries[:200]])
        while (left := end - time.time()) > 0:
            answer = answers.line(left)
            if answer in (rid + " yes", rid + " no"):       # anything else belongs to an earlier question
                return answer.endswith("yes")
        emit("ask_over", id=rid)
        return False
    core.ask_user = ask_user
    core.notifier = lambda enabled: (lambda title, body="", urgency="normal":
                                     emit("note", title=title, body=body) if enabled else None)
    return answers


def main():
    clean_environment()
    for s in (sys.stdin, sys.stdout, sys.stderr):
        if s is not None:
            s.reconfigure(encoding="utf-8", errors="replace")
    core = load_core()
    if not GUI:
        return core.main()
    answers = attach_gui(core)
    if "--files-from-stdin" in sys.argv:                    # any number of files (command lines are limited)
        i = sys.argv.index("--files-from-stdin")
        sys.argv[i:i + 1] = json.loads(answers.line(10) or "[]")
    try:
        core.main()
    except SystemExit as e:
        if isinstance(e.code, str):
            emit("error", text=e.code)
            sys.exit(1)
        raise
    except Exception as e:                                  # never a silent end
        emit("error", text=f"{type(e).__name__}: {e}")
        sys.exit(1)


if __name__ == "__main__":
    main()
