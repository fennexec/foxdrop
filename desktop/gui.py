"""FoxDrop window for the Linux AppImage and Windows: devices, send, pair, accept, on/off, tray icon.

It never touches the network or the key itself: every action runs the engine (engine.py / foxdrop-cli) as a child
process and talks to it in JSON lines. Text that comes from other devices is only ever shown as plain text.
"""
import getpass
import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

import segno
from PySide6.QtCore import (QEvent, QObject, QPoint, QProcess, QProcessEnvironment, QRectF, QSize, Qt, QTimer, QUrl,
                            Signal)
from PySide6.QtGui import (QAction, QColor, QDesktopServices, QFont, QGuiApplication, QIcon, QPainter, QPalette, QPixmap)
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWidgets import (QAbstractButton, QApplication, QCheckBox, QDialog, QFileDialog, QFormLayout, QFrame,
                               QHBoxLayout, QLabel, QLineEdit, QMainWindow, QMenu, QMessageBox, QProgressBar,
                               QPushButton, QScrollArea, QSizePolicy, QStackedWidget, QSystemTrayIcon, QTabWidget,
                               QToolButton, QVBoxLayout, QWidget)

import engine
from treeqr import TreeQr

ORANGE = "#E8743B"
APP_ID = "dev.foxdrop.FoxDrop"
WINDOWS = engine.WINDOWS


def asset(name):
    if engine.FROZEN:
        return str(Path(sys._MEIPASS) / "assets" / name)
    return str(Path(__file__).resolve().parent / "assets" / name)


# ----------------------------------------------------------------- look

def colors(dark):
    return dict(bg="#1d1a18", card="#2a2623", line="#3a3531", text="#f3ece7", soft="#b3a69d", field="#211d1b", hover="#38322e") \
        if dark else \
        dict(bg="#faf6f3", card="#ffffff", line="#e6dcd5", text="#2b2320", soft="#76675e", field="#ffffff", hover="#f4ebe5")


def palette(dark):
    """For what the stylesheet doesn't reach (file dialogs, message boxes)."""
    c, p, r = colors(dark), QPalette(), QPalette.ColorRole
    for roles, key in (((r.Window, r.AlternateBase), "bg"), ((r.Base, r.ToolTipBase), "field"), ((r.Button,), "card"),
                       ((r.WindowText, r.Text, r.ButtonText, r.ToolTipText), "text"), ((r.PlaceholderText,), "soft")):
        for role in roles:
            p.setColor(role, QColor(c[key]))
    for role in (r.WindowText, r.Text, r.ButtonText):
        p.setColor(QPalette.ColorGroup.Disabled, role, QColor(c["soft"]))
    p.setColor(r.Highlight, QColor(ORANGE))
    p.setColor(r.HighlightedText, QColor("#1d1008"))
    return p


def prefers_dark(hints):
    if hints.colorScheme() != Qt.ColorScheme.Unknown or WINDOWS:
        return hints.colorScheme() == Qt.ColorScheme.Dark
    try:                                    # desktops Qt doesn't know (Hyprland, Sway...): ask the settings portal
        out = subprocess.run(["busctl", "--user", "--json=short", "call", "org.freedesktop.portal.Desktop",
                              "/org/freedesktop/portal/desktop", "org.freedesktop.portal.Settings", "ReadOne", "ss",
                              "org.freedesktop.appearance", "color-scheme"], capture_output=True, text=True, timeout=2).stdout
        return json.loads(out)["data"][0]["data"] == 1
    except (OSError, ValueError, LookupError, TypeError, subprocess.TimeoutExpired):
        return False


def stylesheet(dark):
    c = colors(dark)
    return """
    QWidget { color: %(text)s; font-size: 14px; }
    QMainWindow, QDialog, #page, QScrollArea, #list { background: %(bg)s; }
    QScrollArea { border: none; }
    #title { font-size: 21px; font-weight: 600; }
    #big { font-size: 17px; font-weight: 600; }
    #soft { color: %(soft)s; }
    #code { font-size: 38px; font-weight: 700; letter-spacing: 4px; color: """ % c + ORANGE + """; }
    #card { background: %(card)s; border: 1px solid %(line)s; border-radius: 14px; }
    #card[drop="true"] { border: 2px solid """ % c + ORANGE + """; }
    QPushButton { background: %(card)s; border: 1px solid %(line)s; border-radius: 9px; padding: 8px 16px; }
    QPushButton:hover, QToolButton:hover { background: %(hover)s; }
    QPushButton:focus { border-color: """ % c + ORANGE + """; }
    QPushButton:disabled { color: %(soft)s; }
    QPushButton#primary { background: """ % c + ORANGE + """; border: 1px solid """ + ORANGE + """; color: #1d1008; font-weight: 600; }
    QPushButton#primary:hover { background: #f08a55; }
    QPushButton#primary:focus { border-color: %(text)s; }
    QPushButton#primary:disabled { background: %(line)s; border-color: %(line)s; color: %(soft)s; }
    QToolButton { border: none; border-radius: 8px; padding: 6px 9px; font-size: 16px; }
    QToolButton::menu-indicator { image: none; }
    QLineEdit { background: %(field)s; border: 1px solid %(line)s; border-radius: 9px; padding: 8px 10px; }
    QLineEdit:focus { border-color: """ % c + ORANGE + """; }
    QProgressBar { background: %(line)s; border: none; border-radius: 3px; max-height: 6px; }
    QProgressBar::chunk { background: """ % c + ORANGE + """; border-radius: 3px; }
    QTabWidget::pane { border: none; }
    QTabBar::tab { padding: 9px 18px; border-bottom: 2px solid transparent; color: %(soft)s; }
    QTabBar::tab:selected { color: %(text)s; border-bottom: 2px solid """ % c + ORANGE + """; }
    QMenu { background: %(card)s; border: 1px solid %(line)s; padding: 4px; }
    QMenu::item { padding: 7px 22px; border-radius: 6px; }
    QMenu::item:selected { background: %(hover)s; }
    QToolTip { background: %(card)s; color: %(text)s; border: 1px solid %(line)s; }
    """ % c


