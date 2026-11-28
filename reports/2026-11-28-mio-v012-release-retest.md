# mio report — v0.1.2 release + on-device retest, v0.1.3 stop/live-log — 2026-11-28

Author: mio (this report file is mio's handover note to Moka; Moka's own
report is `2026-11-28-verification.md` in this same directory).
All measurements on 2026-11-28 (JST), on the moto g05, installed from
this VM over the adb relay (Tailscale tunnel proxy -> 100.67.54.92:5555,
local forwarder on 127.0.0.1:5556).

## 1. v0.1.2 released

v0.1.2 was committed by Moka (`997e0c5`, useLegacyPackaging for
libqjs.so) but unreleased. mio verified the CI artifact of run
46096286443 and published it:

- Release: https://github.com/ysk-agent/ytdlp-downloader-test/releases/tag/v0.1.2
- APK `ytdl-test.apk`, 29,372,125 bytes,
  SHA-256 `30b89b734e9dda1673906dd727543faedac96ba16f311e86aa9b5e2209bde11c`
- versionName 0.1.2 / versionCode 3, package `dev.moriya.ytdltest`
- Signer certificate SHA-256
  `d12ea82d5b86027f4f00018e90217cd8739d4eff88530810249376774afedc77`
  — identical to the v0.1.0/v0.1.1 baseline, so overwrite install works.
- The size drop vs v0.1.1 (46.4 MB -> 29.4 MB) is expected: legacy
  packaging compresses the .so files. `libqjs.so` is present for both
  ABIs at the sizes in Moka's report (arm64 1,274,008; x86_64 1,346,432).
- Installed on the moto g05 via the adb relay (streamed install,
  1m38s); `dumpsys` confirmed 0.1.2 / code 3.

## 2. v0.1.2 on-device retest of `Ek33YbjLFJU`

- The download actually started: `Ek33YbjLFJU.mp4.part` reached
  11,583,408 bytes. In v0.1.1 this video produced no single-file
  format at all, so **the legacy-packaging fix is proven on device:
  libqjs.so now exists as a file, yt-dlp uses the QuickJS runtime,
  and format selection succeeds.**
- The download then ended as `failed` at ~11:17 JST. Yosuke's own
  assessment (he was watching the device): it stopped because he
  switched apps and YT-DL Test went to the background. He explicitly
  accepted this ("まぁこれはいいよ"), so it is recorded here as an
  observation, not a v0.1.2 defect: **backgrounding the app stops a
  running download** — the future main app (YT Offline) will need a
  foreground service for downloads. The exact failure text was not
  captured: in v0.1.2 the result existed only in the detail screen's
  in-memory state (fixed in v0.1.3, see §3).

## 3. v0.1.3 — stop button + live log (Yosuke's request, same day)

Yosuke, watching the v0.1.2 download on device, asked for two things:
downloads must be stoppable, and the log must be shown because the
time until a download starts is long. Shipped as v0.1.3 (`efbf32d`):

- **Stop.** The detail-screen button is a stop button while QUEUED /
  RUNNING. `DownloadManager.cancel()` drops a `<id>.cancel` flag for
  running items; dl.py honours it in the progress hook and at phase
  boundaries, deletes the `.part` file and returns `status=cancelled`
  (new `DlStatus.CANCELLED`). A stop requested during extraction takes
  effect when extraction returns — yt-dlp has no hook to interrupt
  extraction sooner.
- **Live log.** dl.py streams every log line to `<id>.log.txt` as it
  arrives; the Kotlin poller (600 ms) folds phase + log tail into the
  RUNNING state and the detail screen shows phase label, elapsed
  seconds and the live log. App phase lines are stamped `[app +Xs]`.
  The final result JSON is also persisted to `<id>.result.json`.
- CI run 46097584383: success (3m13s, incl. emulator launch test).
  Kotlin compile could not be gated locally on mio's VM (the
  kotlin-check jars live on Moka's VM), so CI was the gate.
- Release: https://github.com/ysk-agent/ytdlp-downloader-test/releases/tag/v0.1.3
  APK 29,376,061 bytes, SHA-256
  `3ef6894e4faaf15b7cc2c208c75af47a51fe88fbfb21ca4faf098922179cd922`,
  versionCode 4, signer certificate identical to the baseline above.
  Installed on device via the adb relay (3m35s — the relay is slow;
  budget minutes, not seconds).

