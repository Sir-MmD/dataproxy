<div align="center">

<img src="docs/icon.png" alt="DataProxy" width="112" height="112" />

# DataProxy

SOCKS5 and HTTP proxy for Android that pins outbound traffic to the cellular network.

[![Release](https://img.shields.io/github/v/release/Sir-MmD/dataproxy?style=flat-square&color=3DDC97&label=release)](https://github.com/Sir-MmD/dataproxy/releases/latest)
[![License](https://img.shields.io/badge/license-MIT-3DDC97?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/Android-8.0%2B-3DDC97?style=flat-square&logo=android&logoColor=black)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-3DDC97?style=flat-square&logo=kotlin&logoColor=black)](https://kotlinlang.org)

</div>

## What it does

DataProxy runs a SOCKS5 server on your phone. Clients on the same Wi-Fi point at
`phone-ip:1080`, and every socket the proxy opens is bound to the cellular
network, regardless of which network Android treats as the default.

```mermaid
graph TD
    C["Laptop / TV box / another phone"]
    P["DataProxy<br>listening on phone-ip:1080"]
    D["Carrier DNS resolvers"]
    N["Internet"]

    C -->|"SOCKS5 over Wi-Fi"| P
    P -->|"hostnames resolved over cellular"| D
    P -->|"TCP and UDP, every socket bound to cellular"| N
```

The listener stays on the Wi-Fi interface so clients can reach it, while TCP,
UDP and DNS all leave over cellular. There is no VPN service, no root, no
iptables rules and no tethering. Only the sockets DataProxy opens are affected;
the rest of the phone keeps using Wi-Fi normally.

Devices that cannot use SOCKS5 can use the optional HTTP proxy instead. If you
would rather not use cellular, outbound traffic can be switched to Wi-Fi or to
Android's default network.

<div align="center">
  <img src="docs/screenshots/home.jpg" alt="DataProxy home screen" width="300" />
</div>

## Install

Current release: **v1.5**

Grab `DataProxy-v1.5.apk` from
[Releases](https://github.com/Sir-MmD/dataproxy/releases/latest).
Requires Android 8.0 or newer.

## Usage

1. Open the app and grant the permissions it asks for.
2. Pick a listen address and port under **Listen** (default `0.0.0.0:1080`).
3. Optionally turn on **HTTP proxy** on the same screen (default port `8080`),
   or choose a different **Outbound network**. Cellular is the default.
4. Optionally set a username and password under **Auth**. They apply to both
   proxies.
5. Tap the power button.

Then point your client at the phone's IP on that port.

With SOCKS5, use remote DNS so hostnames resolve over cellular rather than on the client:

| Client | Setting |
|---|---|
| curl | `--socks5-hostname`, or a `socks5h://` URL |
| Firefox | enable "Proxy DNS when using SOCKS v5" |
| Chrome | uses remote DNS with SOCKS5 already |

The HTTP proxy needs no such setting, clients always send it the hostname:

```bash
curl -x http://phone-ip:8080 https://example.org
```

## Staying alive in the background

Android, and Samsung, Xiaomi, Huawei and OnePlus in particular, will kill a
background proxy to save battery. The **Anti-Kill** screen shows which of the
relevant settings are still missing and links straight to them: battery
optimisation, auto-launch, background activity and the Recents lock. It can also
restart the proxy automatically after a reboot.

## Protocol support

SOCKS5:

- `CONNECT` (TCP) and `UDP ASSOCIATE`, per RFC 1928
- Username/password authentication per RFC 1929, toggleable without restarting
- IPv4, IPv6 and domain address types
- `BIND` is not implemented and returns `REP_COMMAND_NOT_SUPPORTED`

HTTP:

- `CONNECT` tunnels, which is what HTTPS uses, and plain `http://` requests
- Basic proxy authentication, with the same credentials as SOCKS5
- TCP only. Use SOCKS5 for UDP

In cellular mode, hostnames are resolved through the cellular link's own DNS
servers. In the other modes Android's resolver is used on the chosen network.

## Limitations

**IPv6 depends on your carrier.** If the APN is IPv4 only, the cellular link has
no IPv6 route, so IPv6-only destinations are unreachable. The proxy reports them
as network-unreachable, and clients will usually then resolve those names
themselves over whatever network they can reach.

**A SOCKS5 proxy cannot guarantee DNS privacy.** It only ever sees the names a
client chooses to send it. If a client resolves a hostname locally and connects
by IP, that lookup never reaches the phone. Enable remote DNS on the client.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | Outbound sockets |
| `ACCESS_NETWORK_STATE` | Request and hold the outbound network handle |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | Keep running with the screen off |
| `POST_NOTIFICATIONS` | Status notification (Android 13+) |
| `READ_BASIC_PHONE_STATE` | Operator name and radio type in the header |
| `RECEIVE_BOOT_COMPLETED` | Optional auto-start after reboot |
| `WAKE_LOCK` | Hold the CPU awake while proxying |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Prompt to exempt the app from Doze |

Nothing is collected or sent anywhere. Traffic counters and the device list are
in-memory only and reset when the proxy stops.

## Building

```bash
./gradlew :app:assembleRelease
```

Needs JDK 17 and Android SDK 36. Signing is optional: without a keystore at
`app/keystore/dataproxy-release.jks` the build produces an unsigned APK.

## Contributors

Thank you to everyone who has improved DataProxy:

- [@jerry155756294](https://github.com/jerry155756294) built the HTTP proxy and the choice of
  outbound network ([#4](https://github.com/Sir-MmD/dataproxy/pull/4)).
- [@NickLD](https://github.com/NickLD) fixed throughput under many connections, and added
  the configurable connection limit, the Mbps display and the automated builds
  ([#1](https://github.com/Sir-MmD/dataproxy/pull/1), [#2](https://github.com/Sir-MmD/dataproxy/pull/2),
  [#3](https://github.com/Sir-MmD/dataproxy/pull/3)).

## License

MIT. See [LICENSE](LICENSE).