def label(text="", name=None, wrap=True, align=None):
    """Always plain text: names come from other devices and must not be read as markup."""
    w = QLabel()
    w.setTextFormat(Qt.TextFormat.PlainText)
    w.setText(text)
    w.setWordWrap(wrap)
    if name:
        w.setObjectName(name)
    if align:
        w.setAlignment(align)
    return w


def button(text, slot, primary=False):
    b = QPushButton(text)
    b.setAutoDefault(False)
    if primary:
        b.setObjectName("primary")
    b.clicked.connect(lambda: slot())
    return b


class Switch(QAbstractButton):
    def __init__(self):
        super().__init__()
        self.setCheckable(True)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setAccessibleName("FoxDrop on or off")

    def sizeHint(self):
        return QSize(50, 28)

    def paintEvent(self, _):
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        r = QRectF(1, 1, 48, 26)
        p.setPen(self.palette().text().color() if self.hasFocus() else Qt.PenStyle.NoPen)
        p.setBrush(QColor(ORANGE if self.isChecked() else "#9a8f88"))
        p.drawRoundedRect(r, 13, 13)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor("white"))
        p.drawEllipse(QRectF(26 if self.isChecked() else 4, 4, 20, 20))


def qr_rows(text):
    return [[bool(c) for c in row] for row in segno.make(text, error="m", micro=False).matrix]


# ----------------------------------------------------------------- the engine as a child process

class Engine(QObject):
    event = Signal(dict)
    finished = Signal(int)

    def __init__(self, parent, *args):
        super().__init__(parent)
        self.last_log, self.buf, self.over = "", b"", False
        self.p = QProcess(self)
        env = QProcessEnvironment.systemEnvironment()
        env.insert("FOXDROP_GUI", "1")
        self.p.setProcessEnvironment(env)
        self.p.readyReadStandardOutput.connect(self._read)
        self.p.readyReadStandardError.connect(self._err)
        self.p.finished.connect(lambda code, _status: self._end(code))
        self.p.errorOccurred.connect(self._failed)
        if engine.FROZEN:
            exe = Path(sys.executable).with_name("foxdrop-cli" + (".exe" if WINDOWS else ""))
            self.p.start(str(exe), list(args))
        else:
            self.p.start(sys.executable, [str(Path(engine.__file__)), *args])

    def _failed(self, err):
        if err == QProcess.ProcessError.FailedToStart:
            self.event.emit({"ev": "error", "text": "FoxDrop's engine could not be started: " + self.p.errorString()})
            self._end(1)

    def _end(self, code):
        if not self.over:
            self._read()
            self.over = True
            self.finished.emit(code)

    def _err(self):
        text = bytes(self.p.readAllStandardError()).decode("utf-8", "replace").strip()
        if text:
            self.last_log = text.splitlines()[-1]

    def _read(self):
        self.buf += bytes(self.p.readAllStandardOutput())
        *lines, self.buf = self.buf.split(b"\n")
        for line in lines:
            try:
                ev = json.loads(line)
            except ValueError:
                continue
            if ev.get("ev") in ("log", "info"):
                self.last_log = ev["text"]
            self.event.emit(ev)

    def say(self, line):
        self.p.write((line + "\n").encode())

    def stop(self):
        """End it now. No more signals reach the window."""
        self.over = True
        self.p.kill()
        self.p.waitForFinished(2000)


# ----------------------------------------------------------------- a background service (Linux package / install script)

class Service:
    """If FoxDrop is also installed as a systemd user service, that one receives; the window only switches it."""

    def __init__(self):
        self.installed = not WINDOWS and self._ctl("cat", "foxdrop.service") == 0 and "FOXDROP_HOME" not in os.environ

    @staticmethod
    def _ctl(*a):
        try:
            return subprocess.run(["systemctl", "--user", *a], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                  timeout=15).returncode
        except (OSError, subprocess.TimeoutExpired):
            return 1

    def active(self):
        return self._ctl("is-active", "--quiet", "foxdrop.service") == 0

    def switch(self, on):
        return self._ctl("enable" if on else "disable", "--now", "foxdrop.service") == 0


