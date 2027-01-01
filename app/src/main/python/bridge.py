"""Synchronous JSON bridge between Kotlin (via Chaquopy) and the
yt_channel client, trimmed from yt-client's bridge to the feed route only.

Every public function takes plain arguments and returns a JSON string:
  success: {"ok": true, "data": ...}
  failure: {"ok": false, "error": {"type": "<ErrorClass>", "message": "..."}}
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import asdict, is_dataclass
from datetime import datetime
from pathlib import Path

_FILES_DIR: Path | None = None


def init(files_dir: str) -> str:
    global _FILES_DIR
    _FILES_DIR = Path(files_dir)
    _FILES_DIR.mkdir(parents=True, exist_ok=True)
    return json.dumps({"ok": True, "data": {"files_dir": str(_FILES_DIR)}})


def _state(name: str) -> Path:
    assert _FILES_DIR is not None, "bridge.init() not called"
    return _FILES_DIR / f"{name}.bootstrap.json"


def _encode(obj):
    if is_dataclass(obj):
        return {k: _encode(v) for k, v in asdict(obj).items()}
    if isinstance(obj, datetime):
        return obj.isoformat()
    if isinstance(obj, dict):
        return {k: _encode(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [_encode(v) for v in obj]
    return obj


def _ok(data) -> str:
    return json.dumps({"ok": True, "data": _encode(data)}, ensure_ascii=False)


def _err(e: Exception) -> str:
    return json.dumps(
        {"ok": False, "error": {"type": type(e).__name__, "message": str(e)}},
        ensure_ascii=False,
    )


# No bridge call may occupy the bridge thread forever (same guard as
# yt-client): the whole coroutine gets a total budget.
_RUN_TIMEOUT_SECONDS = 90


def _run(coro_fn) -> str:
    try:
        return _ok(asyncio.run(asyncio.wait_for(coro_fn(), _RUN_TIMEOUT_SECONDS)))
    except Exception as e:  # noqa: BLE001 - mapped to JSON for Kotlin
        return _err(e)


def feeds(channel_ids_json: str, concurrency: int = 32) -> str:
    """Parallel feed batch. Returns a flat item list sorted newest first,
    each item carrying its channel name, plus per-channel error types.
    The concurrency is the UI's feed-parallel knob (v0.1.22). Channels
    whose RSS fetch fails are re-listed via the InnerTube browse
    fallback (v0.1.24) inside the 90 s budget; fallback items carry
    approximate published dates parsed from relative text. Once the
    RSS gate is established for the batch, later channels try RSS
    once only (v0.1.25 circuit breaker -- the retry backoff, not
    the fallback parallelism, sets the refresh time under a gate)."""

    async def go():
        from yt_channel import YoutubeChannelClient

        ids = json.loads(channel_ids_json)
        async with YoutubeChannelClient(
            hl="ja", gl="JP", state_file=_state("yt_channel")
        ) as c:
            feed_map, errors = await c.feeds(
                ids, concurrency=max(1, int(concurrency))
            )
            items = []
            for cid, feed in feed_map.items():
                for item in feed.items:
                    # Shorts exclusion: the Atom feed marks Shorts via
                    # their /shorts/<id> alternate link (FeedItem.is_shorts).
                    if item.is_shorts:
                        continue
                    d = _encode(item)
                    d["channel_id"] = cid
                    d["channel_name"] = feed.channel_name
                    items.append(d)
            items.sort(key=lambda d: d.get("published_at") or "", reverse=True)
            return {
                "items": items,
                "errors": {cid: type(e).__name__ for cid, e in errors.items()},
            }

    return _run(go)