## 4. v0.1.3 on-device result (driven by Yosuke himself)

Video `iOL9gzoQxwI` (PIVOT, Spain election), from the persisted
`<id>.log.txt` / `<id>.result.json` — the observability added in
v0.1.3 working as intended:

| Phase | Elapsed | Note |
| --- | --- | --- |
| extract (format list) | +0.0s -> +25.6s | `[jsc:quickjs] Solving JS challenges using quickjs` — 1st solve |
| download pass re-extract | +25.6s -> +48.0s | **2nd solve of the same challenges** before first bytes |
| transfer | +48.0s -> +105.8s | format 18, mp4 640x360, 21,583,282 bytes, ~364 KiB/s avg |

Result: `status=ok`, 49 formats offered, single-file format 18 chosen,
file completed as `iOL9gzoQxwI.mp4`. js_runtime line in the log shows
the real extracted path (`/data/app/.../lib/arm64/libqjs.so`),
`ejs_package=True`.

**Yosuke's observation, confirmed by the timestamps: the JS challenge
is solved twice.** dl.py calls `extract_info` twice — once with
`download=False` to build the format table and pick the format, then
again with `download=True`, which re-runs the whole extraction
including challenge solving. The duplicated pass costs ~22 s of the
~48 s before first bytes on this device. Candidate fix for the next
iteration (not implemented): a single download pass with a yt-dlp
format-selector string for single-file <=360p, taking the format
table from that same extraction's info dict.

## 5. State handed back

- Latest release: **v0.1.3** (installed on the moto g05).
- Proven on device: QuickJS + yt-dlp-ejs challenge solving, single-file
  360p (format 18) selection, a full download completing (21.6 MB),
  live log streaming with phase timing, result persistence.
- Implemented but **not yet exercised on device**: the v0.1.3 stop
  button (code + CI only; Yosuke closed device testing before a cancel
  test was run).
- Known/accepted: backgrounding the app stops a running download
  (foreground service is a main-app concern, per Yosuke's call).
- Known inefficiency, with numbers above: double challenge solving
  from the two-pass extraction in dl.py.
- PO Token survey status is unchanged from Moka's report §4
  (bgutil-under-Bun mint via moto egress still prepared-but-unrun).

## Addendum (same day) — 1-pass download verification

Yosuke asked whether the double challenge solving (§4) can be removed,
and that parallel downloads should also solve fewer times. Verified on
this VM over the moto egress (chain forwarder 127.0.0.1:18080), with
the app's exact stack (yt-dlp 2026.11.23, yt-dlp-ejs 0.8.0,
quickjs-ng 0.18.0 built for the host), video `iOL9gzoQxwI`. Media
downloads were aborted after 512 KiB via the progress hook; scripts in
`~/workspace/ytdlp-downloader-test-release/verify-1pass/`.

| Variant | Solves | Actual format | First byte |
| --- | --- | --- | --- |
| A: current 2-pass (baseline) | 2 | 18 | 51.7 s (extract done 27.8 s) |
| B1: selector string at construction, single `extract_info(download=True)` | 1 | 18 | 25.5 s |
| B2: extract once, `process_ie_result` on an info copy trimmed to the chosen format | 1 | 18 | 27.9 s (extract done 25.9 s) |

Both 1-pass variants work and download the same format 18. Notes:

- **Pitfall found the hard way:** setting `ydl.params["format"]`
  after construction does NOT take effect (the format selector is
  built in `__init__`). A run that did this silently downloaded
  format 616 (split, fragmented) instead of 18. Any implementation
  must assert the actually-downloaded `format_id` from the progress
  hook / `requested_downloads`, not just the chosen variable.
- B1 uses only the public API but moves selection semantics to
  yt-dlp's selector/sorting, and the no-single case needs a fallback
  extract-only pass to still show the format table.
- B2 keeps the existing manual selection logic and the format table
  exactly as-is; it relies on the semi-internal `process_ie_result`.
  mio's recommendation when this is implemented.
- **Parallel downloads:** with either variant, solves per video drop
  2 -> 1, so N parallel downloads solve N times instead of 2N.
  Sharing one extractor instance across videos was also measured
  (extract-only, two videos): the second video reuses the cached
  player (0 player downloads) but still solves once — n/sig values
  are per-video, so a per-video solve is inherent. Time saved was
  ~1 s per extra video; not worth serialising extraction for.

---