# ----------------------------------------------------------------- start at login

class Autostart:
    KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"

    @staticmethod
    def _file():
        return Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "autostart" / f"{APP_ID}.desktop"

    @classmethod
    def get(cls):
        if not WINDOWS:
            return cls._file().exists()
        import winreg
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, cls.KEY) as k:
                return bool(winreg.QueryValueEx(k, "FoxDrop")[0])
        except OSError:
            return False

    @classmethod
    def set(cls, on):
        if WINDOWS:
            import winreg
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, cls.KEY) as k:
                if on:
                    winreg.SetValueEx(k, "FoxDrop", 0, winreg.REG_SZ, f'"{sys.executable}" --hidden')
                else:
                    try:
                        winreg.DeleteValue(k, "FoxDrop")
                    except OSError:
                        pass
            return
        f = cls._file()
        if not on:
            f.unlink(missing_ok=True)
            return
        me = os.environ.get("APPIMAGE") or sys.executable
        exe = "".join("\\" + c if c in '"`$\\' else c for c in me).replace("%", "%%")
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_text(f'[Desktop Entry]\nType=Application\nName=FoxDrop\nIcon={APP_ID}\nExec="{exe}" --hidden\n'
                     "X-GNOME-Autostart-enabled=true\n", encoding="utf-8")


# ----------------------------------------------------------------- dialogs

class Accept(QDialog):
    """Someone wants to send files. Closing it, or 60 s of silence, means no."""
    answered = Signal(bool)

    def __init__(self, ev):
        super().__init__(None, Qt.WindowType.WindowStaysOnTopHint)
        self.setWindowTitle("FoxDrop")
        self.setMinimumWidth(400)
        self.sent = False
        n, files = ev["count"], ev["files"]
        lay = QVBoxLayout(self)
        lay.setContentsMargins(22, 20, 22, 20)
        lay.setSpacing(10)
        lay.addWidget(label(f"{ev['name']} wants to send you {n} file{'s' * (n != 1)}", "big"))
        shown = "\n".join(f if len(f) <= 70 else f[:34] + "…" + f[-34:] for f in files[:8])
        lay.addWidget(label(shown + (f"\n… and {n - 8} more" if n > 8 else "")))
        lay.addWidget(label(ev["total"], "soft"))
        row = QHBoxLayout()
        row.addStretch()
        no, yes = button("Decline", lambda: self._answer(False)), button("Accept", lambda: self._answer(True), True)
        row.addWidget(no)
        row.addWidget(yes)
        lay.addLayout(row)
        no.setFocus()                                   # a stray Enter or Space must never accept

    def _answer(self, yes):
        if not self.sent:
            self.sent = True
            self.answered.emit(yes)
        self.close()

    def closeEvent(self, e):
        if not self.sent:
            self.sent = True
            self.answered.emit(False)
        e.accept()

    def reject(self):
        self._answer(False)


