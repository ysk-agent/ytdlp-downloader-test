"""yt-dlp download engine for the downloader test app.

One public entry point, download(video_id), which:
  1. fetches the format list (extract_info, download=False),
  2. picks the best single-file format (video+audio in one file) at or
     below 360p -- no ffmpeg is present, so split formats cannot merge,
  3. downloads that one format, reporting progress to a per-video JSON
     file that the Kotlin side polls,
  4. returns a JSON string describing exactly what happened, including
     the full format table, the yt-dlp log lines, and -- on failure --
     the complete traceback. Observation is the point of this app, so
     nothing is swallowed or summarised away.

If no single-file format at or below 360p exists, the result status is
"no_single_360" and the format table shows what was offered instead
(the split-only case). No PO Token provider is configured: whatever
YouTube/yt-dlp does in the stock configuration is what gets observed.
"""

from __future__ import annotations

import json
import time
import traceback
from pathlib import Path

_DL_DIR: Path | None = None


def init(dl_dir: str) -> str:
    global _DL_DIR
    _DL_DIR = Path(dl_dir)
    _DL_DIR.mkdir(parents=True, exist_ok=True)
    return json.dumps({"ok": True, "data": {"dl_dir": str(_DL_DIR)}})


class _Logger:
    """Collects yt-dlp's own log lines so the UI can show them verbatim."""

    def __init__(self) -> None:
        self.lines: list[str] = []

    def debug(self, msg) -> None:
        self.lines.append(str(msg))

    def info(self, msg) -> None:
        self.lines.append(str(msg))

    def warning(self, msg) -> None:
        self.lines.append("WARNING: " + str(msg))

    def error(self, msg) -> None:
        self.lines.append("ERROR: " + str(msg))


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


def download(video_id: str) -> str:
    assert _DL_DIR is not None, "dl.init() not called"
    import yt_dlp

    logger = _Logger()
    url = f"https://www.youtube.com/watch?v={video_id}"
    started = time.time()
    base = {
        "video_id": video_id,
        "ytdlp_version": yt_dlp.version.__version__,
    }
    _write_progress(video_id, {"status": "extracting", "percent": 0.0})
    try:
        # --- 1. format list -------------------------------------------------
        with yt_dlp.YoutubeDL(
            {"quiet": True, "logger": logger, "noplaylist": True, "cachedir": False}
        ) as ydl:
            info = ydl.extract_info(url, download=False)
        formats = info.get("formats") or []
        base["title"] = info.get("title")
        base["formats_table"] = _fmt_table(formats)
        base["format_count"] = len(formats)

        # --- 2. pick a single-file format at or below 360p ------------------
        singles = _single_file_candidates(formats)
        le360 = [f for f in singles if (f.get("height") or 99999) <= 360]
        if not le360:
            base["status"] = "no_single_360"
            base["single_file_count"] = len(singles)
            base["elapsed_sec"] = round(time.time() - started, 2)
            base["log"] = "\n".join(logger.lines[-200:])
            _write_progress(video_id, {"status": "no_single_360", "percent": 0.0})
            return json.dumps({"ok": True, "data": base}, ensure_ascii=False)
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

        # --- 3. download that one format ------------------------------------
        def hook(d):
            if d.get("status") == "downloading":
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
                _write_progress(video_id, {"status": "finished", "percent": 100.0})

        outtmpl = str(_DL_DIR / f"{video_id}.%(ext)s")
        with yt_dlp.YoutubeDL(
            {
                "quiet": True,
                "logger": logger,
                "noplaylist": True,
                "cachedir": False,
                "format": str(chosen.get("format_id")),
                "outtmpl": outtmpl,
                "progress_hooks": [hook],
                "socket_timeout": 30,
                "retries": 3,
            }
        ) as ydl:
            info2 = ydl.extract_info(url, download=True)
        elapsed = time.time() - started
        path = None
        req = (info2 or {}).get("requested_downloads") or []
        if req and req[0].get("filepath"):
            path = req[0]["filepath"]
        if path is None:
            matches = sorted(_DL_DIR.glob(f"{video_id}.*"))
            matches = [m for m in matches if not m.name.endswith(".progress.json")
                       and not m.name.endswith(".part")]
            if matches:
                path = str(matches[0])
        size = Path(path).stat().st_size if path and Path(path).exists() else 0
        base["status"] = "ok"
        base["path"] = path
        base["filesize"] = size
        base["elapsed_sec"] = round(elapsed, 2)
        base["avg_speed_bps"] = (size / elapsed) if elapsed > 0 else 0
        base["log"] = "\n".join(logger.lines[-200:])
        _write_progress(video_id, {"status": "ok", "percent": 100.0})
        return json.dumps({"ok": True, "data": base}, ensure_ascii=False)
    except Exception as e:  # noqa: BLE001 - the traceback IS the result here
        _write_progress(video_id, {"status": "failed", "percent": 0.0})
        return json.dumps(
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
            },
            ensure_ascii=False,
        )
