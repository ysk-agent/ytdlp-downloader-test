"""yt-dlp download engine for the downloader test app.

One public entry point, download(video_id), which:
  1. fetches the format list (extract_info, download=False),
  2. picks the best single-file format (video+audio in one file) at or
     below 360p -- no ffmpeg is present, so split formats cannot merge,
  3. downloads that one format from the SAME extraction (see v0.1.4
     below), reporting progress to a per-video JSON file that the
     Kotlin side polls,
  4. returns a JSON string describing exactly what happened, including
     the full format table, the yt-dlp log lines, and -- on failure --
     the complete traceback. Observation is the point of this app, so
     nothing is swallowed or summarised away.

If no single-file format at or below 360p exists, the result status is
"no_single_360" and the format table shows what was offered instead
(the split-only case).

v0.1.17 spike: a PO Token provider IS configured now -- bgutil
(script mode, bundled in assets and extracted by the Kotlin side)
running under the same Bun via a "node" wrapper, after a VM-side
re-investigation (2026-11-29) showed bgutil mints real PO Tokens
under Bun, including without the canvas native package. Whether
tv_samsung requests tokens, whether the on-device mint fits the
plugin's 20 s timeout, and whether a canvas-less token clears an
active bot wall are what this spike is on device to find out. When
the bundle is absent the engine falls back to no provider, as
before.

v0.1.1: a QuickJS runtime (quickjs-ng, built in CI and bundled via
jniLibs as libqjs.so) and the yt-dlp-ejs solver package are wired in,
after an A/B over the phone's own egress (2026-11-28) showed the
single-file 360p format only appears when both are present.

v0.1.3 (at Yosuke's request, 2026-11-28): downloads can be stopped --
the Kotlin side drops a <video_id>.cancel file and the progress hook /
phase boundaries honour it cooperatively, deleting the .part file --
and the log is streamed live to <video_id>.log.txt with [app +Xs]
phase markers, because the start-up phase (extraction + JS challenge
solving) is slow and was previously a black box. The final result JSON
is also persisted to <video_id>.result.json for post-mortem reading.

v0.1.4 (Yosuke, 2026-11-28): three speed changes, each measured first
on the VM over the phone's egress (see the reports/ addendum):
  * ONE extraction pass. Previously extract_info ran twice (format
    list, then download), solving the JS challenges twice. Now the
    download reuses the extracted info via process_ie_result on a
    copy whose format list is trimmed to the chosen format. (Setting
    params["format"] after construction does NOT work -- the format
    selector is built in __init__; a run that tried it silently
    downloaded a split format instead of the chosen single file.)
  * The JS runtime is Bun (official Android build, pinned to 1.3.14 --
    the first release with Android binaries and the last version this
    yt-dlp supports) instead of QuickJS: the challenge-solve segment
    measured ~7.9 s under QuickJS and ~0.03 s under Bun on the VM.
    Bun ships via jniLibs as libbun.so, like libqjs.so did.
  * Extraction uses only the tv_samsung player client, which is where
    the single-file format 18 comes from; the visionos client added
    ~4 s and only HLS variants. The format table therefore lists
    ~31 formats instead of ~49.

v0.1.5: on-device v0.1.4 failed -- Bun started but died with
"error loading current directory (CouldntReadCurrentDirectory)",
so the n-challenge solve failed and only image formats remained.
v0.1.5 chdir()ed to the files dir on the theory that the app
process's CWD was unreadable; v0.1.5 failed identically.

v0.1.6: the real cause, isolated on device via run-as: Bun's STDIN
entry mode (`bun run -`, which is exactly how yt-dlp's bun provider
invokes the runtime) fails with CouldntReadCurrentDirectory from
EVERY working directory, while `bun run <file>` and `bun -e` work
from the same directories. Fix: the registered runtime is now a
shim (app/src/main/shim/bunshim.sh, shipped as libbunshim.so next
to libbun.so) that spools stdin to a temp file in BUN_SHIM_TMPDIR
and runs that; non-stdin invocations (e.g. --version) pass through.
Verified via run-as before release: --version passthrough, the
provider's exact stdin invocation shape, and spool cleanup. The
v0.1.5 chdir stays (harmless, and a sane base for any relative
resolution), but it is not the fix.

v0.1.9 (Kotlin side publishes; dl.py only supplies the fields):
the result now also carries uploader / channel_id / upload_date /
webpage_url / duration, which Publisher.kt embeds into the MP4 as
one JSON record (plus standard title/artist atoms) before copying
the file into MediaStore (Movies/YT Offline). Also, the actual
downloaded format is now asserted from the progress hook's
info_dict -- requested_downloads entries carry format_id=None,
which produced the spurious "actual format None" warning in
v0.1.6-v0.1.8 logs.
"""