class Pair(QDialog):
    def __init__(self, win):
        super().__init__(win)
        self.win, self.eng, self.link = win, None, ""
        self.setWindowTitle("Pair a device")
        self.setMinimumSize(460, 596)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(20, 14, 20, 18)
        self.stack = QStackedWidget()
        lay.addWidget(self.stack)

        # 1: show our code / type theirs
        self.tabs = QTabWidget()
        show = QWidget()
        s = QVBoxLayout(show)
        s.setSpacing(10)
        s.addWidget(label("On your phone, open FoxDrop and tap Scan a code. Both devices must be on the same Wi-Fi."))
        self.qr = label("", align=Qt.AlignmentFlag.AlignCenter)
        self.tree = TreeQr()
        self.code = QStackedWidget()                                   # a message, or the code
        self.code.addWidget(self.qr)
        self.code.addWidget(self.tree)
        self.code.setFixedSize(self.tree.size())
        s.addWidget(self.code, alignment=Qt.AlignmentFlag.AlignHCenter)
        self.short = label("", "soft", align=Qt.AlignmentFlag.AlignCenter)
        self.short.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        s.addWidget(self.short)
        self.hint = label("", "soft", align=Qt.AlignmentFlag.AlignCenter)
        s.addWidget(self.hint)
        s.addStretch()
        row = QHBoxLayout()
        self.again = button("New code", self.host)
        self.copy = button("Copy link", lambda: QGuiApplication.clipboard().setText(self.link))
        row.addStretch()
        row.addWidget(self.copy)
        row.addWidget(self.again)
        s.addLayout(row)
        self.tabs.addTab(show, "Show my code")

        enter = QWidget()
        e = QVBoxLayout(enter)
        e.setSpacing(10)
        e.addWidget(label("Type the short code the other computer shows (like 27-4821-7730), or paste the link from "
                          "Copy link on a phone or computer."))
        self.field = QLineEdit()
        self.field.setPlaceholderText("Short code or foxdrop:// link")
        self.field.returnPressed.connect(self.join)
        e.addWidget(self.field)
        self.join_err = label("", "soft")
        e.addWidget(self.join_err)
        self.join_btn = button("Connect", self.join, True)
        e.addWidget(self.join_btn, alignment=Qt.AlignmentFlag.AlignRight)
        e.addStretch()
        self.tabs.addTab(enter, "Enter a code")
        self.tabs.currentChanged.connect(self._tab)
        self.stack.addWidget(self.tabs)

        # 2: the typed confirmation codes
        conf = QWidget()
        c = QVBoxLayout(conf)
        c.setSpacing(12)
        c.addWidget(label("Check that it's really your device", "big"))
        c.addWidget(label("1. Type this code on the other device:"))
        self.mine = label("", "code", align=Qt.AlignmentFlag.AlignCenter)
        c.addWidget(self.mine)
        c.addWidget(label("2. Type the code the other device shows here:"))
        self.theirs = QLineEdit()
        self.theirs.setMaxLength(9)
        self.theirs.setPlaceholderText("123 456")
        self.theirs.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.theirs.setFont(QFont(self.theirs.font().family(), 18))
        self.theirs.returnPressed.connect(self.confirm)
        c.addWidget(self.theirs)
        self.conf_msg = label("", "soft")
        c.addWidget(self.conf_msg)
        self.conf_btn = button("Confirm", self.confirm, True)
        c.addWidget(self.conf_btn, alignment=Qt.AlignmentFlag.AlignRight)
        c.addStretch()
        self.stack.addWidget(conf)

        # 3: result
        end = QWidget()
        r = QVBoxLayout(end)
        r.addStretch()
        self.res_title = label("", "title", align=Qt.AlignmentFlag.AlignCenter)
        self.res_text = label("", "soft", align=Qt.AlignmentFlag.AlignCenter)
        r.addWidget(self.res_title)
        r.addWidget(self.res_text)
        r.addSpacing(14)
        rr = QHBoxLayout()
        rr.addStretch()
        self.retry = button("Try again", self.restart)
        rr.addWidget(self.retry)
        rr.addWidget(button("Close", self.close, True))
        rr.addStretch()
        r.addLayout(rr)
        r.addStretch()
        self.stack.addWidget(end)
        self.host()

    # ---- running the engine
    def _run(self, *args):
        self._stop()
        self.last_error, self.known = "", {p["id"] for p in self.win.core.load_peers()}
        self.eng = Engine(self, *args)
        self.eng.event.connect(self._event)
        self.eng.finished.connect(self._finished)

    def _stop(self):
        if self.eng:
            self.eng.stop()
            self.eng = None

    def _tab(self, i):
        if i == 0:
            self.host()
        else:
            self._stop()
            self.field.setFocus()

    def _message(self, text):
        self.tree.clear()
        self.qr.setText(text)
        self.code.setCurrentWidget(self.qr)

    def host(self):
        self.hosting, self.link = True, ""
        self._message("Preparing a code…")
        self.short.setText("")
        self.hint.setText("")
        self.copy.setEnabled(False)
        self._run("pair")

    def join(self):
        text = self.field.text().strip()
        if not text:
            return
        self.hosting = False
        self.join_btn.setEnabled(False)
        self.join_err.setText("Connecting…")
        self._run("pair", "--uri=" + text if text.startswith("foxdrop:") else "--code=" + text)

    def restart(self):
        self.stack.setCurrentIndex(0)
        self.join_btn.setEnabled(True)
        self.join_err.setText("")
        if self.tabs.currentIndex() == 0:
            self.host()

    def confirm(self):
        digits = "".join(ch for ch in self.theirs.text() if ch.isdigit())
        if len(digits) != 6:
            self.conf_msg.setText("The code has 6 digits.")
        elif self.eng:
            self.conf_btn.setEnabled(False)
            self.eng.say(digits)

    def _event(self, ev):
        kind = ev["ev"]
        if kind == "uri":
            self.link = ev["uri"]
            self.tree.show_code(qr_rows(self.link), self.link)
            self.code.setCurrentWidget(self.tree)
            self.copy.setEnabled(True)
            self.hint.setText("Valid for 2 minutes, for one device."
                              + ("" if WINDOWS else " A firewall must allow TCP port 47814 while pairing."))
        elif kind == "short":
            self.short.setText((self.short.text() + "   " if self.short.text() else "For another computer: ") + ev["code"])
        elif kind == "code":
            self.mine.setText(ev["mine"])
            self.theirs.clear()
            self.conf_msg.setText("")
            self.conf_btn.setEnabled(True)
            self.stack.setCurrentIndex(1)
            self.theirs.setFocus()
            self.win.show_up(self)
        elif kind == "code_wrong":
            self.conf_btn.setEnabled(ev["left"] > 0)
            self.theirs.selectAll()
            self.conf_msg.setText("That's this computer's own code. Type the one on the other device."
                                  if ev["own"] else "That isn't the code the other device shows.")
        elif kind == "code_ok":
            self.conf_msg.setText("Correct. Now confirm on the other device too…")
        elif kind == "error":
            self.last_error = ev["text"]

    def _finished(self, code):
        eng, self.eng = self.eng, None
        why = self.last_error or (eng.last_log if eng else "")
        if code == 0:
            new = [p["name"] for p in self.win.core.load_peers() if p["id"] not in self.known]
            self._result("Paired", f"You can now send files to and from {new[0]}." if new else "The device is paired.", False)
            self.win.refresh()
            self.win.sync_receiver()
        elif self.stack.currentIndex() == 0 and not self.hosting:
            self.join_btn.setEnabled(True)
            self.join_err.setText(why)
        elif self.stack.currentIndex() == 0:
            self._message("This code has expired." if "window closed" in why else why)
            self.short.setText("")
            self.hint.setText("Tap New code to try again.")
            self.copy.setEnabled(False)
        else:
            self._result("Not paired", why, True)

    def _result(self, title, text, retry):
        self.res_title.setText(title)
        self.res_text.setText(text)
        self.retry.setVisible(retry)
        self.stack.setCurrentIndex(2)

    def done(self, r):
        self._stop()
        super().done(r)

    def closeEvent(self, e):
        self._stop()
        super().closeEvent(e)


