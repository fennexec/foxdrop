#!/usr/bin/env bash
# Builds the files to hand out, into dist/:
#   FoxDrop-<version>.apk          signed, universal Android APK (Android 10+, every CPU type)
#   foxdrop-<version>-1-any.pkg.tar.zst   Arch Linux package with KDE Plasma integration
# The APK signing key is NOT in this repository: android/keystore.properties (gitignored) points to it,
# or set FOXDROP_KEYSTORE + FOXDROP_KEYSTORE_PASSWORD. Keep that key safe: updates must be signed with it.
# Usage: scripts/build-release.sh [apk|arch]   (default: both)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST="$ROOT/dist"; mkdir -p "$DIST"
VER="$(sed -n 's/^pkgver=//p' "$ROOT/packaging/arch/PKGBUILD")"
REL="$(sed -n 's/^pkgrel=//p' "$ROOT/packaging/arch/PKGBUILD")"
# A file people already have must never be replaced by different contents under the same name.
for f in "$DIST/FoxDrop-$VER.apk:apk" "$DIST/foxdrop-$VER-$REL-any.pkg.tar.zst:arch"; do
  if [ -e "${f%:*}" ] && { [ "${1:-all}" = all ] || [ "${1:-all}" = "${f##*:}" ]; }; then
    echo "${f%:*} already exists. Raise the version (versionName/pkgver) or pkgrel in packaging/arch/PKGBUILD first." >&2
    exit 1
  fi
done
what="${1:-all}"

if [ "$what" = all ] || [ "$what" = apk ]; then
  ( cd "$ROOT/android"
    export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk}"
    ./gradlew --no-daemon -q clean assembleRelease lintRelease )
  apk="$ROOT/android/app/build/outputs/apk/release/app-release.apk"
  [ -f "$apk" ] || { echo "No signed APK: is the signing key configured? (see top of this script)" >&2; exit 1; }
  apksigner="$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/*/apksigner | sort -V | tail -1)"
  "$apksigner" verify "$apk"
  cp "$apk" "$DIST/FoxDrop-$VER.apk"
  echo "==> $DIST/FoxDrop-$VER.apk"
fi

if [ "$what" = all ] || [ "$what" = arch ]; then
  work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
  mkdir "$work/foxdrop-$VER"
  ( cd "$ROOT" && cp -r --parents linux/foxdrop linux/foxdrop-setup-wifi-direct packaging/linux README.md PROTOCOL.md LICENSE "$work/foxdrop-$VER/" )
  tar -C "$work" --owner=0 --group=0 -czf "$work/foxdrop-$VER.tar.gz" "foxdrop-$VER"
  cp "$ROOT/packaging/arch/PKGBUILD" "$ROOT/packaging/arch/foxdrop.install" "$work/"
  ( cd "$work" && PACKAGER="FoxDrop <foxdrop@example.invalid>" PKGDEST="$work/out" \
      makepkg -f --nodeps --noconfirm >/dev/null )
  pkg="$(ls "$work"/out/foxdrop-"$VER"-*.pkg.tar.zst)"
  # makepkg's .BUILDINFO lists every package installed on the build machine and its temp paths: drop those
  # (a package built in a clean chroot wouldn't have them either), then repack exactly like makepkg does.
  mkdir "$work/repack"
  fakeroot -- bash -c '
    set -e; cd "$1"; bsdtar -xpf "$2"
    grep -v "^installed = " .BUILDINFO | sed "s|^builddir = .*|builddir = /build|; s|^startdir = .*|startdir = /build|" > .B
    mv .B .BUILDINFO; touch -d @"$(sed -n "s/^builddate = //p" .PKGINFO)" .BUILDINFO
    rm .MTREE
    LANG=C bsdtar -czf .MTREE --format=mtree \
      --options="!all,use-set,type,uid,gid,mode,time,size,sha256,link" .PKGINFO .BUILDINFO .INSTALL usr
    { printf "%s\n" .MTREE .PKGINFO .BUILDINFO .INSTALL; find usr | LC_ALL=C sort; } |
      LANG=C bsdtar --no-fflags -cnf - --files-from - | zstd -q -c -T0 -19 > "$3"
  ' _ "$work/repack" "$pkg" "$DIST/$(basename "$pkg")"
  echo "==> $DIST/$(basename "$pkg")"
fi
