#!/usr/bin/env python3
"""
NoxMedia desktop sidecar.

Runs the shared Python bridge (app/src/main/python/tg_bridge.py) as a
standalone process on Windows, macOS and Linux, where Chaquopy is not
available. The desktop app talks to this process over stdin/stdout using
one JSON object per line:

    {"id": 1, "method": "ping", "params": {}}
    {"id": 1, "result": {"ok": true, ...}}

Logs go to stderr so stdout stays a clean RPC channel. The bridge is
imported lazily: ping always answers, even when Pyrogram is not installed
yet, and reports the import error so the UI can show what to install.

Usage:
    python3 nox_sidecar.py --bridge-dir /path/to/app/src/main/python
"""

import argparse
import json
import platform
import sys
import traceback

_bridge = None
_bridge_error = None
_bridge_dir = ""


def _log(message):
    print(f"[nox-sidecar] {message}", file=sys.stderr, flush=True)


def _load_bridge():
    """Import tg_bridge once; remember the failure instead of crashing."""
    global _bridge, _bridge_error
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
    return {"json": bridge.parse_media(params.get("filename") or "",
                                       params.get("caption") or "")}


METHODS = {
    "ping": method_ping,
    "configure": method_configure,
    "parse_media": method_parse_media,
}


def main():
    global _bridge_dir
    parser = argparse.ArgumentParser(description="NoxMedia desktop sidecar")
    parser.add_argument("--bridge-dir", default="",
                        help="Directory containing tg_bridge.py")
    args = parser.parse_args()
    _bridge_dir = args.bridge_dir

    _log(f"starting (python {platform.python_version()}, bridge dir: "
         f"{_bridge_dir or 'not set'})")

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        request_id = None
        try:
            request = json.loads(line)
            request_id = request.get("id")
            method = request.get("method") or ""
            params = request.get("params") or {}
            if method == "shutdown":
                print(json.dumps({"id": request_id,
                                  "result": {"ok": True}}), flush=True)
                _log("shutdown requested")
                return 0
            handler = METHODS.get(method)
            if handler is None:
                raise ValueError(f"unknown method: {method}")
            result = handler(params)
            print(json.dumps({"id": request_id, "result": result}),
                  flush=True)
        except Exception as exc:
            traceback.print_exc(file=sys.stderr)
            print(json.dumps({
                "id": request_id,
                "error": f"{type(exc).__name__}: {exc}",
            }), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
