#!/usr/bin/env python3
"""
NoxMedia desktop sidecar.

Runs the shared Python bridge (app/src/main/python/tg_bridge.py, bundled
into the desktop app as /bridge resources and extracted next to this
script) as a standalone process on Windows, macOS and Linux, where
Chaquopy is not available. The desktop app talks to this process over
stdin/stdout using one JSON object per line:

    {"id": 1, "method": "ping", "params": {}}
    {"id": 1, "result": {"ok": true, ...}}
    {"id": 2, "error": "RuntimeError: ..."}

Each request runs on its own thread so a long stream read never blocks
login, scan or ping requests; stdout writes are serialized with a lock.
Logs go to stderr so stdout stays a clean RPC channel. The bridge is
imported lazily: ping always answers, even when Pyrogram is not installed
yet, and reports the import error so the UI can show what to install.

Bridge methods return JSON strings on Android; here they are parsed back
into objects so the desktop side gets structured results. The exception
is read_stream_chunk, whose raw bytes are returned base64-encoded, and
create_stream, which returns a plain stream id string in the bridge.

Usage:
    python3 nox_sidecar.py --bridge-dir /path/to/bridge
"""

import argparse
import base64
import json
import platform
import sys
import threading
import traceback

_bridge = None
_bridge_error = None
_bridge_dir = ""
_bridge_lock = threading.Lock()
_stdout_lock = threading.Lock()


def _log(message):
    print(f"[nox-sidecar] {message}", file=sys.stderr, flush=True)


def _load_bridge():
    """Import tg_bridge once; remember the failure instead of crashing."""
    global _bridge, _bridge_error
    if _bridge is not None or _bridge_error is not None:
        return _bridge
    with _bridge_lock:
        if _bridge is not None or _bridge_error is not None:
            return _bridge
        try:
            if _bridge_dir and _bridge_dir not in sys.path:
                sys.path.insert(0, _bridge_dir)
            import tg_bridge

            _bridge = tg_bridge
            _log("tg_bridge imported")
        except Exception as exc:  # Pyrogram missing, wrong Python, etc.
            _bridge_error = f"{type(exc).__name__}: {exc}"
            _log(f"tg_bridge import failed: {_bridge_error}")
    return _bridge


def _require_bridge():
    bridge = _load_bridge()
    if bridge is None:
        raise RuntimeError(
            "Python bridge unavailable: "
            + (_bridge_error or "unknown import error")
            + " (install dependencies with: pip install pyrogram tgcrypto)"
        )
    return bridge


def _parse_bridge_json(raw):
    """Bridge calls return JSON strings; hand back the parsed object."""
    if isinstance(raw, str):
        try:
            return json.loads(raw)
        except (ValueError, TypeError):
            return {"value": raw}
    return raw


def _s(params, *names, default=""):
    for name in names:
        value = params.get(name)
        if value is not None:
            return str(value)
    return default


def _i(params, *names, default=0):
    for name in names:
        value = params.get(name)
        if value is not None and value != "":
            return int(value)
    return default


def _b(params, *names, default=False):
    for name in names:
        value = params.get(name)
        if value is not None:
            return bool(value)
    return default


def _auth_args(params):
    return (
        _i(params, "apiId", "api_id"),
        _s(params, "apiHash", "api_hash"),
        _s(params, "session", "sessionString", "session_str"),
    )


def method_ping(_params):
    bridge = _load_bridge()
    return {
        "ok": True,
        "python": platform.python_version(),
        "platform": platform.system(),
        "bridgeLoaded": bridge is not None,
        "bridgeError": _bridge_error,
        "bridgeDir": _bridge_dir,
    }


def method_configure(params):
    bridge = _require_bridge()
    log_file = params.get("logFile") or ""
    if log_file:
        bridge.configure_stream_logger(log_file)
    bridge.configure_cache(
        params.get("cacheDir") or "",
        int(params.get("maxDiskMb") or 1024),
        int(params.get("bufferMb") or 64),
        int(params.get("sessionCount") or 6),
    )
    return {"ok": True}


def method_parse_media(params):
    bridge = _require_bridge()
    raw = bridge.parse_media(params.get("filename") or "",
                             params.get("caption") or "")
    return {"json": raw, "parsed": _parse_bridge_json(raw)}


def method_send_code(params):
    bridge = _require_bridge()
    return _parse_bridge_json(bridge.send_code(
        _i(params, "apiId", "api_id"),
        _s(params, "apiHash", "api_hash"),
        _s(params, "phone", "phoneNumber", "phone_number"),
    ))


def method_resend_code(_params):
    bridge = _require_bridge()
    return _parse_bridge_json(bridge.resend_code())


def method_verify_code(params):
    bridge = _require_bridge()
    return _parse_bridge_json(bridge.verify_code(
        _s(params, "code"),
        _s(params, "avatarPath", "targetAvatarPath", "target_avatar_path"),
    ))


def method_check_password(params):
    bridge = _require_bridge()
    return _parse_bridge_json(bridge.check_password(
        _s(params, "password"),
        _s(params, "avatarPath", "targetAvatarPath", "target_avatar_path"),
    ))


def method_fetch_user_profile(params):
    bridge = _require_bridge()
    api_id, api_hash, session = _auth_args(params)
    return _parse_bridge_json(bridge.fetch_user_profile(
        api_id, api_hash, session,
        _s(params, "avatarPath", "targetAvatarPath", "target_avatar_path"),
    ))


def method_resolve_channel(params):
    bridge = _require_bridge()
    api_id, api_hash, session = _auth_args(params)
    return _parse_bridge_json(bridge.resolve_channel(
        api_id, api_hash, session,
        _s(params, "identifier"),
        _s(params, "avatarPath", "targetAvatarPath", "target_avatar_path"),
    ))


