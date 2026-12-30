# FoxDrop protocol v1 (pairing v5, discovery v3, knock)

Offline, end-to-end encrypted, mutually authenticated file transfer over any IP link
(shared Wi-Fi, phone hotspot, Ethernet, Wi-Fi Direct). No internet, no server, no accounts. A phone's USB tethering is
deliberately not used: phones ignore connections and probes arriving over it, computers leave it out of pairing codes.

## Identity
Each device owns an EC P-256 key and a self-signed X.509 certificate. Its dates are ignored (trust comes from
the pinned fingerprint; a clock that was wrong when it was made must not matter).
**Device ID = lowercase hex SHA-256 of the certificate's DER bytes.**
On Android the key lives in the AndroidKeyStore (hardware-backed on Pixels/GrapheneOS, non-exportable).
On Linux it is stored encrypted with `systemd-creds --user` (TPM2 where present, no PCR binding, so firmware updates
don't lock it; name `foxdrop-identity`) and only ever decrypted into memory; without systemd-creds it is a 0600 file.

## Transport
TCP + **TLS 1.3 only**. Both sides present a certificate. Nobody is trusted because of a CA:
a peer is accepted **only if its certificate fingerprint is in the local paired list**.
- Listener: default TCP port **47813**: first the **knock** (below), then mutual TLS. Unknown client certificate ->
  handshake fails. No session tickets / resumption: every connection is a full handshake with the certificate check.
- **Knock** (before any TLS, so a stranger never gets a handshake or sees a certificate, whose name and permanent
  fingerprint would identify the device): the connecting device first sends 32 raw bytes
  `nonce(16 random) || HMAC-SHA256(dk, "FDKN3" || receiver device id (32 raw bytes) || nonce || uint64_be(w))[:16]`,
  `w = floor(unix / 30)`. The listener reads exactly 32 bytes (within 5 s in all) and starts TLS only if the tag is valid
  for its own id under some paired `dk` within ±6 windows and the nonce was never seen before; otherwise it closes the
  connection without a byte (counted as a failed handshake). After TLS the certificate must belong to the same paired
  device whose key made the knock. Devices paired without a `dk` can no longer connect (pair again).
- Sender pins the listener's certificate; a different certificate at that address aborts the connection.
- Discovery (hints only, they carry no trust):
  1. **Keyed UDP** (v3): each pair of devices shares a 32-byte discovery key `dk` (agreed inside the pairing TLS session).
     To find peer `X`, broadcast to port 47813 on every local network (255.255.255.255 and each subnet's directed broadcast):
     `nonce(16 random) || HMAC-SHA256(dk, "FDQ3" || X's device id (32 raw bytes) || nonce || uint64_be(w))[:16]`,
     `w = floor(unix / 30)`: 32 bytes that look random (no magic, no clear timestamp, nothing that says "FoxDrop").
     `X` answers unicast with `nonce || HMAC-SHA256(dk, "FDR3" || X's id || nonce || uint64_be(w))[:16]` for the `w` that
     matched (same size: no amplification). The responder only answers if the tag is valid for its **own** id under a
     paired key for some `w` within ±6 windows of its clock (±3 min) and the nonce was not seen before; it handles at most
     10 probes per source address and 100 in total per second. Nothing in a probe identifies either device, so strangers
     can neither find nor track them. (Port 47813 itself is fixed, so traffic to it can still be guessed to be FoxDrop.)
  2. Addresses learned during pairing and from earlier connections (updated on every authenticated connection).
     A sender tries these by **unicast** keyed probe first and only broadcasts (step 1) if the peer is not where it
     was last seen, so steady-state transfers put no broadcast on the network at all; broadcasting is the one
     unavoidable "a transfer is starting" signal, kept to genuine first contact or an address change.
  3. Optional mDNS `_foxdrop._tcp`, TXT `id=<16 hex>`, `v=1` (off by default: it announces the device name to the whole network).
  4. The default gateway (PC joined to the phone's hotspot).
  5. A phone whose receiver is on sends one **unicast** probe to each paired device's last known address when it joins a
     Wi-Fi or gets a new address there. Whoever receives a valid probe may remember its source address as a hint for the next send.

## Network policy (both sides)
FoxDrop only talks to **local addresses**: private (RFC 1918, ULA), link-local and loopback. Connections, pairing attempts and
discovery packets from any other address are dropped without an answer, and no device ever connects to one. A listener ignores
an address for 5 minutes after 5 failed handshakes within 60 s (loopback exempt) and runs at most 16 handshakes at a time, 4 per
address.

## Wi-Fi Direct (no shared network)
When the devices share no network, the phone and the computer build their own Wi-Fi Direct link next to their normal
Wi-Fi (both stay connected). The link is only a cable: it carries nothing but the same mutual-TLS transfer.
- **Addresses** (`p2p`, lowercase `aa:bb:cc:dd:ee:ff`) are exchanged only inside TLS: in the pairing `pair`/`paired`
  frames and in `offer`/`accept`. Malformed values are ignored. A device only ever requests a peer whose address it
  learned this way.
- **The phone always hosts the group** (group owner intent 15, Android's `192.168.49.0/24`); the computer joins as a
  plain client and refuses the link if it would have to host it or route (an address outside that subnet or `.1`).
- **No prompt, no idle radio activity:** Android connects without asking only when the phone itself requested the peer,
  so the phone requests the computer at the moment the computer (which only searches while sending or `foxdrop link`
  runs) requests the phone. The phone is only visible while it is sending or during a user-started
  "Receive from PC" window (Quick Settings tile, 10 minutes, renewed visibility every 90 s, then hidden).
- The computer connects only after the phone's own request has arrived (it reads `P2P-GO-NEG-REQUEST` /
  `P2P-INVITATION-RECEIVED` for that address from wpa_supplicant's journal) and never connects unasked; without a
  readable journal it stays visible 8 s first.
- After the transfer the computer disconnects and the phone removes the group.
- Firewall (computer): TCP+UDP 47813 from `192.168.49.0/24` only.

## Doorbell (Bluetooth LE, phone -> computer without a shared network)
While the phone waits to send over Wi-Fi Direct (at most 90 s), it advertises a legacy, **non-connectable,
non-scannable** advertisement from a random address with manufacturer data (company id `0xFFFF`, reserved for
internal use and used by many devices) consisting only of the tag (16 bytes, no magic or version byte):
`HMAC-SHA256(dk, "FDBELL3" || receiver device id (32 raw bytes) || uint64_be(floor(unix/30)))[:16]`.
The computer listens **passively** (BlueZ AdvertisementMonitor `or_patterns` on the company id, matched in the
controller; it never transmits) and accepts the tag for windows t-1..t+1 under any paired `dk`; at most one link
session at a time and one attempt per peer per 30 s.
A valid doorbell only makes the computer start its Wi-Fi Direct search; trust still comes from TLS.
Computer requirements: bluetoothd `Experimental = true`, PyGObject (optional: without it, `foxdrop link`).

## Phone to phone (Wi-Fi Direct without a prompt)
Phones announce `"p2p_join": true` inside TLS (pairing frames, `offer`, `accept`). To send to such a phone without a
shared network, the sender creates an autonomous Wi-Fi Direct group whose credentials both phones derive on their own
(nothing secret is transmitted): `k = HMAC-SHA256(dk, "FDGRP1" || receiver id (32 raw bytes) || uint64_be(w))`,
`w = floor(unix/30)` when the group is created; network name `"DIRECT-" || hex(k[0:5])`, passphrase
`base64url_nopad(k[5:21])`. It then rings a **"join" doorbell** (same advertisement rules as above) with the tag
`HMAC-SHA256(dk, "FDBELL4" || receiver id || uint64_be(w))[:16]`, keeping `w` fixed for up to 90 s.
The receiving phone, while FoxDrop is on, listens with a low-power, hardware-filtered scan for company id `0xFFFF`,
accepts the tag for `w` in now-3..now+1 under any paired `dk` (each `(peer, w)` once), derives the same credentials
and joins the group with them (no negotiation, so neither phone shows a prompt). The sender finds the receiver with
keyed UDP discovery on the group and connects over the same mutual TLS; trust still comes only from TLS.
Computers ignore "join" doorbells. The receiver leaves the group after the transfer (or after 2 minutes if nobody
connected); the sender removes it.

## Computer to computer (Wi-Fi Direct)
Computers that have a Wi-Fi Direct device announce `"p2p_ll": true` (with `p2p`) inside TLS. Computers never show
a connection prompt, so both simply ask for each other through NetworkManager (`wifi-p2p` connection to the other's
`p2p` address); the radios pick the group owner. Nobody runs DHCP, NAT or routing: each side uses a fixed
**link-local** address both compute, `169.254.(1 + h[0] mod 254).(1 + h[1] mod 254)/16` with
`h = HMAC-SHA256(dk, "FDLL1" || that computer's device id (32 raw bytes))`. The sender rings the **version 1
doorbell** for the receiver (BlueZ LE broadcast, same format as a phone's), opens its side and connects with mutual
TLS to the receiver's derived address (doorbell tag `FDBELL3`); the receiver opens its side when it hears the doorbell (or by hand with
`foxdrop link <sender>`) and keeps the link while the sender's link is up. The sender closes the link when done.
Firewall (receiver): TCP 47813 from `169.254.0.0/16`.

## Framing
`frame = uint32_be length || UTF-8 JSON object` (length <= 1 MiB). File bytes are raw, outside frames.

## Pairing (once per device pair; port 47814, only open while pairing)
Host (shows QR, TLS server-auth only) -> Joiner (scans QR).
Any device can be the host: a computer (`foxdrop pair`) or a phone ("Show my pairing code"); any device can
join (phone: scan the QR; computer: `foxdrop pair --uri '<link>'`). Phone and computer run exactly the same steps.

QR / link: `foxdrop://pair?v=5&h=<ip,ip>&p=<pair port>&l=<listen port>&f=<host device id>&t=<token>&n=<host name>`
`t` = 128-bit random single-use token, valid ~120 s, max 5 wrong attempts. `h` lists only local addresses of physical links (no VPN, bridges or a phone's USB tethering).

0. **Pairing knock:** the joiner first sends `nonce(16) || HMAC-SHA256(t as ASCII, "FDKNP3" || nonce)[:16]` (32 raw
   bytes; for a short code `t = s`). The host starts TLS only if it matches its token or short code; otherwise it closes
   the connection (counts as a wrong attempt). Nobody without the code sees the host's certificate.
1. Joiner connects to `h:p` over TLS 1.3 and **compares the server certificate's fingerprint with `f` before sending anything**; mismatch = abort (this is what defeats a man-in-the-middle: the QR is the out-of-band channel).
2. Joiner picks a random 32-byte number `nj` and sends `{"type":"pair","v":5,"commit":c,"token":t,"name":"...","port":<its listen port>,"cert":"<base64 DER>","p2p":"<Wi-Fi Direct address, optional>"}`
   with the **commitment** `c` = hex `SHA-256("FOXDROP-COMMIT1" || joiner id || nj)`.
3. Host checks the token (constant-time; a valid token is spent whatever happens next: one attempt per code) and the version,
   picks its own random 32-byte `nh` and answers `{"type":"confirm","nonce":<hex nh>}` (else `{"type":"error","reason":..}`).
   Only now the joiner sends `{"type":"reveal","nonce":<hex nj>}`; the host checks it against `c` and aborts if it differs.
4. **Typed confirmation codes.** `d = SHA-256("FOXDROP-SAS3" || host id || joiner id || nh || nj || t)` (ids as 32 raw
   bytes, `t` as ASCII); host code = `uint64_be(d[0:8]) mod 10^6`, joiner code = `uint64_be(d[8:16]) mod 10^6`, formatted
   `"123 456"`, each device computing both on its own from the certificates it saw. Each device shows **its own** code and
   asks the user to **type the other device's** code (3 tries; its own code is never accepted). Because the two codes
   differ, nobody can confirm by copying their own screen. This defeats someone who photographed or scanned the QR first
   (the user's real device shows a different code, or none) and a man in the middle with the short code.
   **Why the commitment:** a man in the middle talks to both devices with certificates of its own and needs the codes on both
   sides to match. Up to v4 it could simply try certificates until they did (10^6 tries: under a second). Now each side's
   random number is fixed before the attacker can know the other's, so it gets one blind guess in 10^6 per pairing attempt.
   A device must never fall back to an older version of this exchange.
5. Joiner sends `{"type":"confirm","ok":true|false}` (true only if the host's code was typed correctly). Host, only if
   the joiner's code was typed correctly on the host and the joiner confirmed, stores the joiner's cert with a fresh random
   discovery key `dk` and answers `{"type":"paired","name":"...","dk":"<base64 32 bytes>","p2p":"<optional>"}` (else `{"type":"error","reason":..}`).
6. Joiner stores the host cert (from step 1), name, addresses `h`, port `l`, `dk`.
Later connections use mutual TLS, which proves the joiner really holds the private key.

### Short code (computer to computer, no camera)
The host also shows `<last octet of h>-<dddd>-<dddd>` (8 random digits, `s`; the full address may replace the octet).
The joiner builds candidate addresses from its own networks' first three octets plus that octet, connects to the
pairing port and sends `s` as the `token`. Without the QR's `f` the joiner cannot pin the certificate in advance; it
takes the presented certificate's fingerprint as the host id, and the **typed confirmation codes** (computed with `t = s`)
and the commitment in step 2 are what defeat a man in the middle. (An eavesdropper can work out `s` from the knock:
it is only a doorbell, not what protects the pairing.) Same limits as the long token: single use, ~120 s, at most 5 wrong attempts
(10^8 possible codes).

## Transfer (mutual TLS, listener port)
```
sender   -> {"v":1,"type":"offer","name":"<sender name>","p2p":"<optional>","files":[{"path":"dir/a.jpg","size":123}, ...]}
receiver -> {"type":"accept","p2p":"<optional>"}  |  {"type":"reject","reason":"declined|too large|not enough space|busy"}
sender   -> for each file in order: <size raw bytes><32-byte SHA-256 of those bytes>
receiver -> {"type":"done","ok":true,"received":N}  |  {"type":"done","ok":false,"reason":".."}
```
Receiver rules (MUST): paths are `/`-separated relative paths; reject empty, `.`/`..` components, leading `/`,
backslashes, control characters (C0, DEL, C1), invisible / bidirectional formatting characters (U+061C,
U+200B-U+200F, U+202A-U+202E, U+2060-U+2069, U+FEFF: they can disguise a name in the Accept prompt), lone
surrogates, components > 200 bytes; cap file count (10 000) and total size (without integer overflow); check free
space; ask the user before accepting; write to a temp name, verify SHA-256, then move into place **without
overwriting** (add ` (1)`) and without following symlinks; one transfer at a time; timeouts on every read.
Frames nested deeper than 16 levels may be refused (real frames nest 3).
Senders replace characters receivers refuse with `_` and shorten names to 200 bytes (keeping the extension).

## Unpair (mutual TLS, listener port)
Instead of an offer, a device that removes a peer may send `{"v":1,"type":"unpair"}`; the receiver removes **the
authenticated sender** (and nothing else) from its paired list and answers `{"type":"unpaired"}`. Best effort: only
over the local network (never Wi-Fi Direct), only while FoxDrop is switched on, a few seconds at most; the sender
removes the peer locally whether or not it got the answer. Older versions treat it as a bad offer and keep the pairing.
