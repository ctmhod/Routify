<p align="center"><img src="docs/icon.png" width="128" alt="Routify app icon"></p>

<h1 align="center">Routify</h1>

Share your phone's connection as a hotspot and send the traffic of connected devices through a VLESS or VMess server (Trojan and Reality links are planned). Built for old rooted phones, but the proxy mode works without root.

> Status: 1.0. Releases are tested on Android emulators (Android 11 and 13, proxy mode and the launch screen) and on real phones and tablets. Root mode and the Wi-Fi Direct repeater cannot run on an emulator, so they have had less testing.

## Screenshots

| Tethering | Clients | VPN |
| --- | --- | --- |
| <img src="docs/screenshots/01-tethering.png" width="240" alt="Tethering tab: hotspot, repeater and tethering switches"> | <img src="docs/screenshots/02-clients.png" width="240" alt="Clients tab"> | <img src="docs/screenshots/03-vpn.png" width="240" alt="VPN tab: Connect, servers and the proxy addresses"> |
| **Saved servers** | **Settings** | |
| <img src="docs/screenshots/04-servers.png" width="240" alt="Saved servers with edit, delete and share"> | <img src="docs/screenshots/05-settings.png" width="240" alt="Settings"> | |

## What it does

The app has four tabs:

1. **Tethering**: start a Wi-Fi hotspot, a temporary hotspot, or a repeater (for phones that cannot run Wi-Fi and hotspot at the same time).
2. **Clients**: list connected devices with live speed and data used, and set a speed limit and a data limit for each one. With no limit set, a device uses the whole connection. Counting and limits need root and work for IPv4 clients.
3. **VPN**: paste a `vless://` or `vmess://` link, or tap **Enter by hand** and fill in Address, Port, User ID, Host, Path and SNI, then connect. Powered by Xray-core.
4. **Settings**: theme (Auto, Dark, Light), what Connect covers, **Auto start services**, VPN log detail, an error log with personal data hidden, the default limits for every device, and the option below.

### Fair sharing between devices

Off by default, and it needs root. **Settings > Share the internet fairly between devices** turns it on. With it on, every device that is using the internet gets its own queue on the hotspot interface: a guaranteed share of the line, and the whole line as its ceiling. When everyone is busy each device gets its share; when a device is quiet the others take what it is not using, at once, with nothing to configure and nothing to count. A device that is on its own is never shaped at all, and a device with a limit of its own (set on the Clients page or in the default limits) keeps that limit and is left out of the split.

The queueing is `tc` HTB with `fq_codel` under every device where the kernel has it (otherwise the class keeps its own queue), which holds packets back instead of dropping them: a device that reaches its share slows down without the connection seeing loss, and every device's own queue stays short. It is attached to the interface the device is on, so it works the same whether the traffic goes out directly or through the VPN server. The one number the queueing needs is how fast the line is; Routify takes that from what the devices actually moved, and it can always grow. Download is shaped on the way out of the hotspot interface; upload comes in on that interface, where `tc` can only police (which drops), so it is redirected to an `ifb` device and shaped there. If the kernel has no `tc` or no `ifb`, nothing is shaped at all rather than capping a device the wrong way.

### VPN modes

- **Root mode**: all TCP and DNS traffic from hotspot devices is redirected through the server. UDP is proxied too when the phone's kernel supports TPROXY.
- **Proxy mode (no root)**: Routify opens a local proxy (HTTP on port 8080, SOCKS on port 1080). Devices on your hotspot set it as the proxy in their Wi-Fi settings. Only apps that follow the Wi-Fi proxy are covered.
- The proxy has no username or password on purpose: anyone who can reach your hotspot network can use it.
- **Auto** (default) uses root mode when root works and proxy mode otherwise.
- **Settings > What Connect covers**: **This device only** (like a normal VPN app, nothing is shared and the proxy listens on this device only), **Other devices only** (default), or **This device and other devices**. Android asks for VPN permission the first time. Routify itself is left out of the VPN so there is no loop.
- **Settings > Auto start services**: off by default. When Routify is opened again after it was closed, killed or crashed (or after a restart or update), it switches back on what was on before. Android may ask for the "Modify system settings" permission for the hotspot.
- **Keep the connection healthy**: while connected, Routify checks the tunnel regularly and reconnects by itself if it breaks.
- **Multiplexing** (on by default): every app connection travels inside one warm connection to the server instead of opening its own. Without it, a download that uses the whole link leaves no room for the handshake a new connection needs, so pages stop opening until the download ends. A server that does not multiplex is detected when connecting, and gets one connection per app for that session only.
- While the VPN is on, a notification keeps Routify running in the background.

### Untrusted server certificate

By default Routify checks the server's TLS certificate. If you run your own server and its certificate has expired or is self-made, you can turn on **Settings > Allow untrusted server certificate**. Routify then reads the certificate the server shows and pins it by its SHA-256 hash, so only that exact certificate is accepted. Leave it off unless you know why you need it.

## Requirements

- Android 10 or newer (API 29+)
- Root is needed for root mode, speed and data limits and some hotspot features. Proxy mode does not need it.

## Download

Get the latest APK from the [releases page](../../releases), or straight from [Routify.apk](https://github.com/ctmhod/Routify/releases/latest/download/Routify.apk). The file is always named `Routify.apk` and it works on every device (64-bit ARM, 32-bit ARM and 64-bit x86). Releases are signed with a permanent key, so later versions install over earlier ones.

## Build

Releases are built and published by GitHub Actions (`.github/workflows/release.yml`). `.github/workflows/test.yml` builds a debug APK and checks that the app launches on an Android emulator, with a screenshot as evidence.

## Credits and license

Routify is licensed under the [Apache License 2.0](LICENSE).

Credits and third-party licenses are in [NOTICE](NOTICE).

