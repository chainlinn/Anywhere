# Anywhere (Android)

Native Android companion app for **`herdr-core` (`hc`)** — pure IP-level direct SSH connection with zero intrusion into `hc` or `herdr-app`, crafted with **Apple iOS 26 Liquid Glass × Obsidian / Coastal Linen** restraint and a zero-GC 120Hz Canvas VT100/TrueColor terminal engine.

## Highlights
- **Zero Server Intrusion:** Connects straight to any reachable `IP:Port` over SSH (`exec` channel, no PTY) speaking the official `herdr-core` Generation-1 binary framed protocol — zero remote files written.
- **此刻 (Now):** Telegram-inspired central dispatch stream with real brand Agent avatars (`Claude`, `Codex`, `Antigravity`, `Pi`, `Gemini`, `OpenCode`, `Cursor`, etc.), live horizontal Agent presence rail, integrated `待处理 / 执行中 / 近期` focus sheet with cross-device `herdr.pinned` & `herdr.seen` sync, and remote zero-key AI summaries.
- **节点 (Nodes):** 120Hz flat-virtualized device tree supporting N-hop federated topology, perspective dropdown filter, smart multi-space folding, Core RPC RTT probing, and global archive shelf.
- **120Hz Dual-Mode Terminal:** `适配` (Fit Phone reflow) and `宽屏` (non-intrusive desktop 2D pan/zoom camera), paired with a minimalist 4-control bar (`Esc`, `Tab | ⇧Tab`, `^C`, single unified 4-way tactile trackpad D-pad) and a spacious auto-growing multi-line composer.
- **Security First:** Strict TOFU SSH host-key verification before credentials are sent; device Ed25519 keys & credentials encrypted at rest via Android Keystore AES-256-GCM.
- **Verified In-App OTA Updates:** Fetches CDN-cached `update.json` from GitHub Releases (zero API rate limit), verifies SHA-256 integrity on device, and hands off seamlessly to Android PackageInstaller.

## Architecture
- `:core:protocol` — Pure JVM Kotlin `herdr-core` Gen-1 binary frame codec, concurrent Channel-0 JSON-RPC router, `CREDIT` flow control, NDJSON event reducer.
- `:core:vt` — Pure JVM Kotlin zero-allocation `IntArray` VT100/xterm/24-bit TrueColor terminal emulator (5,000-line scrollback, UTF-8, East-Asian `wcwidth`, `?1049h/l`, bracketed paste).
- `:core:ssh` — Pure JVM Kotlin SSHJ transport, BouncyCastle Ed25519 keygen, OpenSSH `SHA256:` host-key verifier.
- `:app` — Jetpack Compose Material 3 Android app with Liquid Glass navigation dock and OTA `UpdateManager`.

## Build & Test
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew :core:protocol:test :core:vt:test :core:ssh:test :app:testDebugUnitTest :app:assembleDebug
```

## Release & Auto-Update Workflow
Tagging any SemVer release automatically triggers `.github/workflows/release.yml`, which runs all unit tests, builds & signs the R8-shrunk Release APK, generates SHA-256 + `update.json`, and publishes a GitHub Release picked up automatically by installed devices:

```bash
git tag -a v0.1.1 -m "Release v0.1.1"
git push origin v0.1.1
```
