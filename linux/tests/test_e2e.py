#!/usr/bin/env python3
"""End-to-end tests: two FoxDrop identities on localhost (A = 'PC', B = 'phone').
Run: python3 linux/tests/test_e2e.py"""
import hashlib
import hmac
import ipaddress
import json
import os
import queue
import re
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from pathlib import Path

FOXDROP = str(Path(__file__).resolve().parents[1] / "foxdrop")
STUBS = tempfile.mkdtemp()
# The receiver asks through notify-send; in the tests a stub answers "Accept" (there is no auto-accept any more).
with open(os.path.join(STUBS, "notify-send"), "w") as f:
    f.write("#!/bin/sh\necho accept\n")
os.chmod(os.path.join(STUBS, "notify-send"), 0o755)
CODE_RE = re.compile(r"Your code \(type it on the other device\):\s+(\d{3} \d{3})")
PORT_A, PAIR_A = 47913, 47914
PORT_B = 47915


def free_wait(port):
    for _ in range(100):
        try:
            socket.create_connection(("127.0.0.1", port), timeout=0.2).close()
            return
        except OSError:
            time.sleep(0.05)
    raise RuntimeError("port never opened")


class Dev:
    def __init__(self, tmp, name, port, pair_port):
        self.home = Path(tmp) / name
        self.dl = Path(tmp) / (name + "-downloads")
        self.env = dict(os.environ, FOXDROP_HOME=str(self.home), FOXDROP_PORT=str(port),
                        FOXDROP_PAIR_PORT=str(pair_port), PATH=STUBS + ":/usr/bin:/bin",
                        FOXDROP_KEY_STORE="file")      # test identities stay out of the user's TPM (test 20 covers it)
        self.name = name
        self.run("config", "--name", name, "--download-dir", str(self.dl))

    def run(self, *a, **kw):
        return subprocess.run([sys.executable, FOXDROP, *a], env=self.env, capture_output=True, text=True,
                              timeout=60, **kw)

    def popen(self, *a):
        return subprocess.Popen([sys.executable, FOXDROP, *a], env=self.env, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, stdin=subprocess.PIPE, text=True)

    def interactive(self, *a):
        """A running foxdrop whose stdout lines arrive in a queue (None at the end)."""
        p = self.popen(*a)
        p.lines, p.seen = queue.Queue(), []

        def read():
            for line in p.stdout:
                p.lines.put(line)
            p.lines.put(None)
        threading.Thread(target=read, daemon=True).start()
        return p


def wait_line(p, pattern, timeout=20):
    end = time.time() + timeout
    while time.time() < end:
        try:
            line = p.lines.get(timeout=0.1)
        except queue.Empty:
            continue
        if line is None:
            break
        p.seen.append(line)
        m = re.search(pattern, line)
        if m:
            return m
    raise AssertionError(f"no line matching {pattern!r} in: {''.join(p.seen)}")


def converse(host_p, join_p, host_answer="y", joiner_answer="y"):
    """Each side shows its code; each 'user' types the code the OTHER side shows ("y"), just presses Enter ("n") or
    types a wrong code three times ("wrong"). Returns (host result, joiner result, {side: shown code})."""
    codes = {"host": wait_line(host_p, CODE_RE).group(1), "joiner": wait_line(join_p, CODE_RE).group(1)}
    for p, answer, other in ((host_p, host_answer, codes["joiner"]), (join_p, joiner_answer, codes["host"])):
        try:
            p.stdin.write({"y": other + "\n", "n": "\n", "wrong": "000 000\n" * 3}[answer])
            p.stdin.flush()
        except BrokenPipeError:
            pass
    results = []
    for p in (host_p, join_p):
        p.wait(timeout=30)
        rest = []
        while True:
            try:
                line = p.lines.get(timeout=2)
            except queue.Empty:
                break
            if line is None:
                break
            rest.append(line)
        results.append(types.SimpleNamespace(returncode=p.returncode, stdout="".join(p.seen + rest),
                                             stderr=p.stderr.read()))
    return results[0], results[1], codes


def pair(host, joiner, pair_port, host_answer="y", joiner_answer="y"):
    """host shows the link, joiner joins; both type each other's code. Returns
    (host returncode, host output, joiner result, codes)."""
    p = host.interactive("pair", "--host", "127.0.0.1", "--timeout", "30")
    uri = wait_line(p, r"^(foxdrop://pair\?\S+)").group(1)     # skips the QR code printed when qrencode is installed
    free_wait(pair_port)
    j = joiner.interactive("pair", "--uri", uri)
    h, r, codes = converse(p, j, host_answer, joiner_answer)
    return h.returncode, h.stdout + h.stderr, r, codes


def load_module(home, port):
    import importlib.machinery, importlib.util
    os.environ.update(FOXDROP_HOME=str(home), FOXDROP_PORT=str(port))
    loader = importlib.machinery.SourceFileLoader("fd_mod", FOXDROP)
    fd = importlib.util.module_from_spec(importlib.util.spec_from_loader("fd_mod", loader))
    loader.exec_module(fd)
    return fd


