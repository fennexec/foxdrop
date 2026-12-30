# Developing FoxDrop

[PROTOCOL.md](PROTOCOL.md) is the contract between all versions. Change it together with every side that speaks it.

| Path | What |
|---|---|
| `linux/foxdrop` | the whole Linux program: one Python file, standard library only |
| `linux/foxdrop-setup-wifi-direct` | optional helper that prepares NetworkManager for Wi-Fi Direct (`--check`, `--undo`) |
| `desktop/engine.py` | runs `linux/foxdrop` **unchanged** and swaps what depends on Windows or on packaging (key storage, adapters, file names) |
| `desktop/gui.py` | the window (PySide6) for AppImage and Windows; talks to the engine in JSON lines, never touches network or key |
| `android/` | the Android app (Kotlin, no Play Services) |
| `packaging/` | Arch package, KDE widget and menu, AppImage, Windows installer |

## Rules that must not be weakened
1. TLS 1.3 only, both sides authenticated by **pinned certificate**, no certificate authority, no session resumption.
2. Pairing: fingerprint checked before the token is sent, commitment before the random numbers, codes **typed** on the other device, a
   token is used up by its first attempt, no fallback to older versions.
3. Every transfer asks the user. Names and sizes are validated, nothing is overwritten, every file's SHA-256 is checked.
4. Local addresses only; no internet, cloud, relay, analytics.
5. Discovery and doorbell packets carry nothing recognisable; no valid knock, no TLS, no answer.
6. Wi-Fi Direct: the phone hosts, a computer never routes or hands out addresses.
7. The private key is never on disk in the clear where the system offers something better.
8. Off means off.

## Tests
```sh
python3 linux/tests/test_e2e.py                       # the Linux program against itself: protocol, attacks, files
python3 desktop/tests/test_interop.py                 # desktop/engine.py against linux/foxdrop (needs: pip install cryptography)
ENGINE=dist/FoxDrop-1.0-x86_64.AppImage python3 desktop/tests/test_interop.py      # the finished AppImage
ENGINE='wine .../foxdrop-cli.exe' ENGINE_WINDOWS=1 python3 desktop/tests/test_interop.py   # the Windows build under Wine
```
The suites use fixed ports: don't run two at once in the same network namespace. They never touch real radios and keep their
identities in temporary folders (`FOXDROP_HOME`).

## Building
The version is `pkgver` in `packaging/arch/PKGBUILD`, `APP_VERSION` in `linux/foxdrop`, and `versionName` / `versionCode` in
`android/app/build.gradle.kts`. The scripts refuse to overwrite a file that already exists in `dist/`: a released file never changes.

- `scripts/build-release.sh [apk|arch]`: the APK (JDK 21, Android SDK platform 35, your signing key) and the Arch package (on Arch).
- `scripts/build-desktop.sh [appimage|windows]`: AppImage and Windows installer; needs only podman.
- A quick debug APK without any key: `cd android && ./gradlew assembleDebug`.

### Signing your own APK
Android only installs signed apps, and only accepts updates signed with the same key. The key of the official APK is not in this
repository, so your own build is a different app to Android: uninstall the official one first (and pair again).

```sh
mkdir -p ~/.local/share/foxdrop-signing && cd ~/.local/share/foxdrop-signing
keytool -genkeypair -keystore release.jks -alias foxdrop -keyalg EC -groupname secp256r1 -validity 10000 -dname "CN=My FoxDrop"
cat > keystore.properties <<EOF
storeFile=$PWD/release.jks
storePassword=the password you just chose
keyAlias=foxdrop
EOF
chmod 600 *
ln -s "$PWD/keystore.properties" <repository>/android/keystore.properties    # ignored by git
```
Never commit these files, and keep a backup: without the key you can't publish updates.

## Things learned the hard way
- **Wi-Fi Direct needs NetworkManager with wpa_supplicant**; iwd can't join Android's groups. Never run a second supplicant next to it.
- Android hides its own Wi-Fi Direct address, so computers find the phone by its Wi-Fi Direct *name*. It connects without a prompt only
  if the phone asked first: the computer waits until that request shows up in wpa_supplicant's journal.
- The AppImage must bundle **no system libraries** except the small xcb / xkbcommon helpers: a bundled libsystemd broke the start on Arch.
- Windows 10's own TLS has no TLS 1.3 for programs like this, so OpenSSL is bundled.
- Many Wi-Fi routers don't pass broadcasts on to phones: that is why a phone sends a unicast probe when its address changes.
- Renaming a function in `linux/foxdrop` can break `desktop/engine.py`: run the interop tests.

## Known limits
Windows has no Wi-Fi Direct and no Bluetooth doorbell. The installer isn't signed (SmartScreen warns). Android doesn't start FoxDrop
after a reboot. The Linux doorbell needs PyGObject and BlueZ's experimental interface.
