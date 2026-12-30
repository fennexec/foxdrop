# PyInstaller recipe for both desktop builds: FoxDrop (window) + foxdrop-cli (engine), sharing one folder.
# Run by scripts/build-desktop.sh.
import os, sys
root = os.path.abspath(os.path.join(SPECPATH, ".."))
win = sys.platform == "win32"
icon = os.path.join(SPECPATH, "assets", "foxdrop.ico") if win else None
version = os.path.join(SPECPATH, "build-version.txt") if win else None

no = ["tkinter", "unittest", "pydoc", "PySide6.QtQml", "PySide6.QtQuick", "PySide6.QtOpenGL", "PySide6.QtSql", "PySide6.QtTest"]
gui = Analysis(["gui.py"], pathex=[SPECPATH], excludes=no,
               datas=[(os.path.join(root, "linux", "foxdrop"), "core"), (os.path.join(SPECPATH, "assets", "foxdrop.png"), "assets")])
cli = Analysis(["engine.py"], pathex=[SPECPATH], excludes=no + ["PySide6", "segno"],
               datas=[(os.path.join(root, "linux", "foxdrop"), "core")])

# parts of Qt this app never loads
drop = ("opengl32sw", "Qt6Quick", "Qt6Qml", "Qt6Pdf", "Qt6VirtualKeyboard", "translations", "qtvirtualkeyboard", "Qt6OpenGL.dll")
gui.binaries = [b for b in gui.binaries if not any(d.lower() in b[0].lower() for d in drop)]
if not win:
    # Of the build system's own libraries, take along only the small X11 helpers a desktop may lack. Everything else
    # (graphics, fonts, D-Bus, systemd, glib, Kerberos...) must be the running system's: old copies mixed with its newer
    # libraries fail to load (bundled libsystemd against Arch's libmount) or can't read its settings (fontconfig).
    keep = ("libxcb-", "libxkbcommon")
    system = ("/lib64/", "/usr/lib64/", "/lib/", "/usr/lib/")
    plugins = ("eglfs", "egldeviceintegrations", "linuxfb", "platforms/libqvnc", "platforms/libqvkkhr", "platforms/libqminimal",
               "plugins/generic", "platformthemes/libqgtk3", "networkinformation")
    for a in (gui, cli):
        a.binaries = [b for b in a.binaries if (not b[1].startswith(system) or os.path.basename(b[0]).startswith(keep))
                      and not any(x in b[0] for x in plugins)]
docs = [("LICENSE", os.path.join(root, "LICENSE"), "DATA")]
docs += [(os.path.join("licenses", n), os.path.join(root, "licenses", n), "DATA") for n in sorted(os.listdir(os.path.join(root, "licenses")))]
gui.datas = docs + [d for d in gui.datas if "translations" not in d[0]]

common = dict(exclude_binaries=True, icon=icon, version=version, upx=False)
exe_gui = EXE(PYZ(gui.pure), gui.scripts, name="FoxDrop", console=False, **common)
exe_cli = EXE(PYZ(cli.pure), cli.scripts, name="foxdrop-cli", console=True, **common)
COLLECT(exe_gui, gui.binaries, gui.datas, exe_cli, cli.binaries, cli.datas, name="FoxDrop", upx=False)
