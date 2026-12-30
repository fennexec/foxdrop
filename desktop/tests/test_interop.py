#!/usr/bin/env python3
"""The packaged engine (Windows / AppImage) against the original linux/foxdrop, for real: pairing both ways, sending
both ways, refusing, hostile names. Usage: ENGINE='wine foxdrop-cli.exe' python3 desktop/tests/test_interop.py
(ENGINE_WINDOWS=1 for a Windows engine under Wine; default: desktop/engine.py with this Python)."""
import hashlib, json, os, queue, re, shlex, shutil, subprocess, sys, tempfile, threading, time, unittest  # noqa: E401
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ENGINE = shlex.split(os.environ.get("ENGINE") or f"{sys.executable} {ROOT / 'desktop/engine.py'}")
WIN = os.environ.get("ENGINE_WINDOWS") == "1"
TMP = Path(tempfile.mkdtemp())
STUBS = TMP / "stubs"
STUBS.mkdir()
(STUBS / "notify-send").write_text("#!/bin/sh\necho accept\n")
(STUBS / "notify-send").chmod(0o755)


def path(p):
    return "Z:" + str(p).replace("/", "\\") if WIN else str(p)


def sha(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


class Proc:
    """A running program; its output lines arrive in order."""

    def __init__(self, cmd, env):
        self.p = subprocess.Popen(cmd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                  text=True, encoding="utf-8", errors="replace")
        self.q, self.seen = queue.Queue(), []
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.p.stdout:
            self.q.put(line.rstrip())
        self.q.put(None)

    def until(self, test, timeout=60):
        end = time.time() + timeout
        while time.time() < end:
            try:
                line = self.q.get(timeout=max(0.05, end - time.time()))
            except queue.Empty:
                break
            if line is None:
                break
            self.seen.append(line)
            hit = test(line)
            if hit:
                return hit
        raise AssertionError("never came; output so far:\n" + "\n".join(self.seen[-25:]))

    def ev(self, kind, timeout=60):
        def test(line):
            try:
                e = json.loads(line)
            except ValueError:
                return None
            return e if isinstance(e, dict) and e.get("ev") == kind else None
        return self.until(test, timeout)

    def say(self, s):
        self.p.stdin.write(s + "\n")
        self.p.stdin.flush()

    def end(self, timeout=60):
        return self.p.wait(timeout)

    def kill(self):
        self.p.kill()
        self.p.wait()


class Original:
    port, pair_port, name = 47913, 47914, "original"

    def __init__(self):
        self.dl = TMP / "original-dl"
        self.env = dict(os.environ, FOXDROP_HOME=str(TMP / "original"), FOXDROP_PORT=str(self.port), FOXDROP_KEY_STORE="file",
                        FOXDROP_PAIR_PORT=str(self.pair_port), PATH=f"{STUBS}:/usr/bin:/bin", PYTHONUNBUFFERED="1")
        assert self.start("config", "--name", self.name, "--download-dir", str(self.dl)).end() == 0

    def start(self, *a):
        return Proc([sys.executable, str(ROOT / "linux/foxdrop"), *a], self.env)


class Packaged:
    port, pair_port, name = 47923, 47924, "packaged"

    def __init__(self):
        self.dl, self.home = TMP / "packaged-dl", TMP / "packaged"
        self.env = dict(os.environ, FOXDROP_HOME=path(self.home), FOXDROP_PORT=str(self.port),
                        FOXDROP_PAIR_PORT=str(self.pair_port), FOXDROP_GUI="1")
        if not WIN:
            self.env["FOXDROP_KEY_STORE"] = "file"
        assert self.start("config", "--name", self.name, "--download-dir", path(self.dl)).end() == 0
        self.dl.mkdir(exist_ok=True)

    def start(self, *a):
        return Proc([*ENGINE, *a], self.env)


CODE = re.compile(r"Your code .*?:\s+(\d{3} \d{3})")
A = B = None


class Interop(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        global A, B
        A, B = Original(), Packaged()

    def forget(self):
        for h in (TMP / "original", TMP / "packaged"):
            shutil.rmtree(h / "peers", ignore_errors=True)

    def confirm(self, original, packaged, wrong_first=False):
        theirs = original.until(lambda l: (m := CODE.search(l)) and m.group(1))
        mine = packaged.ev("code")["mine"]
        self.assertNotEqual(mine, theirs)
        if wrong_first:
            packaged.say(mine)                       # our own code must not count
            self.assertTrue(packaged.ev("code_wrong")["own"])
        packaged.say(theirs)
        packaged.ev("code_ok")
        original.say(mine)
        self.assertEqual(packaged.end(), 0)
        self.assertEqual(original.end(), 0)

    def test_1_pair_original_shows_the_code(self):
        o = A.start("pair", "--host", "127.0.0.1")
        uri = o.until(lambda l: l.startswith("foxdrop://") and l)
        self.confirm(o, B.start("pair", "--uri=" + uri), wrong_first=True)
        self.forget()

    def test_2_pair_packaged_shows_the_code(self):
        p = B.start("pair", "--host", "127.0.0.1")
        uri = p.ev("uri")["uri"]
        self.assertRegex(p.ev("short")["code"], r"^\d+-\d{4}-\d{4}$")
        self.confirm(A.start("pair", "--uri", uri), p)

    def test_3_key_is_protected(self):
        if WIN:
            self.assertTrue((TMP / "packaged/identity.key.cred").exists())
            self.assertFalse((TMP / "packaged/identity.key").exists())
            self.assertNotIn(b"PRIVATE KEY", (TMP / "packaged/identity.key.cred").read_bytes())
        self.assertEqual([p.name for p in (TMP / "packaged").glob(".key-*")], [])
        # valid from a fixed past date, so a wrong clock at the first start does no lasting harm
        r = subprocess.run(["openssl", "x509", "-noout", "-startdate", "-in", str(TMP / "packaged/identity.pem")],
                           capture_output=True, text=True)
        self.assertIn("2020", r.stdout, r.stderr)

    def files(self):
        src = TMP / "src"
        if not src.exists():
            (src / "folder/sub").mkdir(parents=True)
            (src / "big.bin").write_bytes(os.urandom(30 << 20))
            (src / "ümläut 狐.txt").write_text("fox")
            (src / "empty").write_bytes(b"")
            (src / "folder/sub/x.txt").write_text("x")
        return [src / "big.bin", src / "ümläut 狐.txt", src / "empty", src / "folder"]

    def same(self, dest):
        src = TMP / "src"
        for f in ("big.bin", "ümläut 狐.txt", "empty", "folder/sub/x.txt"):
            self.assertEqual(sha(src / f), sha(dest / f), f)
        self.assertEqual(list(dest.glob(".foxdrop-*")), [])

    def test_4_packaged_sends(self):
        r = A.start("listen", "--bind", "127.0.0.1", "--no-doorbell")
        r.until(lambda l: "listening on" in l)
        s = B.start("send", "original", "--addr", f"127.0.0.1:{A.port}", "--files-from-stdin")
        s.say(json.dumps([path(f) for f in self.files()]))
        s.ev("progress")
        self.assertEqual(s.end(), 0, s.seen)
        r.until(lambda l: "received 4 file(s)" in l)
        r.kill()
        self.same(A.dl)

    def test_5_packaged_receives(self):
        r = B.start("listen", "--bind", "0.0.0.0", "--no-doorbell")
        r.until(lambda l: "listening on" in l)
        to = ("--addr", f"127.0.0.1:{B.port}")
        s = A.start("send", "packaged", *map(str, self.files()), *to)
        ask = r.ev("ask")
        self.assertEqual((ask["name"], ask["count"]), ("original", 4))
        r.say(ask["id"] + " yes")
        self.assertEqual(s.end(), 0, s.seen)
        self.same(B.dl)
        # declined: nothing arrives
        s = A.start("send", "packaged", str(self.files()[1]), *to)
        r.say("0000 yes")                            # an answer to some other question doesn't count
        r.say(r.ev("ask")["id"] + " no")
        s.until(lambda l: "did not accept" in l)
        self.assertEqual(len(list(B.dl.glob("üml*.txt"))), 1)
        if WIN:                                      # "came from another computer" mark; Wine shows it as a file of its own
            self.assertIn("ZoneId=3", (B.dl / "ümläut 狐.txt:Zone.Identifier").read_text())
        # the same name again: kept next to it, never overwritten
        s = A.start("send", "packaged", str(self.files()[1]), *to)
        r.say(r.ev("ask")["id"] + " yes")
        self.assertEqual(s.end(), 0)
        self.assertTrue((B.dl / "ümläut 狐 (1).txt").exists())
        # keyed discovery finds it (UDP), as `send` without --addr does
        sys.path.insert(0, str(ROOT / "desktop"))
        code = ("import importlib.machinery as m,importlib.util as u;l=m.SourceFileLoader('c',%r);"
                "c=u.module_from_spec(u.spec_from_loader('c',l));l.exec_module(c);p=c.load_peers()[0];p['port']=%d;"
                "print('found',c.udp_lookup(p,targets=['127.0.0.1']))" % (str(ROOT / "linux/foxdrop"), B.port))
        Proc([sys.executable, "-B", "-c", code], A.env).until(lambda l: "found [('127.0.0.1'" in l)
        # names that are harmless on Linux but not on Windows
        odd = TMP / "odd"
        odd.mkdir()
        names = ["C:evil.txt", "a.txt:stream", "NUL", "con.txt", "dots...", "q?.txt"]
        for n in names:
            (odd / n).write_text(n)
        s = A.start("send", "packaged", str(odd), *to)
        r.say(r.ev("ask")["id"] + " yes")
        self.assertEqual(s.end(), 0, s.seen)
        got = {p.name: p.read_text() for p in (B.dl / "odd").iterdir() if ":Zone.Identifier" not in p.name}
        want = {"C_evil.txt": names[0], "a.txt_stream": names[1], "_NUL": names[2], "_con.txt": names[3],
                "dots___": names[4], "q_.txt": names[5]} if WIN else {n: n for n in names}
        self.assertEqual(got, want)
        # the window closed: the receiver ends by itself
        r.p.stdin.close()
        r.end(15)

    def test_6_unreachable_and_off(self):
        s = B.start("send", "original", "--files-from-stdin")
        s.say(json.dumps([path(self.files()[1])]))
        self.assertIn("Could not reach original", s.ev("error", 90)["text"])
        self.assertEqual(s.end(), 1)
        B.start("config", "--enabled", "off").end()
        s = B.start("send", "original", "--files-from-stdin")
        s.say(json.dumps([path(self.files()[1])]))
        self.assertIn("switched off", s.ev("error")["text"])
        self.assertEqual(B.start("listen").end(), 0)
        B.start("config", "--enabled", "on").end()

    def test_7_unpair_reaches_the_other_side(self):
        r = A.start("listen", "--bind", "0.0.0.0", "--no-doorbell")
        r.until(lambda l: "listening on" in l)
        # B learned A's address when it paired
        self.assertEqual(B.start("unpair", "original").end(), 0)
        r.until(lambda l: "unpaired itself" in l)
        r.kill()
        self.assertEqual(list((TMP / "original/peers").glob("*.json")), [])


if __name__ == "__main__":
    try:
        unittest.main(verbosity=2)
    finally:
        shutil.rmtree(TMP, ignore_errors=True)