class Settings(QDialog):
    def __init__(self, win):
        super().__init__(win)
        self.win, cfg = win, win.core.load_config()
        self.setWindowTitle("Settings")
        self.setMinimumWidth(460)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(20, 18, 20, 18)
        lay.setSpacing(14)
        form = QFormLayout()
        form.setSpacing(12)
        self.name = QLineEdit(cfg["name"])
        self.name.setMaxLength(64)
        form.addRow("This computer's name", self.name)
        row = QHBoxLayout()
        self.folder = QLineEdit(cfg["download_dir"])
        self.folder.setReadOnly(True)
        row.addWidget(self.folder)
        row.addWidget(button("Change…", self._pick))
        form.addRow("Save files in", row)
        lay.addLayout(form)
        self.auto = QCheckBox("Start FoxDrop when I log in")
        self.auto.setChecked(Autostart.get())
        self.auto.setVisible(not win.service.installed)
        lay.addWidget(self.auto)
        lay.addWidget(label(f"FoxDrop {win.core.APP_VERSION}", "soft"))
        end = QHBoxLayout()
        end.addStretch()
        end.addWidget(button("Cancel", self.reject))
        end.addWidget(button("Save", self._save, True))
        lay.addLayout(end)

    def _pick(self):
        d = QFileDialog.getExistingDirectory(self, "Save received files in", self.folder.text())
        if d:
            p = Path(d)
            self.folder.setText(str(p / "FoxDrop" if p.parent == p else p))      # never a bare drive root

    def _save(self):
        core = self.win.core
        try:
            core.update_config(name=core.clean_name(self.name.text(), core.load_config()["name"]),
                               download_dir=self.folder.text())
            if not self.win.service.installed and self.auto.isChecked() != Autostart.get():
                Autostart.set(self.auto.isChecked())
        except OSError as e:
            QMessageBox.warning(self, "FoxDrop", f"Couldn't save every setting: {e}")
        self.accept()


# ----------------------------------------------------------------- main window

