#!/usr/bin/env bash
# Builds the desktop apps with a window, into dist/:
#   FoxDrop-<version>-x86_64.AppImage     any 64-bit Linux since about 2019
#   FoxDrop-<version>-Setup.exe           Windows 10 / 11, 64-bit
# Both run the unchanged linux/foxdrop underneath (desktop/engine.py adapts it).
# Needs only podman: everything is built in containers. Usage: scripts/build-desktop.sh [appimage|windows]  (default: both)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST="$ROOT/dist"; mkdir -p "$DIST"
VER="$(sed -n 's/^pkgver=//p' "$ROOT/packaging/arch/PKGBUILD")"
grep -q "^APP_VERSION = \"$VER\"$" "$ROOT/linux/foxdrop" || { echo "APP_VERSION in linux/foxdrop isn't $VER" >&2; exit 1; }
what="${1:-all}"
APPIMAGETOOL_URL=https://github.com/AppImage/appimagetool/releases/download/1.9.1/appimagetool-x86_64.AppImage
APPIMAGETOOL_SHA=ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0
RUNTIME_URL=https://github.com/AppImage/type2-runtime/releases/download/20251108/runtime-x86_64
RUNTIME_SHA=2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d
APPIMAGE="$DIST/FoxDrop-$VER-x86_64.AppImage"; SETUP="$DIST/FoxDrop-$VER-Setup.exe"
# A file people already have must never be replaced by different contents under the same name.
for f in "$APPIMAGE:appimage" "$SETUP:windows"; do
  if [ -e "${f%:*}" ] && { [ "$what" = all ] || [ "$what" = "${f##*:}" ]; }; then
    echo "${f%:*} already exists: raise the version, or delete it if nobody has it yet." >&2; exit 1
  fi
done
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p "$work/src/linux" "$work/out"
cp -r "$ROOT/desktop" "$ROOT/packaging" "$work/src/"; cp "$ROOT/linux/foxdrop" "$work/src/linux/"; cp -r "$ROOT/LICENSE" "$ROOT/licenses" "$work/src/"
rm -rf "$work/src/desktop/__pycache__"

fetch() {   # url sha256 file
  curl -fsSL -o "$3" "$1"; echo "$2  $3" | sha256sum -c --quiet
}

if [ "$what" = all ] || [ "$what" = appimage ]; then
  podman build -q -t foxbuild-linux -f "$ROOT/packaging/appimage/Containerfile" "$ROOT/packaging/appimage" >/dev/null
  podman run --rm --security-opt label=disable -v "$work:/w" -w /w/src/desktop foxbuild-linux \
    /venv/bin/pyinstaller --noconfirm --clean --log-level WARN --distpath /w/out/linux --workpath /tmp/b foxdrop.spec
  A="$work/AppDir"; mkdir -p "$A/usr/lib" "$A/usr/share/icons/hicolor/scalable/apps" "$A/usr/share/icons/hicolor/256x256/apps" "$A/usr/share/applications"
  cp -a "$work/out/linux/FoxDrop" "$A/usr/lib/foxdrop"
  install -m755 "$ROOT/packaging/appimage/AppRun" "$A/AppRun"
  cp "$ROOT/packaging/appimage/dev.foxdrop.FoxDrop.desktop" "$A/"
  cp "$ROOT/packaging/appimage/dev.foxdrop.FoxDrop.desktop" "$A/usr/share/applications/"
  cp "$ROOT/desktop/assets/foxdrop.png" "$A/dev.foxdrop.FoxDrop.png"
  cp "$ROOT/desktop/assets/foxdrop.png" "$A/usr/share/icons/hicolor/256x256/apps/dev.foxdrop.FoxDrop.png"
  cp "$ROOT/packaging/linux/dev.foxdrop.FoxDrop.svg" "$A/usr/share/icons/hicolor/scalable/apps/"
  ln -s dev.foxdrop.FoxDrop.png "$A/.DirIcon"
  fetch "$APPIMAGETOOL_URL" "$APPIMAGETOOL_SHA" "$work/appimagetool"
  fetch "$RUNTIME_URL" "$RUNTIME_SHA" "$work/runtime"
  chmod +x "$work/appimagetool"
  ( cd "$work" && ARCH=x86_64 APPIMAGE_EXTRACT_AND_RUN=1 ./appimagetool --no-appstream --runtime-file runtime "$A" "$APPIMAGE" )
  chmod +x "$APPIMAGE"
  echo "==> $APPIMAGE"
fi

if [ "$what" = all ] || [ "$what" = windows ]; then
  podman build -q -t foxbuild-win -f "$ROOT/packaging/windows/Containerfile" "$ROOT/packaging/windows" >/dev/null
  podman build -q -t foxbuild-nsis -f "$ROOT/packaging/windows/Containerfile.nsis" "$ROOT/packaging/windows" >/dev/null
  cat > "$work/src/desktop/build-version.txt" <<V
VSVersionInfo(ffi=FixedFileInfo(filevers=(${VER//./,},0,0), prodvers=(${VER//./,},0,0), mask=0x3f, flags=0, OS=0x40004, fileType=1, subtype=0, date=(0,0)),
 kids=[StringFileInfo([StringTable('040904B0', [StringStruct('ProductName','FoxDrop'), StringStruct('FileDescription','FoxDrop'),
  StringStruct('FileVersion','$VER'), StringStruct('ProductVersion','$VER'), StringStruct('CompanyName','FoxDrop')])]),
  VarFileInfo([VarStruct('Translation',[1033,1200])])])
V
  podman run --rm --security-opt label=disable -v "$work:/w" -w /w/src/desktop foxbuild-win \
    xvfb-run -a sh -c 'wine /winpy/python.exe -m PyInstaller --noconfirm --clean --log-level WARN --distpath Z:/w/out/win --workpath C:/b foxdrop.spec; r=$?; wineserver -w; exit $r'
  [ -f "$work/out/win/FoxDrop/FoxDrop.exe" ] && [ -f "$work/out/win/FoxDrop/foxdrop-cli.exe" ]
  podman run --rm --security-opt label=disable -v "$work:/w" foxbuild-nsis \
    makensis -V2 "-DVERSION=$VER" -DSRC=/w/out/win/FoxDrop -DOUT=/w/FoxDrop-Setup.exe -DICON=/w/src/desktop/assets/foxdrop.ico \
    /w/src/packaging/windows/installer.nsi
  cp "$work/FoxDrop-Setup.exe" "$SETUP"
  echo "==> $SETUP"
fi