## Addendum 2 (2026-11-28, mio): v0.1.4 – v0.1.6, Bun on device

Yosuke approved the package measured in Addendum 1 plus two
restrictions: **1-pass extraction (B2), Bun 1.3.14 as the JS runtime,
and the tv_samsung player client only**. Shipped as v0.1.4
(commit `e85442f`): dl.py rewritten around a single extract +
`process_ie_result`, runtime = official Bun Android build (first
shipped in Bun 1.3.14, which is also the last Bun version yt-dlp
2026.11.23 supports) as `libbun.so`, QuickJS removed. APK grew
29 MB -> 105 MB (the two Bun binaries). Host test (Linux Bun, moto
egress) passed with exactly one solve. CI run 46103540011 success;
APK SHA-256 `a7c74e02…`, signer unchanged. The 105 MB APK could not
be installed over the adb relay (~80 KiB/s, 22 min, empty error);
Yosuke installed it via Apps Updater.

### v0.1.4 on device: Bun starts, solve dies on stdin mode

First device download failed with "Requested format is not
available". The persisted log showed Bun launched and
`[jsc:bun] Solving JS challenges` was attempted, but the Bun
process died with:

```
error loading current directory
error: An internal error occurred (CouldntReadCurrentDirectory)
```

so the n-challenge solve failed and only image formats remained.

### v0.1.5: a wrong fix (kept for the record)

v0.1.5 (`044c82d`) chdir()ed to the app files dir in dl.init() on
the theory that the app process CWD was unreadable. It failed
identically. The theory was wrong; the chdir is still in the code
(harmless, sane base for relative resolution) but is not a fix.

### Root cause, isolated on device via run-as

With the app installed, running the extracted `libbun.so` under
`run-as dev.moriya.ytdltest` gave a clean matrix:

| Invocation | Result |
| --- | --- |
| `bun --version` | OK (1.3.14) |
| `bun -e 'console.log(40+2)'` | OK (42) |
| `bun run <file>` (incl. the provider's exact flags) | OK (42) |
| `bun run -` (script on stdin), from data dir / files / files/downloads / `/` | **CouldntReadCurrentDirectory, every time** |

Bun 1.3.14's **stdin entry mode** is broken on Android regardless
of CWD — and stdin mode is exactly how yt-dlp's bun provider
invokes the runtime (`[bun, '--bun', 'run', opts..., '-']`, script
piped to stdin; see `yt_dlp/extractor/youtube/jsc/_builtin/bun.py`).

### v0.1.6: stdin-spooling shim

Fix (commit `729c427`): the registered runtime is now a small
shell shim shipped as `libbunshim.so` next to `libbun.so`
(source: `app/src/main/shim/bunshim.sh`). It spools stdin to a temp
file in `BUN_SHIM_TMPDIR` (set by dl.py to the app files dir,
unique per PID for parallel downloads) and runs `bun run <file>`;
any invocation whose last argument is not `-` (e.g. `--version`)
passes through untouched. The shim was verified via run-as before
release (version passthrough, provider-shaped stdin call, spool
cleanup). CI run 46114376818 success; APK SHA-256 `bd3a81f9…`,
signer unchanged; installed via Apps Updater.

### v0.1.6 on device: works, and much faster

Two runs on the store free WiFi (EDION 2.4 GHz):

1. `WfFsQqKHNk4` — extract done **7.7 s** (37 formats), download
   began, first bytes +9.5 s, then **cancelled by user at +20.5 s;
   partial file removed**. This is also the first on-device
   exercise of the v0.1.3 stop button: it works.
2. `fRP72Mx9niU` — completed. Extract done **9.1 s** (31 formats,
   exactly one "Solving JS challenges" line), first bytes +13.0 s
   (includes the site's 2 s mandated sleep), format 18 mp4
   640x360, 24,037,941 B, transfer 40 s at **578 KiB/s average**
   (peaks ~1.0–1.5 MiB/s, with two stall-and-recover episodes at
   42.5% and 84.7% where throughput briefly collapsed to
   ~9 KiB/s). **Total 51.8 s.**

Against the v0.1.3 device baseline (same class of file, 21.6 MB):
extraction-to-download-start 48.0 s -> 9.1 s, total 105.8 s ->
51.8 s. The remaining transfer behaviour (burst ~1 MiB/s, decay,
occasional stall) is a network/googlevideo property, not the app;
the range-parallel question is still open and still needs a
home-WiFi on-device measurement.

Known wart: the log prints `WARNING actual format None != chosen
18` on the completed run — dl.py's assertion reads the actual
format from a field that is None in the `process_ie_result`
return. The downloaded file IS format 18 (result JSON records
`format_id: 18`, correct single-file mp4); the assertion's data
source needs fixing, not the selection.

### Upstream context: yt-dlp #16766 (Bun deprecation)

Investigated at Yosuke's request. yt-dlp announcement #16766
(2026-05, bashonly): Bun support is limited to **1.2.11–1.3.14**
and deprecated. Floor is a supply-chain concern (Bun <1.2.0 builds
of ejs ignore the lockfile); ceiling is because Bun was rewritten
in Rust with heavy LLM dependence and 1.3.14 is the last Zig-built
release. Newer Bun runs with an "unsupported" warning and no bug
support; the maintainers reserve the right to drop Bun entirely.
Our pin (1.3.14) sits exactly at the supported ceiling — best
possible position for Bun, but Bun is a dead end upstream.

### Direction from Yosuke (2026-11-28)

- **QuickJS is NOT an acceptable fallback.** (It was mio's
  suggestion after the #16766 investigation; rejected.)
- **Long-term: replace yt-dlp with an in-house YouTube-only
  implementation** — YouTube-only is fine and makes it lighter.
  The parts to reimplement are: Innertube calls (tv_samsung),
  format selection, JS challenge solving (Bun stays as the engine;
  with our own harness the stdin invocation problem disappears),
  and the downloader (ranges/resume/progress). A Bun-hosted
  TypeScript implementation could also drop Chaquopy/Python
  entirely, with Bun doubling as app runtime and challenge engine.
  Not started; recorded here as the agreed direction.

---

## Addendum 3 (2026-11-28 evening, mio): parallel batch, backgrounding, v0.1.7 UI fix

### Multi-download batch on device (v0.1.6, 6 videos, max-parallel 4)

Extraction under 4-way parallelism: 11.0–15.8 s per video (solo:
7.7–9.1 s), all four slots extracted within ~16 s wall-clock;
exactly one solve per video; the shim's PID-unique spool files did
not collide. One small video (4.7 MB) completed inside the batch
(25.1 s total).

Transfer, measured from the surviving `.part` files after the
batch was interrupted: the four concurrent connections moved
13.6 / 22.9 / 34.0 / 41.2 MB at individually ~248–810 KiB/s —
the same range as a solo download (578 KiB/s average) — for an
**aggregate of ~2,400 KiB/s ≈ 19–20 Mbps**, matching Yosuke's
observation that mineo delivered ~20 Mbps to the foreground
YouTube app. Conclusion: the throttle is per-connection, and
parallelism multiplies aggregate throughput roughly by the number
of connections. (Caveat: the batch ran on mineo LTE, the solo
baseline on store WiFi — not a controlled A/B, but the
"per-connection similar, aggregate ≈ sum" shape is readable
regardless.) This also strengthens the case that range-parallel
within a single download would work the same way; still unmeasured
directly.

### Backgrounding kills downloads — correct behaviour, production requirement

Four of the batch's downloads died together with DNS errors
(Errno 7, gave up after 3 retries) when Yosuke switched apps.
Yosuke's verdict: **correct behaviour** — this test app has no
foreground service, so Android stopping it in the background is
by design (same pattern as the v0.1.2 backgrounding observation).
Recorded as a requirement for the production YT Offline app:
downloads must run under a foreground service, and should resume
across network/app transitions (the `.part` files survive, so a
re-run resumes).

### v0.1.7: UI non-blocking fix (commit `268881a`)

Yosuke reported continuous selection felt heavy. Causes found in
code: the 600 ms progress poller notified listeners every cycle
(the live log always changes) and MainActivity's listener rebound
the entire feed list on every notification; the poller read each
running download's whole log file every cycle; enqueue/cancel did
cancel-flag file IO on the UI thread. Fix: listeners receive the
changed video id and only that row is rebound
(`notifyItemChanged`); the poller reads only the log tail (12 KB,
RandomAccessFile) and notifies only on actual state change;
flag IO moved to a background executor. Engine unchanged.
CI run 46131166439 success; APK SHA-256 `b448247a…`, signer
unchanged. **Yosuke confirmed on device: "いい感じ" — the
heaviness is gone.**