from __future__ import annotations

import copy
import json
import os
import time
import traceback
from pathlib import Path

_DL_DIR: Path | None = None
_BUN_PATH: str | None = None
_BGUTIL_HOME: str | None = None
_NODE_PATH: str | None = None


def init(
    dl_dir: str,
    bun_path: str | None = None,
    bgutil_home: str | None = None,
    node_path: str | None = None,
) -> str:
    global _DL_DIR, _BUN_PATH, _BGUTIL_HOME, _NODE_PATH
    _DL_DIR = Path(dl_dir)
    _DL_DIR.mkdir(parents=True, exist_ok=True)
    _BUN_PATH = bun_path if bun_path and Path(bun_path).is_file() else None
    # v0.1.17 spike: bgutil PO Token provider (script mode). Paths are
    # stored unconditionally; availability is checked per download
    # because the Kotlin side extracts the bundle asynchronously.
    _BGUTIL_HOME = bgutil_home or None
    _NODE_PATH = node_path or None
    if _BUN_PATH:
        # Bun expects a writable HOME / cache dir; the app process
        # environment has neither set to an app-writable location, so
        # point both at the app's files dir (dl_dir's parent).
        files_dir = str(_DL_DIR.parent)
        os.environ.setdefault("HOME", files_dir)
        os.environ.setdefault("XDG_CACHE_HOME", files_dir)
        # The registered runtime path is the shim (libbunshim.so); it
        # spools the solver script from stdin to a file here because
        # Bun's stdin entry mode fails on Android (see the v0.1.6 note
        # in the module docstring). yt-dlp passes os.environ through
        # to the runtime process, so this reaches the shim.
        os.environ["BUN_SHIM_TMPDIR"] = files_dir
        # Bun also refuses to start when the process working directory
        # cannot be read ("error loading current directory /
        # CouldntReadCurrentDirectory", seen on device in v0.1.4: the
        # app process CWD is not app-readable, the n-challenge solve
        # died with returncode 1 and extraction ended with only image
        # formats). yt-dlp spawns the runtime inheriting this process's
        # CWD, so move it to the files dir once here.
        try:
            os.chdir(files_dir)
        except OSError:
            pass
    return json.dumps(
        {
            "ok": True,
            "data": {
                "dl_dir": str(_DL_DIR),
                "js_runtime": _js_runtime_label(),
                "ejs_package": _ejs_available(),
            },
        }
    )


def _ejs_available() -> bool:
    try:
        import yt_dlp_ejs  # noqa: F401

        return True
    except Exception:  # noqa: BLE001
        return False


def _js_runtime_label() -> str:
    return f"bun ({_BUN_PATH})" if _BUN_PATH else "none"


def _pot_available() -> bool:
    """True once the bgutil bundle has been extracted: the provider
    script and the node wrapper (which forwards to Bun) both exist."""
    if not _BGUTIL_HOME or not _NODE_PATH:
        return False
    return (
        Path(_BGUTIL_HOME, "build", "generate_once.js").is_file()
        and Path(_NODE_PATH).is_file()
    )


def _runtime_params() -> dict:
    # With a JS runtime AND the yt-dlp-ejs solver scripts, yt-dlp can solve
    # the n/signature challenges; verified 2026-11-28 (moto-egress A/B):
    # without them the single-file 360p format (id 18) never appears and
    # only split formats are offered.
    runtimes: dict = {}
    if _BUN_PATH:
        runtimes["bun"] = {"path": _BUN_PATH}
    if _pot_available():
        # The bgutil script provider looks up a runtime named "node";
        # the wrapper at that path forwards to Bun (and answers the
        # provider's node --version probe itself).
        runtimes["node"] = {"path": _NODE_PATH}
    if runtimes:
        return {"js_runtimes": runtimes}
    return {}