def method_scan_channel_batch(params):
    bridge = _require_bridge()
    api_id, api_hash, session = _auth_args(params)
    return _parse_bridge_json(bridge.scan_channel_batch(
        api_id, api_hash, session,
        _i(params, "channelId", "channel_id"),
        _i(params, "offsetId", "offset_id"),
        _i(params, "limit", default=100),
        _b(params, "isAnime", "is_anime"),
        _i(params, "minId", "min_id"),
    ))


def method_create_stream(params):
    bridge = _require_bridge()
    api_id, api_hash, session = _auth_args(params)
    parts_json = params.get("partsJson", params.get("parts_json", "[]"))
    if not isinstance(parts_json, str):
        parts_json = json.dumps(parts_json)
    raw = bridge.create_stream(
        api_id, api_hash, session,
        _i(params, "chatId", "chat_id", "channelId", "channel_id"),
        parts_json,
        _i(params, "start", "startByte", "start_byte"),
        _i(params, "end", "endByte", "end_byte"),
        _b(params, "isProbe", "is_probe"),
        _s(params, "clientKey", "client_key"),
    )
    # The bridge returns a plain stream id string ("" on failure), not JSON.
    parsed = _parse_bridge_json(raw)
    if isinstance(parsed, dict) and parsed.get("streamId"):
        return parsed
    stream_id = raw if isinstance(raw, str) else ""
    if not stream_id:
        raise RuntimeError("create_stream failed (empty stream id)")
    return {"streamId": stream_id}


def method_read_stream_chunk(params):
    bridge = _require_bridge()
    data = bridge.read_stream_chunk(
        _s(params, "streamId", "stream_id"),
        _i(params, "maxBytes", "max_bytes", default=2097152),
    ) or b""
    return {
        "dataBase64": base64.b64encode(data).decode("ascii"),
        "bytes": len(data),
    }


def method_close_stream(params):
    bridge = _require_bridge()
    bridge.close_stream(
        _s(params, "streamId", "stream_id"),
        _b(params, "isSeek", "is_seek"),
    )
    return {"ok": True}


def method_upload_backup(params):
    bridge = _require_bridge()
    api_id, api_hash, session = _auth_args(params)
    return _parse_bridge_json(bridge.upload_backup_file(
        api_id, api_hash, session,
        _s(params, "filePath", "file_path"),
        _s(params, "caption", default="#NoxMediaBackup"),
        _s(params, "destination", default="me") or "me",
    ))


def method_fetch_backup(params):
    bridge = _require_bridge()
    api_id, api_hash, session = _auth_args(params)
    return _parse_bridge_json(bridge.fetch_latest_backup_file(
        api_id, api_hash, session,
        _s(params, "filePath", "file_path"),
        _s(params, "source", default="me") or "me",
        _i(params, "minTimestamp", "min_timestamp"),
    ))


METHODS = {
    "ping": method_ping,
    "configure": method_configure,
    "parse_media": method_parse_media,
    "send_code": method_send_code,
    "resend_code": method_resend_code,
    "verify_code": method_verify_code,
    "check_password": method_check_password,
    "fetch_user_profile": method_fetch_user_profile,
    "resolve_channel": method_resolve_channel,
    "scan_channel_batch": method_scan_channel_batch,
    "create_stream": method_create_stream,
    "read_stream_chunk": method_read_stream_chunk,
    "close_stream": method_close_stream,
    "upload_backup": method_upload_backup,
    "fetch_backup": method_fetch_backup,
}


def _send(payload):
    line = json.dumps(payload)
    with _stdout_lock:
        print(line, flush=True)


def _handle(request, shutdown_event):
    request_id = request.get("id")
    try:
        method = request.get("method") or ""
        params = request.get("params") or {}
        if method == "shutdown":
            _send({"id": request_id, "result": {"ok": True}})
            _log("shutdown requested")
            shutdown_event.set()
            return
        handler = METHODS.get(method)
        if handler is None:
            raise ValueError(f"unknown method: {method}")
        _send({"id": request_id, "result": handler(params)})
    except Exception as exc:
        traceback.print_exc(file=sys.stderr)
        _send({"id": request_id, "error": f"{type(exc).__name__}: {exc}"})


_active_threads = set()


def _run_tracked(request, shutdown_event):
    try:
        _handle(request, shutdown_event)
    finally:
        _active_threads.discard(threading.current_thread())


def main():
    global _bridge_dir
    parser = argparse.ArgumentParser(description="NoxMedia desktop sidecar")
    parser.add_argument("--bridge-dir", default="",
                        help="Directory containing tg_bridge.py")
    args = parser.parse_args()
    _bridge_dir = args.bridge_dir

    _log(f"starting (python {platform.python_version()}, bridge dir: "
         f"{_bridge_dir or 'not set'})")

    shutdown_event = threading.Event()
    for line in sys.stdin:
        if shutdown_event.is_set():
            break
        line = line.strip()
        if not line:
            continue
        try:
            request = json.loads(line)
        except Exception as exc:
            _send({"id": None, "error": f"{type(exc).__name__}: {exc}"})
            continue
        if (request.get("method") or "") == "shutdown":
            # Let earlier requests (e.g. the startup ping, which may be
            # importing the bridge) answer before exiting, but do not
            # wait forever on a long stream read.
            for pending in list(_active_threads):
                pending.join(timeout=15)
            _handle(request, shutdown_event)
            break
        thread = threading.Thread(
            target=_run_tracked, args=(request, shutdown_event), daemon=True)
        _active_threads.add(thread)
        thread.start()
    return 0


if __name__ == "__main__":
    sys.exit(main())
