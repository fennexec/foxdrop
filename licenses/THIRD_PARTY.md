# Software from others inside the FoxDrop downloads

FoxDrop itself is under the FoxDrop License (see LICENSE). The ready-made downloads also contain the parts below, unchanged and
under their own licences. The Arch package and `linux/foxdrop` contain none of them.

| Part | In | Licence | Source |
|---|---|---|---|
| Qt 6.8.3 and PySide6 6.8.3 | AppImage, Windows | LGPL-3.0 | https://download.qt.io/official_releases/qt/6.8/6.8.3/ , https://code.qt.io/cgit/pyside/pyside-setup.git (tag v6.8.3) |
| Python 3.12 | AppImage, Windows | PSF-2.0 | https://www.python.org/downloads/source/ |
| OpenSSL 3 (inside Python and cryptography) | AppImage, Windows | Apache-2.0 | https://openssl-library.org/source/ |
| cryptography | AppImage, Windows | Apache-2.0 or BSD-3-Clause | https://github.com/pyca/cryptography |
| Segno | AppImage, Windows | BSD-3-Clause, (c) Lars Heuer | https://github.com/heuer/segno |
| PyInstaller start program | AppImage, Windows | GPL-2.0-or-later with an exception that allows any program to be packed with it | https://github.com/pyinstaller/pyinstaller |
| libxcb and libxkbcommon helper libraries | AppImage | MIT / X11 | https://gitlab.freedesktop.org/xorg/lib , https://github.com/xkbcommon/libxkbcommon |
| AppImage runtime | AppImage | MIT | https://github.com/AppImage/type2-runtime |
| NSIS installer program | Windows installer | zlib | https://nsis.sourceforge.io |
| AndroidX core, Kotlin standard library | Android | Apache-2.0 | https://github.com/androidx/androidx , https://github.com/JetBrains/kotlin |
| ZXing and zxing-android-embedded | Android | Apache-2.0 | https://github.com/zxing/zxing , https://github.com/journeyapps/zxing-android-embedded |

Qt and PySide6 are separate library files, so you can replace them with your own build of the same version: on Windows in
`C:\Program Files\FoxDrop\_internal\PySide6`; for the AppImage run it with `--appimage-extract`, replace the files in
`squashfs-root/usr/lib/foxdrop/_internal/PySide6` and start `squashfs-root/AppRun`.

The full texts of the LGPL-3.0, GPL-3.0 and Apache-2.0 licences are next to this file.