def _extractor_args() -> dict:
    args: dict = {"youtube": {"player_client": ["tv_samsung"]}}
    if _pot_available():
        args["youtubepot-bgutilscript"] = {"server_home": [_BGUTIL_HOME]}
    return args


class _Cancelled(Exception):
    """Raised cooperatively when the Kotlin side asks to stop a download."""


def _cancel_path(video_id: str) -> Path:
    assert _DL_DIR is not None, "dl.init() not called"
    return _DL_DIR / f"{video_id}.cancel"


def _cancel_requested(video_id: str) -> bool:
    return _cancel_path(video_id).exists()


def _log_path(video_id: str) -> Path:
    assert _DL_DIR is not None, "dl.init() not called"
    return _DL_DIR / f"{video_id}.log.txt"


def _result_path(video_id: str) -> Path:
    assert _DL_DIR is not None, "dl.init() not called"
    return _DL_DIR / f"{video_id}.result.json"


class _Logger:
    """Collects yt-dlp's own log lines so the UI can show them verbatim.

    v0.1.3: every line is also streamed to <video_id>.log.txt the moment
    it arrives, so the detail screen can show the log *while* a download
    is still in its slow start-up phase (extraction + JS challenge
    solving) instead of only after it finishes. App-side phase lines
    carry an elapsed-seconds marker so the slow parts are visible.
    """

    def __init__(self, video_id: str, started: float) -> None:
        self.lines: list[str] = []
        self._path = _log_path(video_id)
        self._started = started

    def _append(self, line: str) -> None:
        self.lines.append(line)
        try:
            with self._path.open("a", encoding="utf-8") as fh:
                fh.write(line + "\n")
        except Exception:  # noqa: BLE001 - live log is best-effort
            pass

    def app(self, msg) -> None:
        self._append(f"[app +{time.time() - self._started:.1f}s] {msg}")

    def debug(self, msg) -> None:
        self._append(str(msg))

    def info(self, msg) -> None:
        self._append(str(msg))

    def warning(self, msg) -> None:
        self._append("WARNING: " + str(msg))

    def error(self, msg) -> None:
        self._append("ERROR: " + str(msg))


def _progress_path(video_id: str) -> Path:
    assert _DL_DIR is not None, "dl.init() not called"
    return _DL_DIR / f"{video_id}.progress.json"


def _write_progress(video_id: str, payload: dict) -> None:
    try:
        _progress_path(video_id).write_text(json.dumps(payload), encoding="utf-8")
    except Exception:  # noqa: BLE001 - progress is best-effort
        pass


def _fmt_table(formats) -> str:
    lines = ["id\text\tres\tcodecs\t\tsize"]
    for f in formats or []:
        res = ""
        if f.get("height"):
            res = f"{f.get('width') or '?'}x{f['height']}"
        elif f.get("vcodec") in (None, "none"):
            res = "audio"
        size = f.get("filesize") or f.get("filesize_approx")
        lines.append(
            f"{f.get('format_id')}\t{f.get('ext')}\t{res}\t"
            f"v={f.get('vcodec')} a={f.get('acodec')}\t"
            f"{size if size else '?'}"
        )
    return "\n".join(lines)


def _single_file_candidates(formats):
    out = []
    for f in formats or []:
        if f.get("vcodec") in (None, "none"):
            continue
        if f.get("acodec") in (None, "none"):
            continue
        out.append(f)
    return out