class Device(QFrame):
    def __init__(self, win, peer):
        super().__init__()
        self.win, self.id, self.eng = win, peer["id"], None
        self.setObjectName("card")
        self.setAcceptDrops(True)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(16, 13, 12, 13)
        lay.setSpacing(8)
        row = QHBoxLayout()
        text = QVBoxLayout()
        text.setSpacing(2)
        self.name = label(peer["name"], "big")
        self.state = label("Drop files here or choose them", "soft")
        text.addWidget(self.name)
        text.addWidget(self.state)
        row.addLayout(text, 1)
        self.send = button("Send files…", self.pick, True)
        self.cancel = button("Cancel", self.stop)
        self.cancel.hide()
        self.more = QToolButton()
        self.more.setText("⋯")
        self.more.setToolTip("More")
        self.more.setAccessibleName("More for " + peer["name"])
        self.more.setPopupMode(QToolButton.ToolButtonPopupMode.InstantPopup)
        menu = QMenu(self.more)
        menu.addAction("Send a folder…", self.pick_folder)
        menu.addAction("Remove this device…", self.remove)
        self.more.setMenu(menu)
        for w in (self.send, self.cancel, self.more):
            row.addWidget(w)
        lay.addLayout(row)
        self.bar = QProgressBar()
        self.bar.setTextVisible(False)
        self.bar.hide()
        lay.addWidget(self.bar)

    def set_on(self, on):
        self.on = on
        if not self.eng:
            self.send.setEnabled(on)
            self.more.setEnabled(on)

    def pick(self):
        files, _ = QFileDialog.getOpenFileNames(self.window(), f"Send to {self.name.text()}", str(Path.home()))
        self.start(files)

    def pick_folder(self):
        d = QFileDialog.getExistingDirectory(self.window(), f"Send a folder to {self.name.text()}", str(Path.home()))
        self.start([d] if d else [])

    def start(self, files):
        if not files:
            return
        if self.eng:
            self.state.setText("One transfer at a time: wait for this one or cancel it.")
            return
        if not self.on:
            self.state.setText("FoxDrop is off. Switch it on to send.")
            return
        self.error = ""
        self.state.setText(f"Looking for {self.name.text()}…")
        self.bar.setRange(0, 0)
        self._busy(True)
        self.eng = Engine(self, "send", self.id, "--files-from-stdin")
        self.eng.event.connect(self._event)
        self.eng.finished.connect(self._finished)
        self.eng.say(json.dumps([str(Path(f)) for f in files]))

    def _busy(self, on):
        self.bar.setVisible(on)
        self.cancel.setVisible(on)
        self.send.setVisible(not on)
        self.more.setEnabled(not on)

    def _event(self, ev):
        if ev["ev"] == "progress":
            self.bar.setRange(0, 100)
            self.bar.setValue(ev["pct"])
            self.state.setText(f"Sending… {ev['pct']}%  {ev['name'][:48]}")
        elif ev["ev"] == "info" and ev["text"].startswith("Waiting for"):
            self.state.setText(f"Waiting for {self.name.text()} to accept…")
        elif ev["ev"] == "info" and ev["text"].startswith("Sent "):
            self.state.setText(ev["text"])
        elif ev["ev"] == "error":
            self.error = ev["text"]

    def _finished(self, code):
        eng, self.eng = self.eng, None
        self._busy(False)
        self.set_on(self.on)
        if code:
            self.state.setText(friendly(self.error or eng.last_log or "Not sent."))
            self.state.setToolTip(self.error)
        if not self.window().isActiveWindow():
            self.win.notify("Sent" if not code else "Not sent", self.state.text())

    def stop(self):
        if self.eng:
            self.eng.stop()
            self.eng = None
            self._busy(False)
            self.set_on(self.on)
            self.state.setText("Cancelled.")

    def remove(self):
        box = QMessageBox(QMessageBox.Icon.Question, "Remove device", "", parent=self.window())
        box.setTextFormat(Qt.TextFormat.PlainText)
        box.setText(f"Remove {self.name.text()}? To exchange files again you have to pair again.")
        yes = box.addButton("Remove", QMessageBox.ButtonRole.DestructiveRole)
        box.setDefaultButton(box.addButton("Cancel", QMessageBox.ButtonRole.RejectRole))
        box.exec()
        if box.clickedButton() is not yes:
            return
        self.state.setText("Removing…")
        self.more.setEnabled(False)
        self.send.setEnabled(False)
        e = Engine(self, "unpair", self.id)
        e.finished.connect(lambda _c: (self.win.notify("Device removed", e.last_log), self.win.refresh()))

    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls() and any(u.isLocalFile() for u in e.mimeData().urls()):
            e.acceptProposedAction()
            self._mark(True)

    def dragLeaveEvent(self, _):
        self._mark(False)

    def dropEvent(self, e):
        self._mark(False)
        e.acceptProposedAction()
        self.start([u.toLocalFile() for u in e.mimeData().urls() if u.isLocalFile()])

    def _mark(self, on):
        self.setProperty("drop", "true" if on else "false")
        self.style().unpolish(self)
        self.style().polish(self)


def friendly(error):
    """The engine's messages are written for a terminal; the common ones get a shorter version (full text: tooltip)."""
    if error.startswith("Could not reach"):
        return error.split(". Tried:")[0] + ". Is FoxDrop on there, are both on the same Wi-Fi, and are both clocks right?"
    return error


