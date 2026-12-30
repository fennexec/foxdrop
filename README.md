# FoxDrop

Send files between your phone and your computers, like AirDrop: **offline, encrypted, no account, no server, no internet.**
Works on **Android, Windows and Linux**, in every direction, also phone to phone and computer to computer.

Pair two devices once. After that, pick a file, pick the device, and tap **Accept** on the other side. That's it.

## Download

Everything is on the [**release page**](https://github.com/fennexec/foxdrop/releases/latest):

| Your device | File |
|---|---|
| Android 10 or newer | `FoxDrop-1.1.apk` |
| Windows 10 / 11 (64-bit) | `FoxDrop-1.1-Setup.exe` |
| Linux, any distribution since about 2019 (64-bit PC) | `FoxDrop-1.1-x86_64.AppImage` |
| Arch Linux and relatives, with KDE Plasma extras | `foxdrop-1.1-1-any.pkg.tar.zst` |

- [Install](#install): [Android](#android) · [Windows](#windows-10-and-11) · [Linux AppImage](#linux-appimage) · [Arch](#arch-linux-package) · [other Linux](#other-linux-without-the-appimage)
- [Keys: do I have to create any?](#keys-do-i-have-to-create-any)
- [Pair two devices](#pair-two-devices-once)
- [Send and receive](#send-and-receive)
- [Without a shared Wi-Fi](#without-a-shared-wi-fi)
- [Firewall](#firewall-linux)
- [If something doesn't work](#if-something-doesnt-work)
- [How safe is it?](#how-safe-is-it)

## Install

### Android

1. Download `FoxDrop-1.1.apk` on the phone and open it. Android asks to allow installing from your browser or file manager: allow it.
   Play Protect may warn that it doesn't know the app; that is normal for apps from outside the Play Store.
2. Open FoxDrop and allow **notifications** (that is where you accept files) and **Nearby devices**. Android 10 to 12 ask for
   **Location** instead, because that is how those versions protect Wi-Fi Direct; FoxDrop never reads your location.
3. Switch **FoxDrop on**.
4. Recommended: Settings → Apps → FoxDrop → Battery → **Unrestricted**, so Android doesn't stop it in the background.
5. Optional: add the **FoxDrop tile** (the paw) to Quick Settings, and allow **Display over other apps** for a panel that drops
   down when files arrive.

No Google Play Services needed. After a restart of the phone, switch FoxDrop on again (app or tile).

### Windows 10 and 11

1. Download `FoxDrop-1.1-Setup.exe` and run it. Windows shows **"Windows protected your PC"** because the installer has no paid
   certificate: click **More info → Run anyway**, then allow the installation.
2. The installer adds the firewall rules by itself (devices on your own network only) and a **FoxDrop** entry in Explorer's
   **Send to** menu.
3. Open **FoxDrop** from the Start menu. To receive files without opening it first: **Settings → Start FoxDrop when I log in**.

Uninstall: Settings → Apps → FoxDrop. Received files and paired devices stay.

### Linux: AppImage

1. Download `FoxDrop-1.1-x86_64.AppImage`, make it executable and open it:
   ```sh
   chmod +x FoxDrop-1.1-x86_64.AppImage
   ./FoxDrop-1.1-x86_64.AppImage
   ```
   (or: file properties → allow executing, then double-click). Nothing is installed. If it complains about FUSE, install
   `fuse3`, or start it with `--appimage-extract-and-run`.
2. Open the [firewall](#firewall-linux) if you have one (Fedora and openSUSE do by default).
3. To receive files without opening it first: **Settings → Start FoxDrop when I log in**. On desktops without a tray (plain
   GNOME) FoxDrop receives while its window is open.

The same file is also the command line version: `./FoxDrop-1.1-x86_64.AppImage pair`, `send`, `devices`, ...

### Arch Linux: package

```sh
sudo pacman -U foxdrop-1.1-1-any.pkg.tar.zst
sudo pacman -S --needed --asdeps qrencode libnotify zenity     # QR code, Accept pop-up, file dialog (KDE: kdialog)
systemctl --user enable --now foxdrop                          # receive in the background
```

On KDE Plasma you also get: right-click in Dolphin → **Send with FoxDrop**, a **FoxDrop widget** for the panel or system tray
(on/off, devices, drop files on it), and a menu entry.

### Other Linux, without the AppImage

Needs Python 3.10 or newer, `openssl` and `iw`.

```sh
git clone https://github.com/fennexec/foxdrop && cd foxdrop
./install-linux.sh --deps --enable       # --deps: also QR code and pop-ups; --enable: receive in the background
```

Remove it again with `./install-linux.sh --uninstall` (keeps your keys and files). Don't mix this with the Arch package.

## Keys: do I have to create any?

**No.** Each device creates its own secret key by itself when FoxDrop first starts, and pairing exchanges everything else.
There is no password, no key file to copy and nothing to register.

| Device | Where its secret key is kept |
|---|---|
| Android | in the phone's security chip or secure hardware; it can't be copied out |
| Windows | encrypted by Windows for your user account (`%LOCALAPPDATA%\FoxDrop`) |
| Linux | encrypted with the computer's TPM chip if systemd 256 or newer is there, else a file only you can read (`~/.local/share/foxdrop`) |

- **Start over with a new key:** Android: clear the app's storage. Windows / Linux: quit FoxDrop and delete the folder above. Then
  pair again.
- **New phone or computer:** keys can't be moved. Install FoxDrop there, pair it, and remove the old device on the others.
- **Lost a device?** Remove it on all your other devices: it can then no longer reach them.

Only people who *build their own APK* need to create a key, to sign the app: see [DEVELOPMENT.md](DEVELOPMENT.md#signing-your-own-apk).

## Pair two devices (once)

Both devices need FoxDrop 1.0 or newer and must be on the **same Wi-Fi or network** while pairing (one phone's hotspot works too; no
internet needed). One device shows a code, the other reads it, and then **you type each device's 6-digit code on the other
one**. Those codes prove that nobody sits in between, so take them from the real screens, never from a message.

In the apps the code first grows as a small tree and turns into the QR code by itself after about two seconds. Tap it to go back and
forth. The tree is only for show; if you switched animations off in your system, you see the code right away.

| | Show the code on | Read it on |
|---|---|---|
| **Phone + computer** | computer: **Pair a device…** (Linux terminal: `foxdrop pair`) | phone: **Scan a code** |
| **Phone + phone** | one phone: **Show my code** | other phone: **Scan a code** |
| **Computer + computer** | one computer: **Pair a device…** (`foxdrop pair`); it also shows a short code like `27-4821-7730` | other computer: **Pair a device… → Enter a code** (`foxdrop pair --code 27-4821-7730`) |

No camera? Use **Copy link** on the device that shows the code and open the link on the other: phone **Paste a pairing link
instead**, computer **Enter a code**, terminal `foxdrop pair --uri '<link>'`. A code is valid for 2 minutes and for one attempt.

## Send and receive

| | Send | Receive |
|---|---|---|
| **Android** | in any app: **Share → FoxDrop** → pick the device. Or in FoxDrop: **Send files** | tap **Accept** in the panel or notification. Files are in **Downloads/FoxDrop** |
| **Windows** | drop files on the device in the window, or **Send files…**, or in Explorer right-click → **Send to → FoxDrop** (Windows 11: first *Show more options*). Folders: **⋯ → Send a folder…** | click **Accept**. Files are in **Downloads\FoxDrop** (Settings can change it) |
| **Linux AppImage** | drop files on the device in the window, or **Send files…** | click **Accept**. Files are in **~/Downloads/FoxDrop** |
| **Linux terminal** | `foxdrop send <device> files...` | the `foxdrop` service asks with a pop-up |

Good to know:
- FoxDrop must be **on** on both devices. Off really means off: nothing listens, nothing is sent.
- Every transfer asks first; there is no automatic accept. No answer within a minute counts as **Decline**.
- Nothing is overwritten: a second `photo.jpg` becomes `photo (1).jpg`. Every file is checked after the transfer.
- Up to 20 GB and 10,000 files per transfer (Linux: `foxdrop config --max-size-mb` changes what you accept).
- **Remove a device:** Android: tap it in the list. Computer: **⋯ → Remove this device…**. Terminal: `foxdrop unpair <device>`.
  If the other device is reachable, it forgets you too.

<details>
<summary><b>All Linux commands</b></summary>

| Command | What it does |
|---|---|
| `foxdrop pair` | show a pairing code; join another one with `--uri '<link>'` or `--code <short code>` |
| `foxdrop send <device> files...` | send files or folders. `<device>`: name, id, `auto` (last used) or `ask`. `--pick`: file dialog. `--direct`: only over Wi-Fi Direct |
| `foxdrop devices` | list paired devices |
| `foxdrop unpair <device>` | remove one, on both sides if it is reachable (`--local`: only here) |
| `foxdrop status [--json]` | on or off, receiver running, where the key is kept |
| `foxdrop config --name <name>` | how others see this computer. Also `--download-dir`, `--max-size-mb`, `--enabled on\|off` |
| `foxdrop listen` | the receiver; normally the `foxdrop` user service runs it (`journalctl --user -u foxdrop -f`) |
| `foxdrop link <device>` | open a Wi-Fi Direct link by hand |

</details>

## Without a shared Wi-Fi

- **Any devices, simplest:** switch on one phone's **hotspot** and connect the other device to it. No mobile data is used.
- **Phone and phone:** nothing to set up. With Bluetooth and FoxDrop on, they build their own Wi-Fi Direct link.
- **Phone and Linux** (package or install script): send once over a normal Wi-Fi first, so the devices know each other's Wi-Fi
  address. Then run `foxdrop-setup-wifi-direct` on the computer: it checks what is needed (NetworkManager with
  wpa_supplicant), explains every change and asks before making it; `--undo` takes it back. To receive **on the phone**, tap the
  FoxDrop tile (visible to your own devices for 10 minutes). For the phone to reach the computer without a click there, install
  `python-gobject` and set `Experimental = true` in `/etc/bluetooth/main.conf`; otherwise run `foxdrop link <phone>`.
- **Linux and Linux:** the same setup on both.
- **Windows** needs a shared network or a hotspot.

## Firewall (Linux)

Windows is set up by the installer, Android needs nothing. On Linux, open port **47813** (TCP and UDP) for receiving and
**47814** (TCP) for pairing. Anyone without your pairing gets no answer on either.

```sh
# ufw (Ubuntu, Mint, many others). Use your own network if it isn't 192.168.x.x
sudo ufw allow from 192.168.0.0/16 to any port 47813 proto tcp comment foxdrop
sudo ufw allow from 192.168.0.0/16 to any port 47813 proto udp comment foxdrop
sudo ufw allow from 192.168.0.0/16 to any port 47814 proto tcp comment foxdrop-pair

# firewalld (Fedora, openSUSE)
sudo firewall-cmd --permanent --add-port=47813/tcp --add-port=47813/udp --add-port=47814/tcp && sudo firewall-cmd --reload
```

Two Linux computers over Wi-Fi Direct also need `sudo ufw allow from 169.254.0.0/16 to any port 47813 proto tcp`.

## If something doesn't work

| Problem | Try |
|---|---|
| "Could not reach ..." | FoxDrop on, on both? Same network? Guest Wi-Fi often keeps devices apart. A VPN that blocks local traffic? Linux firewall (above)? |
| Still not found | Compare the **clocks**: they must agree within 3 minutes. Typical on PCs with both Windows and Linux. |
| Computer can't find the phone | Send something from the phone once: the computer then knows its new address. |
| No Accept question on the phone | Allow notifications for FoxDrop, set its battery use to Unrestricted, and check that it is on. |
| No Accept question on Linux | Install `libnotify` (0.8 or newer has the buttons), or `zenity` / `kdialog`. |
| Pairing says "update FoxDrop on both devices" | One of them is older than 1.0. Devices paired with 0.8 or 0.9 stay paired after the update. |
| Two devices are paired but only one knows it | Remove the pairing on both, then pair again. |
| Wi-Fi Direct does nothing on Android 10 to 12 | Switch **Location** on. |

Something else? [Open an issue](https://github.com/fennexec/foxdrop/issues) and add the output of `journalctl --user -u foxdrop -n 50`
(Linux) or `adb logcat -s FoxDrop` (Android). Check it for names and addresses you'd rather not publish.

## How safe is it?

- **Encrypted end to end** with TLS 1.3. Each device only trusts the exact devices you paired; there is no certificate authority
  and no server that could be broken into.
- **Pairing can't be intercepted unnoticed:** the two typed codes only match if the devices talk directly to each other.
- **Strangers on the same Wi-Fi see nothing useful:** without a key from pairing, a device gets no answer at all, not even a name.
  Searching for a device uses packets that look random.
- **Local only:** FoxDrop refuses every address outside your own network. No analytics, no updates "phoning home".
- **Received files** never overwrite others and can't leave the download folder. Windows additionally treats them like downloads and
  checks programs before their first start.

What it can't do: protect files on a device that is itself infected, or judge whether a file is safe to open. On the network one
can still see *that* two devices exchange data on port 47813, and how much. Nobody has independently audited FoxDrop yet.

Details: [PROTOCOL.md](PROTOCOL.md). Security problem found? Please open an issue that only says so, without the details, and ask how
to send them.

**Checking a download:** compare it with `SHA256SUMS` on the release page (`sha256sum -c SHA256SUMS --ignore-missing`, Windows:
`Get-FileHash <file>`). The APK is signed with the certificate `a2d614d4a02598248bf1faac2308b9531d865427b633ef4e67e12a302ee4984a` (SHA-256).

## Building, licence

How to build and test everything: [DEVELOPMENT.md](DEVELOPMENT.md).

**Licence, in plain words** ([full text](LICENSE)):
- Everyone may use FoxDrop for free, at home and at work. Companies too.
- You may share it and change it.
- Nobody may take money for it, and nobody may claim it's theirs. A changed version needs its own name; only the original is FoxDrop.

Version 1.0 was still released into the public domain; this licence applies from 1.1 on. The downloads also contain parts by others
under their own licences ([list](licenses/THIRD_PARTY.md)).
