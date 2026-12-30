#!/usr/bin/env bash
# FoxDrop installer for Linux.
#   Program + service file live in   ~/.config/foxdrop/
#   `foxdrop` command (symlink) in   ~/.local/bin/foxdrop
#   Keys/paired devices stay in      ~/.local/share/foxdrop/   (not touched, survives reinstalls)
#
# Usage: ./install-linux.sh [--enable] [--deps] [--no-wifi-direct] [--uninstall] [--src DIR]
#   --enable     also start the receiver service now and at every login
#   --deps       install optional helpers (pacman, apt, dnf or zypper; asks for sudo)
#   --no-wifi-direct  don't offer to set up Wi-Fi Direct (NetworkManager's wpa_supplicant backend)
#   --uninstall  remove the program and service (keeps your keys and downloads)
#   --src DIR    FoxDrop folder to install from (default: the folder this script is in)
set -euo pipefail

DEST="${XDG_CONFIG_HOME:-$HOME/.config}/foxdrop"
BIN="$HOME/.local/bin"
UNITDIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
SRC="" ; ENABLE=0 ; DEPS=0 ; UNINSTALL=0 ; WIFIDIRECT=1

while [ $# -gt 0 ]; do
  case "$1" in
    --enable) ENABLE=1 ;;
    --deps) DEPS=1 ;;
    --no-wifi-direct) WIFIDIRECT=0 ;;
    --uninstall) UNINSTALL=1 ;;
    --src) SRC="${2:?--src needs a folder}"; shift ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

have() { command -v "$1" >/dev/null 2>&1; }
say() { printf '\033[1m==>\033[0m %s\n' "$*"; }

if [ "$UNINSTALL" = 1 ]; then
  if have systemctl; then
    systemctl --user disable --now foxdrop.service 2>/dev/null || true
  fi
  rm -f "$UNITDIR/foxdrop.service" "$BIN/foxdrop" "$BIN/foxdrop-setup-wifi-direct"
  rm -rf "$DEST"
  have systemctl && systemctl --user daemon-reload 2>/dev/null || true
  say "Removed. Your keys/paired devices are still in ~/.local/share/foxdrop (delete that folder to forget them)."
  exit 0
fi

# ---- find the source folder
if [ -z "$SRC" ]; then
  here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  SRC="$here"
fi
[ -f "$SRC/linux/foxdrop" ] || { echo "Cannot find $SRC/linux/foxdrop. Use --src /path/to/foxdrop" >&2; exit 1; }

# ---- requirements
have python3 || { echo "python3 is required (install it with your package manager)" >&2; exit 1; }
have openssl || { echo "openssl is required (install it with your package manager)" >&2; exit 1; }
python3 -c 'import ssl,sys; sys.exit(0 if hasattr(ssl,"VERIFY_X509_PARTIAL_CHAIN") else 1)' \
  || { echo "Your Python/OpenSSL is too old (need Python 3.10+)." >&2; exit 1; }

if [ "$DEPS" = 1 ]; then
  say "Installing optional helpers (QR code in terminal, notification buttons)"
  if   have pacman;  then sudo pacman -S --needed --noconfirm qrencode libnotify iw
  elif have apt-get; then sudo apt-get install -y qrencode libnotify-bin iw
  elif have dnf;     then sudo dnf install -y qrencode libnotify iw
  elif have zypper;  then sudo zypper install -y qrencode libnotify-tools iw
  else say "Unknown package manager: install qrencode, libnotify (notify-send) and iw yourself."
  fi
fi

# ---- install
say "Installing to $DEST"
mkdir -p "$DEST" "$BIN" "$UNITDIR"
install -m 755 "$SRC/linux/foxdrop" "$DEST/foxdrop"
install -m 755 "$SRC/linux/foxdrop-setup-wifi-direct" "$DEST/foxdrop-setup-wifi-direct"
for f in PROTOCOL.md README.md LICENSE; do
  [ -f "$SRC/$f" ] && install -m 644 "$SRC/$f" "$DEST/$f"
done
ln -sfn "$DEST/foxdrop" "$BIN/foxdrop"
ln -sfn "$DEST/foxdrop-setup-wifi-direct" "$BIN/foxdrop-setup-wifi-direct"

cat > "$UNITDIR/foxdrop.service" <<EOF
[Unit]
Description=FoxDrop receiver (offline encrypted file transfer)
After=network.target

[Service]
ExecStart=$DEST/foxdrop listen
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes

[Install]
WantedBy=default.target
EOF

if have systemctl && systemctl --user show-environment >/dev/null 2>&1; then
  systemctl --user daemon-reload
  if [ "$ENABLE" = 1 ]; then
    systemctl --user enable --now foxdrop.service
    say "Receiver service is running (journalctl --user -u foxdrop -f)"
  fi
else
  say "systemd user session not available here: skipped service setup (run '$DEST/foxdrop listen' by hand)"
fi

case ":$PATH:" in *":$BIN:"*) ;; *) say "Note: $BIN is not in your PATH. Add it, e.g. in ~/.zshrc or ~/.bashrc: export PATH=\"\$HOME/.local/bin:\$PATH\"" ;; esac
have qrencode    || say "Tip: install 'qrencode' to see the pairing QR code in the terminal (or run with --deps)"
have notify-send || say "Tip: install 'libnotify' for the Accept/Decline pop-up (or run with --deps)"

# ---- Wi-Fi Direct (explains, asks and only then uses sudo; never changes anything without a terminal)
if [ "$WIFIDIRECT" = 1 ] && [ -t 0 ]; then
  set +e; "$DEST/foxdrop-setup-wifi-direct" --check -q; wd=$?; set -e
  if [ "$wd" = 1 ]; then echo; "$DEST/foxdrop-setup-wifi-direct" || true; fi
  [ "$wd" = 2 ] && say "Wi-Fi Direct needs NetworkManager (not running here): FoxDrop will use shared networks only."
fi

cat <<EOF

Done. Next:
  foxdrop pair                                  # shows a QR code: scan it with the FoxDrop app on the phone
  systemctl --user enable --now foxdrop.service # receive in the background (or re-run: ./install-linux.sh --enable)
  foxdrop send <phone-name> file.jpg            # send
Firewall: allow TCP+UDP 47813 on your local network (pairing also uses TCP 47814 for 2 minutes).
EOF