class Main(QMainWindow):
    def __init__(self, core):
        super().__init__()
        self.core, self.service, self.receiver, self.asks = core, Service(), None, {}
        self.cards, self.problem, self.quitting = {}, "", False
        self.setWindowTitle("FoxDrop")
        self.resize(500, 560)
        self.setMinimumSize(420, 400)
        page = QWidget(objectName="page")
        self.setCentralWidget(page)
        lay = QVBoxLayout(page)
        lay.setContentsMargins(20, 18, 20, 16)
        lay.setSpacing(14)

        head = QHBoxLayout()
        head.setSpacing(12)
        icon = QLabel()
        icon.setPixmap(QIcon(asset("foxdrop.png")).pixmap(44, 44))
        head.addWidget(icon)
        names = QVBoxLayout()
        names.setSpacing(1)
        names.addWidget(label("FoxDrop", "title"))
        self.status = label("", "soft")
        names.addWidget(self.status)
        head.addLayout(names, 1)
        self.switch = Switch()
        self.switch.clicked.connect(self.toggle)
        head.addWidget(self.switch)
        lay.addLayout(head)

        area = QScrollArea()
        area.setWidgetResizable(True)
        area.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        body = QWidget(objectName="list")
        self.list = QVBoxLayout(body)
        self.list.setContentsMargins(0, 0, 0, 0)
        self.list.setSpacing(10)
        self.empty = label("No devices yet.\n\nPair your phone or another computer once, then send files to it from here. "
                           "Nothing leaves your local network.", "soft", align=Qt.AlignmentFlag.AlignCenter)
        self.empty.setSizePolicy(QSizePolicy.Policy.Preferred, QSizePolicy.Policy.Expanding)
        self.list.addWidget(self.empty)
        self.list.addStretch()
        area.setWidget(body)
        lay.addWidget(area, 1)

        foot = QHBoxLayout()
        foot.addWidget(button("Pair a device…", self.pair))
        foot.addWidget(button("Received files", self.open_folder))
        foot.addStretch()
        foot.addWidget(button("Settings", self.settings))
        lay.addLayout(foot)

        self.tray = QSystemTrayIcon(QIcon(asset("foxdrop.png")), self)
        m = QMenu(self)
        m.addAction("Open FoxDrop", lambda: self.show_up(self))
        self.act_on = QAction("On", self, checkable=True)
        self.act_on.triggered.connect(self.toggle)
        m.addAction(self.act_on)
        m.addAction("Received files", self.open_folder)
        m.addSeparator()
        m.addAction("Quit", self.quit)
        self.tray.setContextMenu(m)
        self.tray.setToolTip("FoxDrop")
        self.tray.activated.connect(lambda r: self.show_up(self) if r == QSystemTrayIcon.ActivationReason.Trigger else None)
        self.tray.messageClicked.connect(self.open_folder)
        self.tray.show()

        self.refresh()
        self.sync_receiver()
        self.timer = QTimer(self)
        self.timer.timeout.connect(self.tick)
        self.timer.start(4000)

    # ---- state
    def tick(self):
        self.refresh()
        self.sync_receiver()

    def refresh(self):
        """Show what is on disk: the paired list and the switch can also change from the command line or a peer."""
        peers = {p["id"]: p for p in self.core.load_peers()}
        for pid in [i for i in self.cards if i not in peers]:
            card = self.cards.pop(pid)
            card.stop()
            self.list.removeWidget(card)
            card.deleteLater()
        for pid, p in sorted(peers.items(), key=lambda kv: kv[1]["name"].lower()):
            if pid not in self.cards:
                self.cards[pid] = Device(self, p)
                self.list.insertWidget(self.list.count() - 1, self.cards[pid])
        self.empty.setVisible(not peers)
        self.show_status()

    def show_status(self):
        cfg = self.core.load_config()
        on = bool(cfg.get("enabled", True))
        self.switch.setChecked(on)
        self.act_on.setChecked(on)
        for c in self.cards.values():
            c.set_on(on)
        if not on:
            text = "Off: nothing is sent or received"
        elif self.problem:
            text = self.problem
        elif not self.cards:
            text = f"This computer is “{cfg['name']}”"
        else:
            text = f"Ready to receive as “{cfg['name']}”"
        self.status.setText(text)

    def toggle(self, on):
        try:
            self.core.update_config(enabled=bool(on))
        except OSError as e:                            # e.g. disk full: say so, and still stop everything below
            QMessageBox.warning(self, "FoxDrop", f"Couldn't save the setting: {e}")
        self.problem = ""
        if self.service.installed:
            self.service.switch(on)
        if not on:
            for c in self.cards.values():
                c.stop()
        self.sync_receiver()
        self.show_status()

    # ---- receiving
    def sync_receiver(self):
        """Keep exactly one receiver running while FoxDrop is on: the system service if there is one, else ours."""
        on = bool(self.core.load_config().get("enabled", True))
        if self.service.installed and (not on or self.service.active()):
            self.stop_receiver()
            self.problem = ""
        elif not on or not self.cards:
            self.stop_receiver()
        elif self.receiver is None:
            if engine.port_taken(self.core.PORT):
                self.problem = f"Can't receive: another program uses port {self.core.PORT}"
            else:
                self.problem = ""
                self.receiver = Engine(self, "listen")
                self.receiver.event.connect(self._received)
                self.receiver.finished.connect(self._receiver_gone)
        self.show_status()

    def stop_receiver(self):
        if self.receiver:
            r, self.receiver = self.receiver, None
            r.stop()
        for box in list(self.asks.values()):
            box.sent = True
            box.close()
        self.asks.clear()

    def _receiver_gone(self, code):
        if self.receiver:
            self.problem = "Receiving stopped: " + (self.receiver.last_log or f"code {code}")
            self.receiver = None
            self.stop_receiver()
            self.show_status()

    def _received(self, ev):
        kind = ev["ev"]
        if kind == "ask":
            box = Accept(ev)
            self.asks[ev["id"]] = box
            box.answered.connect(lambda yes, i=ev["id"]: self._answer(i, yes))
            self.show_up(box)
        elif kind == "ask_over":
            box = self.asks.pop(ev["id"], None)
            if box:
                box.sent = True
                box.close()
        elif kind == "note":
            self.notify(ev["title"], ev["body"])
            self.refresh()
        elif kind == "log" and ev["text"].startswith("received "):
            self.notify("Files received", ev["text"][0].upper() + ev["text"][1:].split(" -> ")[0])
        elif kind == "log" and "dropped:" in ev["text"]:
            self.notify("Transfer stopped", ev["text"].split("dropped:", 1)[1].strip())
        elif kind == "error":
            self.receiver.last_log = ev["text"]

    def _answer(self, rid, yes):
        self.asks.pop(rid, None)
        if self.receiver:
            self.receiver.say(f"{rid} {'yes' if yes else 'no'}")

    # ---- actions
    def notify(self, title, body):
        if self.tray.isVisible():
            self.tray.showMessage(title, body, QIcon(asset("foxdrop.png")), 6000)

    def pair(self):
        Pair(self).exec()
        self.tick()

    def settings(self):
        Settings(self).exec()
        self.show_status()

    def open_folder(self):
        d = Path(self.core.load_config()["download_dir"])
        d.mkdir(parents=True, exist_ok=True)
        QDesktopServices.openUrl(QUrl.fromLocalFile(str(d)))

    def send_from_outside(self, files):
        """`--send files…` (Explorer's Send to menu, or a second start with files)."""
        self.show_up(self)
        if not self.cards:
            QMessageBox.information(self, "FoxDrop", "Pair a device first, then send the files again.")
        elif len(self.cards) == 1:
            next(iter(self.cards.values())).start(files)
        else:
            m = QMenu(self)
            m.addSection("Send to")
            for c in self.cards.values():
                m.addAction(c.name.text().replace("&", "&&"), lambda c=c: c.start(files))
            m.popup(self.mapToGlobal(QPoint(self.width() // 4, 90)))

    @staticmethod
    def show_up(w):
        w.show()
        w.setWindowState(w.windowState() & ~Qt.WindowState.WindowMinimized)
        w.raise_()
        w.activateWindow()

    def closeEvent(self, e):
        busy = any(c.eng for c in self.cards.values())
        if self.quitting or not (QSystemTrayIcon.isSystemTrayAvailable() and self.tray.isVisible()):
            if busy and not self.quitting and QMessageBox.question(self, "FoxDrop", "Files are still being sent. Quit anyway?") \
                    != QMessageBox.StandardButton.Yes:
                return e.ignore()
            self.shutdown()
            e.accept()
            QApplication.quit()
            return
        e.ignore()
        self.hide()
        if not getattr(self, "told", False):
            self.told = True
            self.notify("FoxDrop keeps running", "It stays in the tray to receive files. Quit it from the tray icon.")

    def quit(self):
        self.quitting = True
        self.shutdown()
        QApplication.quit()

    def shutdown(self):
        self.timer.stop()
        self.stop_receiver()
        for c in self.cards.values():
            c.stop()
        self.tray.hide()


# ----------------------------------------------------------------- start

def server_name(core):
    return "foxdrop-" + hashlib.sha256(f"{getpass.getuser()}|{core.HOME}".encode()).hexdigest()[:16]


def hand_over(name, files, hidden):
    """True if FoxDrop is already running: it shows its window / sends the files instead of us."""
    s = QLocalSocket()
    s.connectToServer(name)
    if not s.waitForConnected(500):
        return False
    s.write(json.dumps({"files": files, "hidden": hidden}).encode() + b"\n")
    s.waitForBytesWritten(1000)
    s.waitForDisconnected(1000)
    return True


def main():
    engine.clean_environment()
    args = sys.argv[1:]
    hidden = "--hidden" in args
    files = [str(Path(a).absolute()) for a in args[args.index("--send") + 1:]] if "--send" in args else []
    if WINDOWS:
        import ctypes
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(APP_ID)
    app = QApplication(sys.argv[:1])
    for v in ("QT_PLUGIN_PATH", "QML2_IMPORT_PATH", "QT_QPA_PLATFORM_PLUGIN_PATH"):    # not for programs we open
        if engine.FROZEN:
            os.environ.pop(v, None)
    app.setApplicationName("FoxDrop")
    app.setDesktopFileName(APP_ID)
    app.setWindowIcon(QIcon(asset("foxdrop.png")))
    app.setStyle("Fusion")
    app.setQuitOnLastWindowClosed(False)
    hints = app.styleHints()

    def restyle(*_):
        dark = prefers_dark(hints)
        app.setPalette(palette(dark))
        app.setStyleSheet(stylesheet(dark))
    hints.colorSchemeChanged.connect(restyle)
    restyle()

    core = engine.load_core()
    name = server_name(core)
    if hand_over(name, files, hidden):
        return 0
    try:
        core.ensure_identity(core.load_config())
    except (SystemExit, OSError) as e:
        QMessageBox.critical(None, "FoxDrop", str(e))
        return 1
    win = Main(core)
    QLocalServer.removeServer(name)
    srv = QLocalServer(win)
    srv.setSocketOptions(QLocalServer.SocketOption.UserAccessOption)
    srv.listen(name)

    def visitor():
        c = srv.nextPendingConnection()

        def read():
            if not c.canReadLine():
                return
            try:
                msg = json.loads(bytes(c.readLine()))
                if msg["files"]:
                    win.send_from_outside([str(f) for f in msg["files"]])
                elif not msg["hidden"]:
                    win.show_up(win)
            except (ValueError, KeyError, TypeError):
                pass
            c.disconnectFromServer()
        c.readyRead.connect(read)
        c.disconnected.connect(c.deleteLater)
        read()
    srv.newConnection.connect(visitor)
    if files:
        QTimer.singleShot(0, lambda: win.send_from_outside(files))
    elif not hidden or not QSystemTrayIcon.isSystemTrayAvailable():
        win.show()
    code = app.exec()
    win.shutdown()
    return code


if __name__ == "__main__":
    sys.exit(main())