# --- tagger-v0.1-rules, ported from the player (Tagger.kt) --------
# Yosuke's direction (2026-11-30): tagging belongs on the download
# side, where the full extraction info exists. The vocabulary and
# the title/channel scoring are the player's v0.1 rules verbatim;
# description / source_tags / categories act as weaker evidence
# that can only propose candidates title+channel missed (they
# never reach the 0.75 auto-apply threshold on their own).
_TAG_MODEL = "tagger-v0.1-rules"
_TAG_RULES: list[tuple[str, list[str]]] = [
    ("料理", ["料理", "レシピ", "ご飯", "丼", "カレー", "ラーメン", "寿司",
              "チヂミ", "ドリア", "豚汁", "ハンバーグ", "ジェノベーゼ",
              "パスタ", "中華", "シェフ", "キッチン", "食堂", "グルメ",
              "魚料理", "肉料理", "作り方", "レシピ動画"]),
    ("投資", ["投資", "株", "ETF", "半導体", "決算", "日経", "指数",
              "マーケット", "相場", "ポートフォリオ", "配当"]),
    ("経済", ["経済", "金融", "FOMC", "金利", "インフレ", "為替", "円安", "円高"]),
    ("音楽", ["音楽", "ライブ", "弾き語り", "カバー曲", "歌ってみた", "MV", "コンサート"]),
    ("ゲーム", ["ゲーム", "実況プレイ", "プレイ動画", "攻略"]),
    ("テクノロジー", ["AI", "プログラミング", "Android", "iPhone", "ガジェット", "PC", "スマホ"]),
    ("スポーツ", ["野球", "サッカー", "ゴルフ", "筋トレ", "テニス", "マラソン"]),
    ("旅行", ["旅行", "温泉", "ホテル", "絶景", "観光"]),
    ("ニュース", ["ニュース", "速報", "解説", "記者会見"]),
]
_TAG_CATEGORY_MAP = {
    "Music": "音楽",
    "Gaming": "ゲーム",
    "Sports": "スポーツ",
    "Travel & Events": "旅行",
    "News & Politics": "ニュース",
    "Science & Technology": "テクノロジー",
}


def _tag_candidates(title, channel, description, source_tags, categories):
    title = title or ""
    channel = channel or ""
    description = description or ""
    src = " ".join(source_tags or [])
    scores: dict[str, float] = {}
    for tag, keywords in _TAG_RULES:
        title_hits = sum(1 for k in keywords if k in title)
        channel_hit = any(k in channel for k in keywords)
        if title_hits or channel_hit:
            if channel_hit and title_hits:
                score = 0.95
            elif channel_hit:
                score = 0.90
            else:
                score = 0.55 + 0.15 * (title_hits - 1)
            scores[tag] = min(score, 0.95)
            continue
        weak = 0.0
        if any(k in description for k in keywords):
            weak = max(weak, 0.60)
        if any(k in src for k in keywords):
            weak = max(weak, 0.65)
        if weak:
            scores[tag] = weak
    for cat in categories or []:
        mapped = _TAG_CATEGORY_MAP.get(cat)
        if mapped and scores.get(mapped, 0.0) < 0.70:
            scores[mapped] = 0.70
    out = [{"tag": t, "score": round(s, 2)} for t, s in scores.items()]
    out.sort(key=lambda c: -c["score"])
    return out[:8]


