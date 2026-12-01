<p align="center"><img src="logo.png" width="160" alt="Oktobot" /></p>

# Oktobot Phone Control MCP

Give an AI agent its own isolated Android display. An authenticated MCP server runs directly on the phone, and input stays confined to the virtual display — it never falls back to the main screen. Uses Root or Shizuku for privileged display operations, with optional tunneling through frpc or Cloudflared.

## Features

- MCP server on the phone with Bearer-token auth
- Isolated virtual display; observe (accessibility tree / screenshot), tap, swipe, type, launch apps
- Exclusive control leases; local touch revokes remote control immediately
- Approval notifications for takeover and cross-display app restarts
- Optional frpc / Cloudflared tunnels
- UI in English, 简体中文, 繁體中文

## Install

Download the APK from [Releases](https://github.com/seko121/oktobot-phone-control-mcp/releases), install it on Android 13+, and grant Root or Shizuku access. MCP client setup and tool reference: [docs/MCP.md](docs/MCP.md).

## Build

Requires JDK 25 and Android SDK 37. See [docs/BUILD.md](docs/BUILD.md).

```sh
./gradlew :app:assembleDebug
```

## About

Maintained by [seko121](https://github.com/seko121).

Modified fork of [lejw0925/android-virtual-screen](https://github.com/lejw0925/android-virtual-screen), whose virtual-display code is adapted from [Mangi-11/Eta](https://github.com/Mangi-11/Eta).

## License

[PolyForm Noncommercial 1.0.0](LICENSE) — noncommercial use only. Upstream Required Notices are preserved; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