class E2E(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.mkdtemp()
        cls.a = Dev(cls.tmp, "pc", PORT_A, PAIR_A)
        cls.b = Dev(cls.tmp, "phone", PORT_B, PAIR_A)
        # pair: A shows QR, B joins, both confirm the code
        rc, out, r, cls.codes = pair(cls.a, cls.b, PAIR_A)
        assert rc == 0 and r.returncode == 0, out + r.stderr + r.stdout
        cls.listener = cls.a.popen("listen", "--bind", "127.0.0.1", "--no-mdns", "--no-doorbell")
        free_wait(PORT_A)

    @classmethod
    def tearDownClass(cls):
        cls.listener.terminate()

    def src(self, name, data):
        p = Path(self.tmp) / "src" / name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(data)
        return p

    def send(self, *paths):
        return self.b.run("send", "pc", *map(str, paths), "--addr", f"127.0.0.1:{PORT_A}")

    def test_0_pairing_codes_match_and_keys_shared(self):
        self.assertNotEqual(self.codes["host"], self.codes["joiner"])     # two codes: nobody can copy their own
        a = json.loads(next((self.a.home / "peers").glob("*.json")).read_text())
        b = json.loads(next((self.b.home / "peers").glob("*.json")).read_text())
        self.assertEqual(len(a["dk"]), 64)
        self.assertEqual(a["dk"], b["dk"])

    def test_1_send_files_and_folder(self):
        big = os.urandom(5_000_000)
        f1 = self.src("big.bin", big)
        f2 = self.src("note.txt", b"hello")
        self.src("album/a/1.jpg", b"one")
        self.src("album/2.jpg", b"two")
        r = self.send(f1, f2, Path(self.tmp) / "src" / "album")
        self.assertEqual(r.returncode, 0, r.stderr)
        d = self.a.dl
        self.assertEqual((d / "big.bin").read_bytes(), big)
        self.assertEqual((d / "note.txt").read_bytes(), b"hello")
        self.assertEqual((d / "album/a/1.jpg").read_bytes(), b"one")
        self.assertEqual((d / "album/2.jpg").read_bytes(), b"two")
        self.assertEqual([p for p in d.rglob("*.part")], [])

    def test_2_never_overwrites(self):
        f = self.src("dup.txt", b"v2")
        (self.a.dl).mkdir(exist_ok=True)
        (self.a.dl / "dup.txt").write_bytes(b"v1")
        self.assertEqual(self.send(f).returncode, 0)
        self.assertEqual((self.a.dl / "dup.txt").read_bytes(), b"v1")
        self.assertEqual((self.a.dl / "dup (1).txt").read_bytes(), b"v2")

    def test_3_unpaired_device_is_rejected(self):
        c = Dev(self.tmp, "stranger", 47916, 47917)
        # fake pairing record: stranger knows PC's cert (public) but PC doesn't know stranger
        pc_pem = (self.a.home / "identity.pem").read_text()
        ssl_fp = hashlib.sha256(ssl.PEM_cert_to_DER_cert(pc_pem)).hexdigest()
        (c.home / "peers").mkdir(parents=True, exist_ok=True)
        (c.home / "peers" / f"{ssl_fp}.json").write_text(json.dumps(
            {"id": ssl_fp, "name": "pc", "pem": pc_pem, "addrs": [], "port": PORT_A}))
        c.run("config")  # ensures identity exists
        f = self.src("evil.txt", b"x")
        r = c.run("send", "pc", str(f), "--addr", f"127.0.0.1:{PORT_A}")
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse((self.a.dl / "evil.txt").exists())

    def test_4_wrong_server_certificate_is_rejected(self):
        # an impostor listening where the phone expects the PC
        imp = Dev(self.tmp, "impostor", 47918, 47919)
        imp.run("config")
        # give the impostor the phone as a peer so its handshake would otherwise succeed
        b_pem = (self.b.home / "identity.pem").read_text()
        bid = hashlib.sha256(ssl.PEM_cert_to_DER_cert(b_pem)).hexdigest()
        (imp.home / "peers").mkdir(parents=True, exist_ok=True)
        (imp.home / "peers" / f"{bid}.json").write_text(json.dumps(
            {"id": bid, "name": "phone", "pem": b_pem, "addrs": [], "port": PORT_B}))
        subprocess.run([sys.executable, FOXDROP, "config"], env=imp.env, capture_output=True)
        p = subprocess.Popen([sys.executable, FOXDROP, "listen", "--bind", "127.0.0.1", "--no-mdns", "--no-doorbell"],
                             env=imp.env, stderr=subprocess.PIPE, stdout=subprocess.PIPE)
        try:
            free_wait(47918)
            f = self.src("secret.txt", b"secret")
            r = self.b.run("send", "pc", str(f), "--addr", "127.0.0.1:47918")
            self.assertNotEqual(r.returncode, 0)
            self.assertFalse(list(imp.dl.rglob("secret.txt")) if imp.dl.exists() else [])
        finally:
            p.terminate()

    def knock(self, nonce=None, window=None):
        """B's knock for A (PROTOCOL.md "Knock"), written out by hand."""
        peer = json.loads(next((self.b.home / "peers").glob("*.json")).read_text())
        nonce = nonce or os.urandom(16)
        w = int(time.time()) // 30 if window is None else window
        return nonce + hmac.new(bytes.fromhex(peer["dk"]), b"FDKN3" + bytes.fromhex(peer["id"]) + nonce
                                + struct.pack(">Q", w), hashlib.sha256).digest()[:16]

    def raw_client(self, knock=None):
        """B's real certificate, hand-written protocol, to throw malicious frames at A."""
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        ctx.load_cert_chain(self.b.home / "identity.pem", self.b.home / "identity.key")
        raw = socket.create_connection(("127.0.0.1", PORT_A), timeout=5)
        raw.sendall(self.knock() if knock is None else knock)
        return ctx.wrap_socket(raw)

    @staticmethod
    def frame(obj):
        b = json.dumps(obj).encode()
        return struct.pack(">I", len(b)) + b

    def reply(self, s):
        n = struct.unpack(">I", s.recv(4))[0]
        return json.loads(s.recv(n))

    def test_5_path_traversal_blocked(self):
        for bad in ["../evil", "/etc/cron.d/x", "a/../../x", "a//b", "..", ".", "a\\b", "", "x\x00y"]:
            s = self.raw_client()
            try:
                s.sendall(self.frame({"type": "offer", "files": [{"path": bad, "size": 1}]}))
                try:
                    r = s.recv(4)
                except OSError:
                    r = b""
                self.assertEqual(r, b"", f"server answered for {bad!r}")   # connection dropped, no accept
            finally:
                s.close()
        self.assertFalse((Path(self.tmp) / "evil").exists())

    def test_6_corrupted_file_is_discarded(self):
        s = self.raw_client()
        data = b"payload"
        s.sendall(self.frame({"type": "offer", "files": [{"path": "corrupt.bin", "size": len(data)}]}))
        self.assertEqual(self.reply(s)["type"], "accept")
        s.sendall(data + b"\x00" * 32)                # wrong checksum
        r = self.reply(s)
        s.close()
        self.assertFalse(r["ok"])
        time.sleep(0.2)
        self.assertFalse((self.a.dl / "corrupt.bin").exists())
        self.assertEqual(list(self.a.dl.glob(".foxdrop-*")), [])

    def test_7_oversize_and_bad_sizes(self):
        s = self.raw_client()
        s.sendall(self.frame({"type": "offer", "files": [{"path": "x", "size": 10 ** 15}]}))
        self.assertEqual(self.reply(s)["type"], "reject")
        self.assertFalse(s.session.has_ticket)        # no TLS session resumption
        s.close()
        for bad in [-1, "5", True, 1.5]:
            s = self.raw_client()
            s.sendall(self.frame({"type": "offer", "files": [{"path": "x", "size": bad}]}))
            try:
                self.assertEqual(s.recv(4), b"")
            except OSError:
                pass
            s.close()

    def test_8_tls12_refused(self):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        with self.assertRaises((ssl.SSLError, OSError)):
            ctx.wrap_socket(socket.create_connection(("127.0.0.1", PORT_A), timeout=5))

    def test_9_udp_discovery(self):
        """Keyed discovery: answers only a fresh probe for this device under a paired key, once."""
        fd = load_module(Path(self.tmp) / "udp", 47931)
        fp, dk = hashlib.sha256(b"some device").hexdigest(), os.urandom(32)
        threading.Thread(target=fd.udp_responder, args=(fp, "127.0.0.1", [dk]), daemon=True).start()
        time.sleep(0.3)
        look = lambda peer, t=0.6: fd.udp_lookup(dict(port=47931, **peer), targets=["127.0.0.1"], timeout=t)
        self.assertEqual(look({"id": fp, "dk": dk.hex()}, 1), [("127.0.0.1", 47931)])
        self.assertEqual(look({"id": fp, "dk": os.urandom(32).hex()}), [])                  # stranger's key
        self.assertEqual(look({"id": hashlib.sha256(b"x").hexdigest(), "dk": dk.hex()}), [])  # other device
        self.assertEqual(look({"id": fp}), [])                                                # no key: no probe
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(0.5)
        w = int(time.time()) // fd.DISCO_WINDOW
        probe = fd.disco_packet(dk, b"Q", fp, os.urandom(16), w)
        self.assertEqual(len(probe), 32)
        answers = 0
        for _ in range(2):                                                                    # replay
            s.sendto(probe, ("127.0.0.1", 47931))
            try:
                s.recvfrom(256)
                answers += 1
            except socket.timeout:
                pass
        self.assertEqual(answers, 1)
        s.sendto(fd.disco_packet(dk, b"Q", fp, os.urandom(16), w - 120), ("127.0.0.1", 47931))
        with self.assertRaises(socket.timeout):                                               # stale
            s.recvfrom(256)
        s.close()

    def test_10_pairing_not_confirmed_saves_nothing(self):
        for host_answer, joiner_answer in (("n", "y"), ("y", "n"), ("wrong", "y"), ("y", "wrong")):
            h = Dev(self.tmp, f"h{host_answer}{joiner_answer}", 47940, 47941)
            j = Dev(self.tmp, f"j{host_answer}{joiner_answer}", 47942, 47941)
            rc, out, r, _ = pair(h, j, 47941, host_answer, joiner_answer)
            self.assertNotEqual(rc, 0, out)
            self.assertNotEqual(r.returncode, 0)
            self.assertEqual(list((h.home / "peers").glob("*.json")) if (h.home / "peers").exists() else [], [])
            self.assertEqual(list((j.home / "peers").glob("*.json")) if (j.home / "peers").exists() else [], [])
            time.sleep(0.5)

    def test_11_local_only_policy(self):
        fd = load_module(Path(self.tmp) / "pol", 47951)
        for ip in ["127.0.0.1", "10.42.0.1", "192.168.49.1", "172.16.5.4", "169.254.3.3", "fe80::1", "::1"]:
            self.assertTrue(fd.is_local(ip), ip)
        for ip in ["8.8.8.8", "1.1.1.1", "100.64.0.1", "0.0.0.0", "224.0.0.1", "2a00:1450::1", "nonsense"]:
            self.assertFalse(fd.is_local(ip), ip)
        g = fd.FailGate(limit=3, window=60, ban=60)
        for _ in range(3):
            self.assertTrue(g.allowed("192.168.1.9"))
            g.failed("192.168.1.9")
        self.assertFalse(g.allowed("192.168.1.9"))
        self.assertTrue(g.allowed("192.168.1.10"))
        for _ in range(5):
            g.failed("127.0.0.1")
        self.assertTrue(g.allowed("127.0.0.1"))
        r = self.b.run("send", "pc", str(self.src("n.txt", b"n")), "--addr", "8.8.8.8:47913")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("not a local address", r.stderr)


    def test_12_wifi_direct_address_exchange(self):
        """A paired device's Wi-Fi Direct address is learned over TLS; anything malformed is ignored."""
        rec = lambda: json.loads(next((self.a.home / "peers").glob("*.json")).read_text())
        for sent, want in (("AA:BB:CC:DD:EE:01", "aa:bb:cc:dd:ee:01"), ("../../evil", "aa:bb:cc:dd:ee:01"),
                           ("aa:bb:cc:dd:ee:ff:00", "aa:bb:cc:dd:ee:01"), (12345, "aa:bb:cc:dd:ee:01"),
                           ("02:00:00:00:00:00", "aa:bb:cc:dd:ee:01")):                # Android's hidden-address placeholder
            s = self.raw_client()
            data = b"p2p"
            s.sendall(self.frame({"type": "offer", "p2p": sent, "files": [{"path": "p2p.txt", "size": len(data)}]}))
            r = self.reply(s)
            self.assertEqual(r["type"], "accept")
            self.assertIn("p2p", r)                                   # our own address (None without Wi-Fi Direct)
            s.sendall(data + hashlib.sha256(data).digest())
            self.assertTrue(self.reply(s)["ok"])
            s.close()
            self.assertEqual(rec().get("p2p"), want, sent)
        fd = load_module(Path(self.tmp) / "p2p", 47961)
        self.assertIsNone(fd.p2p_mac("not a mac"))
        self.assertEqual(fd.p2p_mac("4E:06:C8:31:45:EE"), "4e:06:c8:31:45:ee")
        self.assertIsNone(fd.direct_link({"name": "x", "id": "0" * 64}))      # unknown address: no radio activity
        s = self.raw_client()                                    # the phone's Wi-Fi Direct name, sanitised
        s.sendall(self.frame({"type": "offer", "p2p_name": "Android_\x1bNyPp\n", "files": [{"path": "n.txt", "size": 1}]}))
        self.assertEqual(self.reply(s)["type"], "accept")
        s.sendall(b"n" + hashlib.sha256(b"n").digest())
        self.assertTrue(self.reply(s)["ok"])
        s.close()
        self.assertEqual(rec().get("p2p_name"), "Android_NyPp")
        self.assertEqual(fd.p2p_mac("02:00:00:00:00:00"), None)


    def test_13_bluetooth_doorbell_token(self):
        """Only a fresh token keyed for this receiver by a paired device rings; nothing else does."""
        fd = load_module(Path(self.tmp) / "bell", 47971)
        me, other = hashlib.sha256(b"pc").hexdigest(), hashlib.sha256(b"other pc").hexdigest()
        dk = os.urandom(32)
        peers = [{"id": "aa" * 32, "name": "phone", "dk": dk.hex()}, {"id": "bb" * 32, "name": "old"}]
        now = 1_800_000_000
        ring = lambda t, recv=me, key=dk: fd.bell_tag(key, recv, t // fd.BELL_WINDOW)
        self.assertEqual(len(ring(now)), 16)                                                 # tag only, no marker
        self.assertEqual(fd.bell_match(ring(now), peers, me, now)["name"], "phone")
        self.assertEqual(fd.bell_match(ring(now - 30), peers, me, now)["name"], "phone")     # clock skew
        self.assertIsNone(fd.bell_match(ring(now - 120), peers, me, now))                    # stale
        self.assertIsNone(fd.bell_match(ring(now, other), peers, me, now))                   # for another PC
        self.assertIsNone(fd.bell_match(ring(now, key=os.urandom(32)), peers, me, now))      # stranger
        self.assertIsNone(fd.bell_match(fd.bell_tag(dk, me, now // 30, b"FDBELL4"), peers, me, now))  # phone-to-phone
        self.assertIsNone(fd.bell_match(ring(now)[:-1], peers, me, now))                     # wrong length
        self.assertIsNone(fd.bell_match(None, peers, me, now))
        # the phone's own Wi-Fi Direct request, as wpa_supplicant logs it to the journal
        self.assertEqual(fd.asked_from("P2P-GO-NEG-REQUEST 4e:06:c8:31:45:ee dev_passwd_id=4 go_intent=15"), "4e:06:c8:31:45:ee")
        self.assertEqual(fd.asked_from("P2P-INVITATION-RECEIVED sa=4E:06:C8:31:45:EE persistent=0"), "4e:06:c8:31:45:ee")
        self.assertIsNone(fd.asked_from("P2P-GROUP-STARTED p2p-wlan0-0 GO ssid=\"x\" freq=5745"))
        m = fd.FOUND_RE.search("P2P-DEVICE-FOUND 4E:06:C8:31:45:EE p2p_dev_addr=4e:06:c8:31:45:ee pri_dev_type=10 name='Android_NyPp' config_methods=0x188")
        self.assertEqual((m.group(1).lower(), m.group(2)), ("4e:06:c8:31:45:ee", "Android_NyPp"))


    def test_14_switched_off_means_off(self):
        """With FoxDrop switched off, nothing sends, links or listens."""
        d = Dev(self.tmp, "offdev", 47981, 47982)
        d.run("config", "--enabled", "off")
        f = self.src("off.txt", b"x")
        for args in (("send", "pc", str(f), "--addr", "127.0.0.1:47913"), ("link", "pc")):
            r = d.run(*args)
            self.assertNotEqual(r.returncode, 0, args)
            self.assertIn("switched off", r.stderr, args)
        r = d.run("listen", "--no-doorbell")              # exits cleanly (no restart loop under systemd), listens to nothing
        self.assertEqual(r.returncode, 0)
        self.assertIn("switched off", r.stderr)
        d.run("config", "--enabled", "on")
        self.assertTrue(json.loads(d.run("config").stdout)["enabled"])

    def test_15_unpair_tells_the_other_device(self):
        """Removing a device also removes us there (only the device itself can ask); --local only removes here."""
        for local in (False, True):
            port, pp = (47991, 47993) if not local else (47995, 47997)
            c = Dev(self.tmp, f"unp-host-{local}", port, pp)
            d = Dev(self.tmp, f"unp-join-{local}", port + 1, pp)
            rc, out, r, _ = pair(c, d, pp)
            self.assertEqual((rc, r.returncode), (0, 0), out + r.stderr)
            lst = c.popen("listen", "--bind", "127.0.0.1", "--no-mdns", "--no-doorbell")
            try:
                free_wait(port)
                u = d.run("unpair", c.name, *(["--local"] if local else []))
                self.assertEqual(u.returncode, 0, u.stderr)
                self.assertEqual(list((d.home / "peers").glob("*.json")), [])
                time.sleep(0.3)
                left = list((c.home / "peers").glob("*.json"))
                if local:
                    self.assertEqual(len(left), 1)
                    self.assertIn("wasn't told", u.stdout)
                else:
                    self.assertEqual(left, [], u.stdout)
                    self.assertIn("on both devices", u.stdout)
            finally:
                lst.terminate()
                lst.wait(5)

    def test_16_computer_to_computer_link_addresses(self):
        """Both computers derive the same fixed link-local addresses; different for the two ends and for other pairs;
        computers announce p2p_ll only when they have a Wi-Fi Direct device, and peers remember it."""
        fd = load_module(Path(self.tmp) / "ll", 47999)
        dk, a, b = "11" * 32, "aa" * 32, "bb" * 32
        x, y = fd.link_local_addr(dk, a), fd.link_local_addr(dk, b)
        self.assertEqual(x, fd.link_local_addr(dk, a))
        self.assertNotEqual(x, y)
        self.assertNotEqual(x, fd.link_local_addr("22" * 32, a))
        for addr in (x, y):
            ip = ipaddress.ip_address(addr)
            self.assertTrue(ip.is_link_local and fd.is_local(addr))
            self.assertNotIn(addr.split(".")[2], ("0", "255"))
        fd.p2p_address = lambda: None
        self.assertNotIn("p2p_ll", fd.p2p_identity())
        fd.p2p_address = lambda: "02:11:22:33:44:55"
        self.assertTrue(fd.p2p_identity()["p2p_ll"])
        peer = {"id": "cc" * 32, "name": "other"}
        fd.save_peer = lambda p: None
        fd.learn_p2p(peer, {"p2p": "02:11:22:33:44:66", "p2p_ll": True})
        self.assertTrue(peer["p2p_ll"])
        self.assertEqual(peer["p2p"], "02:11:22:33:44:66")

    def test_17_short_code_pairing(self):
        """Two computers pair with the short code (no link to copy); both show the same confirmation code; a wrong
        code is refused."""
        pp = 47987
        h = Dev(self.tmp, "short-host", 47985, pp)
        j = Dev(self.tmp, "short-join", 47986, pp)
        p = h.interactive("pair", "--host", "127.0.0.1", "--timeout", "30")
        m = wait_line(p, r"Short code: (\d+)-(\d{4})-(\d{4})")
        code = f"127.0.0.{m.group(1)}-{m.group(2)}-{m.group(3)}"
        free_wait(pp)
        bad = j.run("pair", "--code", code[:-4] + ("0000" if not code.endswith("0000") else "1111"), input="\n")
        self.assertNotEqual(bad.returncode, 0)
        hr, r, _ = converse(p, j.interactive("pair", "--code", code))
        self.assertEqual((hr.returncode, r.returncode), (0, 0), hr.stdout + hr.stderr + r.stdout + r.stderr)
        self.assertEqual(len(list((h.home / "peers").glob("*.json"))), 1)
        self.assertEqual(len(list((j.home / "peers").glob("*.json"))), 1)

    def test_18_hostile_names_and_frames(self):
        """Disguised names and absurdly nested frames are refused without hurting the receiver; odd local file
        names (undecodable bytes, sending ".") still go out."""
        for bad in ["photo\u202egpj.exe", "a\u200b.txt", "x\x85y", "\ud800.txt"]:
            s = self.raw_client()
            try:
                s.sendall(self.frame({"type": "offer", "files": [{"path": bad, "size": 1}]}))
                try:
                    self.assertEqual(s.recv(4), b"", repr(bad))
                except OSError:
                    pass
            finally:
                s.close()
        s = self.raw_client()
        body = b"[" * 200_000 + b"]" * 200_000
        s.sendall(struct.pack(">I", len(body)) + body)
        try:
            self.assertEqual(s.recv(4), b"")
        except OSError:
            pass
        s.close()
        odd = Path(self.tmp) / "src" / "odd"
        odd.mkdir(parents=True, exist_ok=True)
        with open(os.path.join(os.fsencode(odd), b"bad\xffname.txt"), "wb") as f:
            f.write(b"odd")
        r = self.b.run("send", "pc", ".", "--addr", f"127.0.0.1:{PORT_A}", cwd=odd)
        self.assertEqual(r.returncode, 0, r.stderr)                      # the receiver is still fine, too
        self.assertEqual((self.a.dl / "odd" / "bad\ufffdname.txt").read_bytes(), b"odd")

    def test_19_peer_records_and_folders(self):
        """An update never brings back an unpaired device; received folders never follow symlinks."""
        home = Path(self.tmp) / "rec"
        fd = load_module(home, 48001)
        peer = {"id": "dd" * 32, "name": "x"}
        fd.save_peer(peer)
        self.assertFalse((home / "peers" / (peer["id"] + ".json")).exists())
        fd.save_peer(peer, create=True)
        self.assertTrue((home / "peers" / (peer["id"] + ".json")).exists())
        long = fd.wire_name("漢" * 150 + ".jpg")                           # shortened by bytes, extension kept
        self.assertTrue(len(long.encode()) <= 200 and long.endswith(".jpg"))
        fd.safe_parts(long)
        self.assertEqual(fd.wire_name("a\u202eb\udcffc"), "a_b\ufffdc")
        self.assertEqual(fd.valid_port("47813"), 47813)
        for bad in (0, 70000, "x", None, [1]):
            self.assertIsNone(fd.valid_port(bad))
        root, outside = Path(self.tmp) / "dlroot", Path(self.tmp) / "outside"
        root.mkdir()
        outside.mkdir()
        (root / "link").symlink_to(outside)
        tmp = root / ".t.part"
        tmp.write_bytes(b"x")
        with self.assertRaises(fd.ProtocolError):
            fd.place(str(tmp), str(root), ["link", "new", "f.txt"])
        self.assertEqual(list(outside.iterdir()), [])
        self.assertEqual(fd.place(str(tmp), str(root), ["sub", "f.txt"]), str(root / "sub" / "f.txt"))

    def test_20_key_protected_by_tpm(self):
        """With systemd-creds the private key is stored encrypted (never as a plain file), an older plaintext key is
        moved in without changing the device's identity, and TLS still works with it."""
        if not shutil.which("systemd-creds"):
            self.skipTest("no systemd-creds here")
        if subprocess.run(["systemd-creds", "--user", "--name=foxdrop-test", "encrypt", "-", "-"], input=b"x",
                          capture_output=True).returncode:
            self.skipTest("systemd-creds --user not available")
        home = Path(self.tmp) / "tpm"
        env = dict(os.environ, FOXDROP_HOME=str(home), PATH=STUBS + ":/usr/bin:/bin")
        env.pop("FOXDROP_KEY_STORE", None)
        run = lambda *a: subprocess.run([sys.executable, FOXDROP, *a], env=env, capture_output=True, text=True,
                                        timeout=60)
        self.assertEqual(run("devices").returncode, 0)                    # creates the identity
        self.assertTrue((home / "identity.key.cred").exists())
        self.assertFalse((home / "identity.key").exists())
        self.assertIn("protected by the TPM", run("status").stdout)
        self.assertNotIn(b"PRIVATE KEY", (home / "identity.key.cred").read_bytes())
        fd = load_module(home, 48011)
        fd.server_ctx(None)                                               # OpenSSL gets the decrypted key in memory
        # migration of a pre-TPM install keeps the identity
        old = Path(self.tmp) / "tpm-old"
        envf = dict(env, FOXDROP_HOME=str(old), FOXDROP_KEY_STORE="file")
        subprocess.run([sys.executable, FOXDROP, "devices"], env=envf, capture_output=True, timeout=60)
        before = (old / "identity.pem").read_text()
        self.assertTrue((old / "identity.key").exists())
        r = subprocess.run([sys.executable, FOXDROP, "devices"], env=dict(env, FOXDROP_HOME=str(old)),
                           capture_output=True, text=True, timeout=60)
        self.assertIn("protected by this computer's TPM", r.stderr)
        self.assertFalse((old / "identity.key").exists())
        self.assertEqual((old / "identity.pem").read_text(), before)

    def test_21_no_auto_accept(self):
        """There is no way to switch the Accept prompt off; an old config's auto_accept is ignored."""
        d = Dev(self.tmp, "noauto", 48021, 48022)
        self.assertNotEqual(d.run("config", "--auto-accept", "on").returncode, 0)
        self.assertNotEqual(d.run("listen", "--auto-accept").returncode, 0)
        for empty in (("--uri", ""), ("--code", "")):                     # a mistake, never "start hosting"
            r = d.run("pair", *empty)
            self.assertNotEqual(r.returncode, 0)
            self.assertNotIn("Short code", r.stdout)
        cfg = d.home / "config.json"
        cfg.write_text(json.dumps(dict(json.loads(cfg.read_text()), auto_accept=True)))
        fd = load_module(d.home, 48021)
        self.assertNotIn("auto_accept", fd.load_config())
        fd.shutil.which = lambda n: None                                  # no notify-send and no terminal: declined
        self.assertFalse(fd.ask_user(fd.load_config(), {"name": "x"}, [(["a"], 1)], 1))

    def test_22_knock_before_tls(self):
        """Without a valid knock there is no TLS at all, so a stranger never sees the certificate; a recorded knock
        doesn't work twice, nor does a stale one; the pairing port wants a knock made with the token."""
        def shows_certificate(prefix):
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
            raw = socket.create_connection(("127.0.0.1", PORT_A), timeout=5)
            try:
                raw.sendall(prefix)
                tls = ctx.wrap_socket(raw)
                return tls.getpeercert(binary_form=True) is not None
            except (ssl.SSLError, OSError):
                return False
            finally:
                raw.close()
        self.assertFalse(shows_certificate(b""))                              # a plain TLS client (port scanner)
        self.assertFalse(shows_certificate(os.urandom(32)))                   # a made-up knock
        self.assertFalse(shows_certificate(self.knock(window=int(time.time()) // 30 - 100)))   # stale
        good = self.knock()
        self.assertTrue(shows_certificate(good))                              # the right knock opens TLS
        self.assertFalse(shows_certificate(good))                             # ... once
        s = self.raw_client()                                                 # and the full protocol still works
        s.sendall(self.frame({"type": "offer", "files": [{"path": "knock.txt", "size": 1}]}))
        self.assertEqual(self.reply(s)["type"], "accept")
        s.sendall(b"k" + hashlib.sha256(b"k").digest())
        self.assertTrue(self.reply(s)["ok"])
        s.close()
        # pairing port: no TLS without a knock made with the link's token
        h = Dev(self.tmp, "knock-host", 48031, 48032)
        p = h.interactive("pair", "--host", "127.0.0.1", "--timeout", "10")
        wait_line(p, r"^foxdrop://pair")
        free_wait(48032)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
        raw = socket.create_connection(("127.0.0.1", 48032), timeout=5)
        raw.sendall(os.urandom(32))
        with self.assertRaises((ssl.SSLError, OSError)):
            ctx.wrap_socket(raw)
        raw.close()
        p.kill()
        p.wait(5)

    def test_23_unicast_before_broadcast(self):
        """A send to a peer at a known address never broadcasts: the broadcasting udp_lookup (targets=None) is only
        reached if the unicast probe to known addresses + gateway finds nothing."""
        fd = load_module(Path(self.tmp) / "uni", 48041)
        peer = {"id": "ee" * 32, "name": "p", "dk": "11" * 32, "port": 48041, "pem": "x",
                "addrs": ["192.168.1.50"]}
        calls = []
        fd.default_gateway = lambda: "192.168.1.1"
        def fake_lookup(pr, targets=None, timeout=1.5):
            calls.append("broadcast" if targets is None else "unicast")
            return [("192.168.1.50", 48041)] if targets is not None else []   # found by unicast
        fd.udp_lookup = fake_lookup
        fd.mdns_lookup = lambda *a, **k: []
        sentinel = object()
        def fake_try_tls(pr, cands, errors, seen=None):
            return sentinel if list(cands) else None
        fd.try_tls = fake_try_tls
        tls, linked = fd.connect(peer, None, direct=False)
        self.assertIs(tls, sentinel)
        self.assertFalse(linked)
        self.assertEqual(calls, ["unicast"])                   # broadcast variant never reached
        # now the peer has moved: the unicast probe finds nothing, so a broadcast is needed
        calls.clear()
        fd.udp_lookup = lambda pr, targets=None, timeout=1.5: (calls.append("unicast") if targets is not None
                                                               else calls.append("broadcast")) or []
        fd.try_tls = lambda pr, cands, errors, seen=None: None   # nothing reachable
        try:
            fd.connect(peer, None, direct=False)
        except SystemExit:
            pass
        self.assertEqual(calls[:2], ["unicast", "broadcast"])  # unicast first, then broadcast as fallback

    def pairing_host(self, name, port):
        """A device showing a pairing link: (process, its id, token, function that opens a TLS connection to it)."""
        h = Dev(self.tmp, name, port, port + 1)
        p = h.interactive("pair", "--host", "127.0.0.1", "--timeout", "20")
        uri = wait_line(p, r"^(foxdrop://pair\?\S+)").group(1)
        q = dict(kv.split("=", 1) for kv in uri.split("?", 1)[1].split("&"))
        free_wait(port + 1)

        def dial():
            nonce = os.urandom(16)
            raw = socket.create_connection(("127.0.0.1", port + 1), timeout=5)
            raw.sendall(nonce + hmac.new(q["t"].encode(), b"FDKNP3" + nonce, hashlib.sha256).digest()[:16])
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
            return ctx.wrap_socket(raw)
        self.addCleanup(lambda: (p.kill(), p.wait(5)))
        return h, p, q["t"], dial

    def test_24_pairing_commitment(self):
        """A man in the middle can't search for a certificate whose codes match: the joiner is bound to its random
        number before the host's is known. Breaking that order, or the old handshake without it, ends the pairing."""
        fd = load_module(Path(self.tmp) / "commit", 48051)
        der = ssl.PEM_cert_to_DER_cert((self.b.home / "identity.pem").read_text())
        fp, port = hashlib.sha256(der).hexdigest(), 48053
        import base64
        for case in ("changed nonce", "old version", "no commitment", "other certificate"):
            h, p, token, dial = self.pairing_host("commit-" + case.replace(" ", "-"), port)
            port += 2
            s, mine = dial(), os.urandom(32)
            m = {"type": "pair", "v": 5, "token": token, "name": "mallory", "port": 1, "cert": base64.b64encode(der).decode(),
                 "commit": fd.pair_commit("ab" * 32 if case == "other certificate" else fp, mine)}
            if case == "old version":
                m["v"] = 4
            if case == "no commitment":
                del m["commit"]
            s.sendall(self.frame(m))
            r = self.reply(s)
            if case in ("old version", "no commitment"):
                self.assertEqual(r["type"], "error", case)
                self.assertIn("update FoxDrop", r["reason"])
            else:
                self.assertEqual((r["type"], len(r["nonce"])), ("confirm", 64))
                s.sendall(self.frame({"type": "reveal", "nonce": (os.urandom(32) if case == "changed nonce" else mine).hex()}))
                self.assertEqual(s.recv(4), b"", case)
            s.close()
            self.assertNotEqual(p.wait(10), 0, case)                       # the token is spent: the window closed
            self.assertNotIn("Your code", "".join(p.seen))
            self.assertFalse((h.home / "peers").exists(), case)
        args = ("aa" * 32, "bb" * 32, "12345678")                          # both random numbers change both codes
        x, y, z = (fd.sas_codes(*args, a, b) for a, b in ((b"1" * 32, b"2" * 32), (b"3" * 32, b"2" * 32), (b"1" * 32, b"3" * 32)))
        self.assertEqual(len({*x, *y, *z}), 6)

    def test_25_slow_strangers(self):
        """Strangers that connect and send nothing, or one byte at a time, neither hold a slot for long nor all of them."""
        fd = load_module(Path(self.tmp) / "slots", 48071)
        slots = fd.Slots(total=6, per_ip=4)
        self.assertEqual([slots.take("a") for _ in range(5)], [True] * 4 + [False])
        self.assertEqual([slots.take("b") for _ in range(3)], [True] * 2 + [False])
        for ip in "aaaabb":
            slots.free(ip)
        self.assertTrue(slots.take("b") and slots.used == {"b": 1})
        a, b = socket.socketpair()
        stop = threading.Event()
        def drip():
            while not stop.wait(0.1):
                b.send(b"x")
        threading.Thread(target=drip, daemon=True).start()
        t = time.time()
        with self.assertRaises((fd.ProtocolError, OSError)):
            fd.recv_exact(a, 32, within=1)
        stop.set()
        self.assertLess(time.time() - t, 2)
        # the real receiver: all slots of this address taken by slow strangers, free again within seconds
        slow = [socket.create_connection(("127.0.0.1", PORT_A)) for _ in range(6)]
        time.sleep(fd.KNOCK_TIMEOUT + 1)
        self.assertEqual(self.send(self.src("after-slow.txt", b"x")).returncode, 0)
        for s in slow:
            s.close()

    def test_26_settings_survive(self):
        """Settings are never seen half-written, two writers don't undo each other, and damaged ones mean "off"."""
        home = Path(self.tmp) / "cfg"
        fd = load_module(home, 48081)
        self.assertTrue(fd.load_config()["enabled"])                       # no file yet: on
        fd.update_config(enabled=False)
        end, seen = time.time() + 1.5, []
        def write(key, values):
            i = 0
            while time.time() < end:
                fd.update_config(**{key: values[i % 2]})
                i += 1
        ts = [threading.Thread(target=write, args=a) for a in (("name", ("one", "two")), ("max_size_mb", (5, 6)))]
        for t in ts:
            t.start()
        while time.time() < end:
            seen.append(fd.load_config()["enabled"])
        for t in ts:
            t.join()
        self.assertGreater(len(seen), 100)
        self.assertNotIn(True, seen)
        cfg = home / "config.json"
        for bad in ("", "[1]", '{"enabled": tru', '{"enabled": "off"}', '{"enabled": null}'):
            cfg.write_text(bad)
            self.assertFalse(fd.load_config()["enabled"], bad)
        cfg.write_text('{"name": 5, "max_size_mb": "x", "download_dir": null, "enabled": true}')
        c = fd.load_config()
        self.assertTrue(c["enabled"] and isinstance(c["name"], str) and c["max_size_mb"] == 20480 and c["download_dir"])
        self.assertEqual([p.name for p in home.iterdir() if p.name.endswith(".tmp")], [])
        fd.save_peer({"id": "aa" * 32, "name": "good", "pem": "x"}, create=True)     # a damaged record doesn't hide the others
        for name, text in (("b.json", "[]"), ("c.json", "{"), ("d.json", '{"id": "d"}')):
            (home / "peers" / name).write_text(text)
        self.assertEqual([p["name"] for p in fd.load_peers()], ["good"])

    def test_27_certificate_dates_do_not_matter(self):
        """A device that made its certificate while its clock was ahead still works: the pin counts, not the date."""
        if subprocess.run(["openssl", "req", "-help"], capture_output=True, text=True).stderr.find("-not_before") < 0:
            self.skipTest("this openssl can't make a certificate from the future")
        pp = 48093
        h, j = Dev(self.tmp, "fut-host", 48091, pp), Dev(self.tmp, "fut-join", 48092, pp)
        for d in (h, j):
            d.home.mkdir(parents=True, exist_ok=True)
            subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes",
                            "-keyout", str(d.home / "identity.key"), "-out", str(d.home / "identity.pem"), "-subj", "/CN=f",
                            "-not_before", "20600101000000Z", "-not_after", "20700101000000Z"], check=True, capture_output=True)
        rc, out, r, _ = pair(h, j, pp)
        self.assertEqual((rc, r.returncode), (0, 0), out + r.stderr)
        lst = h.popen("listen", "--bind", "127.0.0.1", "--no-doorbell")
        try:
            free_wait(48091)
            s = j.run("send", h.name, str(self.src("future.txt", b"f")), "--addr", "127.0.0.1:48091")
            self.assertEqual(s.returncode, 0, s.stderr)
            self.assertEqual((h.dl / "future.txt").read_bytes(), b"f")
        finally:
            lst.terminate()
            lst.wait(5)

    def test_28_clear_refusals_before_sending(self):
        """What can't be sent completely is refused before the other device is even asked; no Python tracebacks."""
        d = Path(self.tmp) / "src" / "locked"
        (d / "inner").mkdir(parents=True)
        (d / "ok.txt").write_text("x")
        (d / "inner").chmod(0)
        try:
            if os.geteuid():
                r = self.send(d)
                self.assertNotEqual(r.returncode, 0)
                self.assertIn("nothing was sent", r.stderr)
                (d / "inner").chmod(0o700)
                (d / "ok.txt").chmod(0)
                self.assertIn("nothing was sent", self.send(d).stderr)
        finally:
            (d / "inner").chmod(0o700)
        many = Path(self.tmp) / "src" / "many"
        many.mkdir()
        for i in range(10001):
            (many / str(i)).touch()
        self.assertIn("too many files", self.send(many).stderr)
        for args in (("pair", "--uri", "foxdrop://[bad"), ("pair", "--uri", "foxdrop://pair?v=5&f=1"), ("pair", "--code", "999-1111-2222")):
            r = self.b.run(*args)
            self.assertNotEqual(r.returncode, 0)
            self.assertNotIn("Traceback", r.stderr, args)
        busy = socket.socket()
        busy.bind(("127.0.0.1", 48097))
        busy.listen()
        r = Dev(self.tmp, "busy", 48096, 48097).run("pair", "--host", "127.0.0.1", "--timeout", "2")
        self.assertIn("another pairing window", r.stderr)
        self.assertNotIn("foxdrop://", r.stdout)
        busy.close()

    def test_30_a_probe_tells_where_the_peer_is(self):
        """A paired device's probe updates its last known address; a stranger's changes nothing."""
        fd = load_module(Path(self.tmp) / "heard", 48111)
        fp, dk = hashlib.sha256(b"me").hexdigest(), os.urandom(32)
        fd.save_peer({"id": "ab" * 32, "name": "phone", "pem": "x", "dk": dk.hex(), "addrs": ["10.1.2.3"]}, create=True)
        threading.Thread(target=fd.udp_responder, args=(fp, "127.0.0.1"), daemon=True).start()
        time.sleep(0.3)
        look = lambda key: fd.udp_lookup({"id": fp, "dk": key, "port": 48111}, targets=["127.0.0.1"], timeout=0.6)
        self.assertEqual(look(os.urandom(32).hex()), [])
        self.assertEqual(fd.load_peers()[0]["addrs"], ["10.1.2.3"])
        self.assertTrue(look(dk.hex()))
        time.sleep(0.3)
        self.assertEqual(fd.load_peers()[0]["addrs"], ["127.0.0.1", "10.1.2.3"])

    def test_29_leftovers_are_removed(self):
        fd = load_module(Path(self.tmp) / "sweep", 48099)
        d = Path(self.tmp) / "sweepdir"
        d.mkdir()
        keep = [".foxdrop-notes.part", "foxdrop-0123456789ab.part", ".foxdrop-0123456789ab.part.txt"]
        for n in keep + [".foxdrop-0123456789ab.part"]:
            (d / n).touch()
        fd.sweep_parts(d)
        self.assertEqual(sorted(p.name for p in d.iterdir()), sorted(keep))
        fd.sweep_parts(d / "missing")


if __name__ == "__main__":
    unittest.main(verbosity=2)