def download(video_id: str) -> str:
    assert _DL_DIR is not None, "dl.init() not called"
    import yt_dlp

    started = time.time()
    # Fresh run: drop stale control/log/result files from a previous run.
    for p in (_cancel_path(video_id), _log_path(video_id), _result_path(video_id)):
        try:
            p.unlink()
        except FileNotFoundError:
            pass
    logger = _Logger(video_id, started)

    def finish(payload: dict) -> str:
        text = json.dumps(payload, ensure_ascii=False)
        try:
            _result_path(video_id).write_text(text, encoding="utf-8")
        except Exception:  # noqa: BLE001 - result file is best-effort
            pass
        return text

    def cancelled_result() -> str:
        # Remove the partial file: a cancelled download leaves nothing
        # behind that could be mistaken for a completed one.
        assert _DL_DIR is not None
        for part in _DL_DIR.glob(f"{video_id}.*.part"):
            try:
                part.unlink()
            except FileNotFoundError:
                pass
        logger.app("cancelled by user; partial file removed")
        base["status"] = "cancelled"
        base["elapsed_sec"] = round(time.time() - started, 2)
        base["log"] = "\n".join(logger.lines[-200:])
        _write_progress(video_id, {"status": "cancelled", "percent": 0.0})
        return finish({"ok": True, "data": base})

    url = f"https://www.youtube.com/watch?v={video_id}"
    base = {
        "video_id": video_id,
        "ytdlp_version": yt_dlp.version.__version__,
        "js_runtime": _js_runtime_label(),
        "ejs_package": _ejs_available(),
    }
    logger.app(
        f"start js_runtime={_js_runtime_label()} ejs_package={_ejs_available()} "
        f"pot_provider={'bgutil:script' if _pot_available() else 'none'}"
    )
    _write_progress(video_id, {"status": "extracting", "percent": 0.0})

    first_bytes_logged = False
    finished_format: dict = {}

    def hook(d):
        nonlocal first_bytes_logged
        if _cancel_requested(video_id):
            raise _Cancelled()
        if d.get("status") == "downloading":
            if not first_bytes_logged:
                first_bytes_logged = True
                logger.app("phase=download first bytes received")
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            done = d.get("downloaded_bytes") or 0
            _write_progress(
                video_id,
                {
                    "status": "downloading",
                    "percent": (100.0 * done / total) if total else 0.0,
                    "downloaded_bytes": done,
                    "total_bytes": total,
                    "speed": d.get("speed"),
                    "eta": d.get("eta"),
                },
            )
        elif d.get("status") == "finished":
            # The hook's info_dict is the reliable source for the
            # actually-downloaded format_id (requested_downloads
            # entries carry format_id=None; v0.1.6 logged a spurious
            # "actual format None" warning because of that).
            fid = (d.get("info_dict") or {}).get("format_id")
            if fid:
                finished_format["id"] = str(fid)
            _write_progress(video_id, {"status": "finished", "percent": 100.0})

    try:
        # --- one extraction, then download from that same info -------------
        # NOTE: extraction cannot be interrupted cooperatively (yt-dlp
        # offers no hook there), so a cancel requested during this phase
        # takes effect as soon as extraction returns.
        logger.app("phase=extract begin (format list + JS challenge solving)")
        outtmpl = str(_DL_DIR / f"{video_id}.%(ext)s")
        with yt_dlp.YoutubeDL(
            {
                "quiet": True,
                "logger": logger,
                "noplaylist": True,
                "cachedir": False,
                **_runtime_params(),
                "extractor_args": _extractor_args(),
                "outtmpl": outtmpl,
                "progress_hooks": [hook],
                "socket_timeout": 30,
                "retries": 3,
            }
        ) as ydl:
            info = ydl.extract_info(url, download=False)
            formats = info.get("formats") or []
            base["title"] = info.get("title")
            # Metadata for the v0.1.9 publish step (MediaStore columns
            # + the JSON embedded into the MP4 by the Kotlin side).
            base["uploader"] = info.get("uploader") or info.get("channel")
            base["channel_id"] = info.get("channel_id") or info.get("uploader_id")
            base["upload_date"] = info.get("upload_date")
            base["webpage_url"] = info.get("webpage_url") or url
            base["duration"] = info.get("duration")
            # v0.1.21: the v2 embed material (priority order from
            # yt-player-ux-research/ytdlp-info-fields.md). Every
            # field is optional in the info dict -- pick up only
            # what is actually there.
            desc = info.get("description") or ""
            base["description"] = desc[:2000]
            base["source_tags"] = (info.get("tags") or [])[:50]
            base["categories"] = info.get("categories") or []
            chapters = info.get("chapters") or []
            if chapters:
                base["chapters"] = [
                    {
                        "start_time": c.get("start_time"),
                        "end_time": c.get("end_time"),
                        "title": c.get("title"),
                    }
                    for c in chapters[:200]
                ]
            subs = sorted((info.get("subtitles") or {}).keys())
            if subs:
                base["subtitle_langs"] = subs
            auto_caps = sorted((info.get("automatic_captions") or {}).keys())
            if auto_caps:
                base["auto_caption_langs"] = auto_caps
            for key in ("view_count", "like_count", "comment_count"):
                if info.get(key) is not None:
                    base[key] = info.get(key)
            for key in ("track", "artist", "album"):
                if info.get(key):
                    base[key] = info.get(key)
            if info.get("heatmap"):
                base["heatmap"] = info["heatmap"]
            if info.get("thumbnail"):
                base["thumbnail"] = info["thumbnail"]
            # Tag candidates are generated ONCE, here, with the
            # full info available; the player reads them from the
            # embedded record instead of re-deriving them.
            base["tags"] = _tag_candidates(
                base.get("title"), base.get("uploader"),
                base["description"], base["source_tags"],
                base["categories"],
            )
            base["tag_model"] = _TAG_MODEL
            base["formats_table"] = _fmt_table(formats)
            base["format_count"] = len(formats)
            logger.app(
                f"phase=extract done formats={len(formats)} "
                f"title={info.get('title')!r}"
            )
            if _cancel_requested(video_id):
                return cancelled_result()

            # --- pick a single-file format at or below 360p ----------------
            singles = _single_file_candidates(formats)
            le360 = [f for f in singles if (f.get("height") or 99999) <= 360]
            if not le360:
                base["status"] = "no_single_360"
                base["single_file_count"] = len(singles)
                base["elapsed_sec"] = round(time.time() - started, 2)
                base["log"] = "\n".join(logger.lines[-200:])
                _write_progress(
                    video_id, {"status": "no_single_360", "percent": 0.0}
                )
                return finish({"ok": True, "data": base})
            chosen = max(
                le360,
                key=lambda f: (
                    f.get("height") or 0,
                    1 if f.get("ext") == "mp4" else 0,
                    f.get("tbr") or 0,
                ),
            )
            base["format_id"] = str(chosen.get("format_id"))
            base["ext"] = chosen.get("ext")
            base["height"] = chosen.get("height")
            base["width"] = chosen.get("width")
            base["vcodec"] = chosen.get("vcodec")
            base["acodec"] = chosen.get("acodec")

            # --- download that one format from the extracted info ---------
            # process_ie_result on a copy trimmed to the chosen format:
            # no second extraction, no second challenge solve. The
            # actually-downloaded format is asserted from
            # requested_downloads below (see the v0.1.4 note above for
            # why params["format"] cannot be trusted here).
            logger.app(
                f"phase=download begin format={chosen.get('format_id')} "
                f"ext={chosen.get('ext')} "
                f"{chosen.get('width')}x{chosen.get('height')}"
            )
            dl_info = copy.deepcopy(info)
            dl_info["formats"] = [chosen]
            dl_info.pop("requested_formats", None)
            dl_info.pop("requested_downloads", None)
            info2 = ydl.process_ie_result(dl_info, download=True)
        req = (info2 or {}).get("requested_downloads") or []
        actual = finished_format.get("id")
        if actual:
            base["format_id_actual"] = actual
            if actual != base["format_id"]:
                logger.app(
                    f"WARNING actual format {actual} != chosen "
                    f"{base['format_id']}"
                )
        if _cancel_requested(video_id):
            # Cancel landed after the transfer finished: honour it and
            # drop the completed file rather than reporting success.
            req0 = req[0] if req else {}
            fp = req0.get("filepath")
            if fp:
                try:
                    Path(fp).unlink()
                except FileNotFoundError:
                    pass
            return cancelled_result()
        elapsed = time.time() - started
        path = None
        if req and req[0].get("filepath"):
            path = req[0]["filepath"]
        if path is None:
            matches = sorted(_DL_DIR.glob(f"{video_id}.*"))
            matches = [m for m in matches if not m.name.endswith(".progress.json")
                       and not m.name.endswith(".part")
                       and not m.name.endswith(".log.txt")
                       and not m.name.endswith(".result.json")
                       and not m.name.endswith(".cancel")]
            if matches:
                path = str(matches[0])
        size = Path(path).stat().st_size if path and Path(path).exists() else 0
        base["status"] = "ok"
        base["path"] = path
        base["filesize"] = size
        base["elapsed_sec"] = round(elapsed, 2)
        base["avg_speed_bps"] = (size / elapsed) if elapsed > 0 else 0
        logger.app(f"phase=download done size={size}")
        base["log"] = "\n".join(logger.lines[-200:])
        _write_progress(video_id, {"status": "ok", "percent": 100.0})
        return finish({"ok": True, "data": base})
    except Exception as e:  # noqa: BLE001 - the traceback IS the result here
        if _cancel_requested(video_id):
            return cancelled_result()
        _write_progress(video_id, {"status": "failed", "percent": 0.0})
        return finish(
            {
                "ok": False,
                "error": {
                    "type": type(e).__name__,
                    "message": str(e),
                    "traceback": traceback.format_exc(),
                },
                "data": {
                    **base,
                    "status": "failed",
                    "elapsed_sec": round(time.time() - started, 2),
                    "log": "\n".join(logger.lines[-200:]),
                },
            }
        )
