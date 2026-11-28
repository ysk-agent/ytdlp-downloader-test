# Verification report — 2026-11-28

Scope: the download-engine questions behind the YT-DL Test app
(ysk-agent/ytdlp-downloader-test): what stock yt-dlp does on a real
device, why some videos offer no single-file format, and what the
PO Token provider landscape looks like for the future main app.

All measurements were made on 2026-11-28 (JST). Egress routes are
named exactly: "VM direct" is this VM's own egress, "moto egress" is
the moto g05's connection, reached from the VM through the tailnet
tunnel and the Moka VPN proxy on the phone.

## 1. Baseline on device (v0.1.0, stock yt-dlp)

- App: v0.1.0, yt-dlp 2026.11.23 on Chaquopy (Python 3.11), no JS
  runtime, no PO Token provider, no ffmpeg.
- Test video `Ek33YbjLFJU` (from the economy feed): extraction
  succeeded via the **visionos** client; 47 formats, **all split**
  (video-only + audio-only), so the app reported `no_single_360`.
  The log carried the warning "No supported JavaScript runtime could
  be found … some formats may be missing."

## 2. Decisive A/B over moto egress (VM, yt-dlp 2026.11.23)

Same video, same egress (moto), three configurations:

| Configuration | Formats | Single-file | Notes |
| --- | --- | --- | --- |
| Stock (no runtime) | 47 | 0 | Reproduces the on-device result exactly |
| + QuickJS runtime only | 47 | 0 | Solver script skipped: "Remote component challenge solver script (quickjs) was skipped"; n challenge solving failed |
| + QuickJS + `yt-dlp-ejs` package | 48 | **1** | Format **18** (mp4 640x360, avc1.42001E + mp4a.40.2); no warnings |

Conclusions:

- The single-file 360p format was missing because JS challenge
  solving was not happening, not because the video lacks one.
- Both halves are required: a **JS runtime** to execute the solver,
  and the **`yt-dlp-ejs`** package that ships the solver scripts.
  yt-dlp core does not bundle the full scripts; without the package
  it falls back to remote components (GitHub/npm), which are off by
  default.
- The earlier VM-direct attempt at this A/B was inconclusive: the
  VM's egress IP is bot-flagged ("Sign in to confirm you're not a
  bot") in both configurations. Egress identity decides the test.

## 3. Fix shipped as v0.1.1

- CI cross-builds **quickjs-ng 0.18.0** from source with the NDK
  into `jniLibs` as `libqjs.so` (arm64-v8a 1,274,008 bytes;
  x86_64 1,346,432 bytes). The release tarball ships
  `gen/repl.c`/`gen/standalone.c` pre-generated, so one clang
  invocation per ABI suffices. The binary is named `.so` so it lands
  in `nativeLibraryDir`, the only location Android allows an app to
  execute a bundled binary from.
- yt-dlp's invocation contract (read from the 2026.11.23 wheel):
  version probe is `qjs --help` (first line must read
  "QuickJS-ng version …"), execution is `qjs --script <file>` with
  the result on stdout and any stderr treated as failure. The host
  build was verified against both before wiring the app.
- `build.gradle`: pip adds `yt-dlp-ejs==0.8.0`; versionCode 2.
- `dl.py` receives the `libqjs.so` path at init and passes
  `js_runtimes={"quickjs": {"path": …}}` to yt-dlp; the runtime/EJS
  state is printed into every result's log line.
- CI history: first run failed at the QuickJS link
  (`-lpthread` has no stub in Bionic; both pthread and dl live in
  libc) — fixed by linking only `-lm`. Second run passed,
  including the emulator launch test.
- Release: https://github.com/ysk-agent/ytdlp-downloader-test/releases/tag/v0.1.1
  APK 46,430,973 bytes, SHA-256
  `c7da1f99084fc682556d04cc75e7487ed9d419fd77762f6ecd95dfa34351e204`,
  signer certificate SHA-256
  `d12ea82d5b86027f4f00018e90217cd8739d4eff88530810249376774afedc77`
  (identical to the v0.1.0 baseline).
- Installed on the moto g05 via the adb relay (streamed install,
  ~2.5 min) and confirmed on-device: versionName 0.1.1,
  versionCode 2. The remaining check is the on-device re-test of
  `Ek33YbjLFJU` with v0.1.1 (expect format 18 to download).

QuickJS size context: ~1.3 MB per ABI (host build: 1.37 MB
unstripped), versus ~113 MB for the Bun Android binary.

## 4. PO Token provider survey (for the main app design)

- yt-dlp cannot mint PO Tokens itself; it consumes them via its POT
  framework (manual `po_token` extractor args or provider plugins).
  Minting means executing YouTube's BotGuard challenge.
- **bgutil (TypeScript, the reference provider)**: Node server;
  runs BotGuard inside **jsdom** (the DOM stand-in) with the native
  `canvas` module for fingerprinting. Dependencies verified from
  its package.json (v2.0.2: jsdom ^29.1.1, canvas ^3.2.3,
  bgutils-js ^4.0.3, engines node>=22). The DOM substitute and the
  Node APIs are the host's job; bgutils-js itself has no runtime
  dependencies.
- **bgutil-ytdlp-pot-provider-rs (Rust)**: single binary, no Node.
  Correction of an early misreading in this chat: it does embed a
  JS engine — `rustypipe-botguard` depends on **deno_core 0.331**
  (V8), with Deno's Rust-implemented web APIs as the environment
  instead of jsdom.
  - Verified on the VM: mints real PO Tokens in ~4 s (script mode
    and HTTP server mode); content-bound TTL ~6 h, session minter
    lifetime 43,200 s.
  - Its proxy option does **not** reach the BotGuard/Innertube
    fetch path in this build: with env proxies unset, a dead proxy
    (127.0.0.1:9) still minted, and a logging relay saw zero
    connections across CLI `-p`, per-request `proxy`, and server
    mode. Minting via moto egress could therefore not be
    demonstrated with this binary; on-device this is moot, since
    the binary's direct egress would be the phone's own connection.
  - Android gate: `rusty_v8` (checked v152.2.0) ships **no**
    `aarch64-linux-android` prebuilt archive (linux-gnu and
    linux-musl exist), so an Android build of the deno_core route
    needs a V8 source build or archive substitution.
- **Bun**: the BgUtils generator supports `bun` as a runtime.
  Bun v1.4.5 ships an official Android build
  (`bun-linux-aarch64-android.zip`, 49 MB); the binary is a genuine
  Bionic executable (ELF64 AArch64 PIE, interpreter
  `/system/bin/linker64`, NEEDED libc/libm/libdl only), 113 MB
  unpacked. On the VM, Bun (x86_64) and the bgutil provider's 315
  npm packages are installed and ready; actually executing the
  provider under Bun (and minting via moto egress) is prepared but
  not yet run.
- **QuickJS**: not a PO Token route (no DOM stand-in, no Node
  APIs); its role is the EJS challenge solving of section 2.
  An on-device WebView running BgUtils exists in the wild and
  matches the main design's spike-gated WebView fallback.

## 5. Infrastructure note

- The Moka VPN proxy on the phone answers at **100.67.54.92:8080**
  (the moto-g05 node) via the tailnet tunnel — chained CONNECT test
  fetched example.com with HTTP 200. The older record of
  100.102.129.64:8080 (stock Tailscale node) accepts nothing
  (empty reply). The 2026-11-27 memory note was corrected.
