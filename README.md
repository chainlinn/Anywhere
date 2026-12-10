# Anywhere — Native Android Client for AI Coding Agents & `herdr-core` over SSH

[![Latest Release](https://img.shields.io/github/v/release/chainlinn/Anywhere?style=flat-square&color=3b82f6)](https://github.com/chainlinn/Anywhere/releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/chainlinn/Anywhere/ci.yml?branch=main&label=CI&style=flat-square)](https://github.com/chainlinn/Anywhere/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/actions/workflow/status/chainlinn/Anywhere/release.yml?label=Release&style=flat-square)](https://github.com/chainlinn/Anywhere/actions/workflows/release.yml)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029)-3ddc84?style=flat-square)](https://github.com/chainlinn/Anywhere/releases/latest)
[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7f52ff?style=flat-square)](https://kotlinlang.org/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)

**Anywhere** is an open-source, native **Android SSH client and mobile companion for `herdr-core` (`hc`)** (paired seamlessly with the desktop [Anytime](https://github.com/chainlinn/Anytime) Herdr workspace) that lets developers monitor, approve, and steer remote **AI coding agents** (**Claude Code**, **OpenAI Codex**, **Gemini CLI**, **Antigravity**, **Pi**, **OpenCode**, **Cursor**, and standard shells) from a phone. Unlike cloud relays or terminal wrappers, Anywhere connects directly to any reachable `IP:Port` over standard SSH (`exec` channel, no PTY) with **zero server-side plugins, zero cloud accounts, and zero modifications** to `hc` or desktop terminals.

> **简体中文简介**：**Anywhere** 是一款面向 `herdr-core (hc)` 的原生 Android 客户端，支持纯 IP 级 SSH 直连（零服务端侵入、无需中转云服务），在手机上随时查看、审批并远程调度运行在电脑或 VPS 上的 **Claude Code、Codex、Antigravity、Pi、Gemini、OpenCode** 等 AI Coding Agents，内置 120Hz 适配/宽屏双模终端与 SHA-256 校验自动更新。

---

## Download & Quick Start

1. **Install the signed APK** from [GitHub Releases](https://github.com/chainlinn/Anywhere/releases/latest) (`Anywhere-vX.Y.Z.apk`, ~10 MB, Android 10+).
2. **Authorize your phone's device key** (generated inside Android Keystore on first launch, visible under *Nodes → Settings → View Ed25519 Public Key*) in `~/.ssh/authorized_keys` on your target host—or authenticate with password / imported private key.
3. **Add any reachable IP** (LAN, Tailscale, WireGuard, or public VPS) running stock `hc`. Anywhere verifies the SSH host fingerprint (TOFU), connects directly via `hc connect`, and syncs live agents, federated jump hops, and pinned sessions automatically.

---

## Why Anywhere? (Comparison with Traditional Mobile SSH Clients)

| Capability | Anywhere | Generic SSH Apps (Termius / JuiceSSH) | Termux + `tmux` |
| :--- | :--- | :--- | :--- |
| **AI Coding Agent Awareness** | Native status (`blocked`, `working`, `done`), brand avatars & 1-line remote AI summaries | None (raw TTY only) | None (manual pane inspection) |
| **Mobile Dispatch UX (`此刻`)** | Chat-style triage stream, `@Agent` replies, collapsible 16-line raw screen & cross-device `herdr.seen` / `herdr.pinned` sync | Raw terminal screen only | Manual window switching |
| **Desktop Layout Protection** | Non-intrusive `宽屏` 2D pan/zoom camera preserves desktop splits; opt-in `适配` reflow hands size back on exit | Forces remote PTY resize | Forces smallest attached client size |
| **Multi-Hop Federation (`节点`)** | Auto-maps N-hop `hc` federated topology, perspective filter & zero-spawn Core RPC RTT | Manual per-host jump config | Manual SSH chaining |
| **Server-Side Intrusion** | **Zero** — speaks stock `hc` Gen-1 binary framed protocol over SSH `exec` | Zero (standard SSH) | Requires `tmux` sessions |
| **Credential & Key Security** | Android Keystore AES-256-GCM vault + strict TOFU host-key pinning; AI API keys never leave remote hosts | Cloud-synced or local vault | Plain filesystem unless encrypted |
| **Terminal Rendering Engine** | Zero-GC 120Hz Canvas VT100/TrueColor (`IntArray` cells, 5,000-line scrollback, JetBrains Mono + CJK alignment) | Native / WebView | Native terminal view |

---

## Supported AI Coding Agents & Shells

Anywhere automatically detects running agents—even when wrapped under `node`, `bun`, `python`, or versioned binaries—and pairs each with its native vector brand avatar:

- **Coding Agents:** Claude Code (`claude`), OpenAI Codex (`codex`), Antigravity (`agy`), Pi (`pi`), oh-my-pi (`omp`), Gemini CLI (`gemini`), OpenCode (`opencode`), Cursor Agent (`cursor`), GitHub Copilot CLI (`copilot`), Amp (`amp`), Kimi (`kimi`), Grok (`grok`), Goose (`goose`), and custom `hc`-reporting agents.
- **Standard Shells & Multiplexers:** `zsh`, `bash`, `fish`, `nu`, `sh`, `tmux`, `ssh`.

---

## Core Capabilities

### 1. Now (`此刻`) — Mobile Agent Dispatch & Focus
- **Summary-First Stream:** Delivers concise agent progress reports and approval prompts with swipe-to-reply, reversible completion checks, and on-demand 16-line raw terminal inspection (`原屏`) that never falsely clears pending state.
- **Collapsible Agent Presence Bar:** Compact header avatar stack expands into a horizontal live Agent rail sorted by urgency (`blocked → working → done → idle`), with 1-tap `@Agent` targeting and long-press direct terminal jump.
- **Integrated Live Focus Sheet:** Instant triage across `待处理` (Pending), `执行中` (Working), and `近期` (Pinned + Recent 5) with bidirectional `herdr.pinned` and `herdr.seen` label synchronization with desktop Herdr / Anytime.
- **Zero-Key Remote AI Summaries:** Discovers models configured on your connected hosts (`~/.pi/agent/models.json`) and executes ephemeral summary requests on the model-owning host—so LAN/localhost LLM proxies work over 5G and API keys never touch your phone.

### 2. Nodes (`节点`) — Multi-Host & N-Hop Fleet Topology
- **120Hz Flat-Virtualized Tree:** Independent `LazyColumn` virtualization across machines, spaces, terminals, and collapsible sub-agents with smart multi-space folding and zero-jitter expand/collapse.
- **N-Hop Perspective Picker:** Switch between `All Nodes` or focus any direct/jump hub and its immediate downstream hops, complete with hop-depth elbow arrows (`↳`) and zero-spawn Core RPC RTT probing.
- **Direct Operations:** Spawn shells in any Space's working directory, send `Ctrl+C`, pin/archive nodes, customize device icons (`LOCAL`, `LAN`, `VLAN`, `VPS`, `RELAY`), and manage offline machines in a global shelf.

### 3. 120Hz Dual-Mode VT100 / TrueColor Terminal
- **Fit Phone Mode (`适配`):** Reflows remote TUI output cleanly to phone width with pinch-to-scale font sizing and inertial scrollback, cleanly restoring desktop focus on exit.
- **Desktop Wide Mode (`宽屏`):** Non-intrusive 2D camera with free pan, inertial fling, centroid-anchored pinch zoom (panorama ↔ 1.85×), and double-tap zoom toggle.
- **Ergonomic Mobile Controls:** Minimal 4-control bar (`Esc`, paired `Tab | ⇧Tab`, `^C`, and a non-focus-stealing tap-to-open **4-way cross D-Pad popover** with hold-to-repeat) paired with a spacious multi-line auto-growing composer with automatic bracketed-paste handling.

### 4. Security & Verified In-App OTA Updates
- **Strict SSH TOFU:** Verifies SHA-256 host fingerprints before credentials are sent; changed host keys hard-stop with an explicit diff dialog.
- **Zero-Rate-Limit OTA Updates:** Fetches CDN-hosted `releases/latest/download/update.json` from GitHub Releases (with GitHub REST API fallback), verifies APK **SHA-256** integrity on device, and hands off via scoped Android `FileProvider` using a permanent Release signing certificate.

---

## Architecture

| Module | Tech Stack | Responsibility |
| :--- | :--- | :--- |
| `:core:protocol` | Pure JVM Kotlin, Coroutines, `kotlinx.serialization` | `herdr-core` Gen-1 9-byte binary frame codec, concurrent Channel-0 JSON-RPC router, automatic `CREDIT` flow control, NDJSON event reducer |
| `:core:vt` | Pure JVM Kotlin | Zero-allocation `IntArray` VT100/xterm/24-bit TrueColor emulator (5,000-line ring scrollback, streaming UTF-8, East-Asian `wcwidth`, `?1049h/l`, DECCKM & bracketed paste) |
| `:core:ssh` | SSHJ, BouncyCastle, EdDSA | Direct IP SSH transport (`exec` channel), Ed25519 device keygen, OpenSSH `SHA256:` host-key verifier |
| `:app` | Jetpack Compose Material 3, Android Keystore | Liquid Glass dual-tab UI (`此刻` / `节点`), 120Hz Canvas terminal renderer, foreground keep-alive service, verified OTA `UpdateManager` |

---

## Build, Test & Release

Requirements: **JDK 17** and **Android SDK (API 36)**.

```bash
# Run unit tests across all 4 modules and assemble Debug APK
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew \
  :core:protocol:test :core:vt:test :core:ssh:test \
  :app:testDebugUnitTest :app:assembleDebug
```

### Automated GitHub Actions Release & OTA
Pushing any SemVer tag triggers [`.github/workflows/release.yml`](.github/workflows/release.yml), which executes all unit tests, builds and signs the R8-shrunk Release APK, computes SHA-256 + `update.json`, and publishes a GitHub Release picked up automatically by installed devices:

```bash
git tag -a v0.1.2 -m "Release v0.1.2"
git push origin v0.1.2
```

---

## Frequently Asked Questions (FAQ)

### How do I control Claude Code, Codex, Gemini CLI, or Pi from an Android phone?
Install Anywhere from [GitHub Releases](https://github.com/chainlinn/Anywhere/releases/latest), ensure `herdr-core` (`hc`) is running on your workstation or VPS, and add that host's IP address in Anywhere via SSH. All live agents appear automatically in **Now (`此刻`)** and **Nodes (`节点`)** for 1-tap replies, approvals, and live terminal control.

### Does Anywhere require installing a server plugin, cloud relay, or modifying `herdr-core`?
No. Anywhere is strictly zero-intrusion: it opens a standard SSH `exec` channel (`hc connect`) directly to your IP and speaks stock `herdr-core` Generation-1 JSON-RPC without writing files to remote hosts or routing traffic through third-party servers.

### How does Anywhere protect SSH credentials, host keys, and LLM API keys?
All SSH passwords, imported keys, and auto-generated Ed25519 device keys are encrypted at rest inside **Android Keystore (AES-256-GCM)**. SSH host keys are verified via TOFU before authentication. For AI summaries, Anywhere never stores or transmits LLM API keys to your phone—summary calls execute transiently on the remote host that already owns the model configuration.

### Will opening a terminal on my phone mess up my desktop split layout?
No. By default, **Wide Mode (`宽屏`)** attaches non-intrusively and lets you pan and pinch-zoom the full desktop width without sending a resize. You can switch to **Fit Phone Mode (`适配`)** at any time for mobile reflow, and Anywhere restores desktop sizing cleanly on exit.

### How do automatic in-app updates work?
Anywhere checks the CDN-cached `update.json` attached to the latest GitHub Release (avoiding GitHub API rate limits), compares SemVer versions, downloads the signed APK with live progress, verifies its **SHA-256** checksum locally, and launches Android's native installer.

---

## License

Distributed under the **MIT License** (`SPDX-License-Identifier: MIT`). See [`LICENSE`](LICENSE) for details.
