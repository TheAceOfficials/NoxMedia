import asyncio
import json
import math
import os
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
import uuid
import traceback
import re
from datetime import datetime
from collections import OrderedDict, deque
from typing import List, Dict, Any, Optional, Tuple
from pyrogram import Client, errors, raw
import pyrogram.errors.rpc_error
from pyrogram.file_id import FileId, FileType
from pyrogram.session import Session, Auth
import media_parser

# Prevent Pyrogram from writing to read-only Android filesystem on unknown Telegram RPC errors
def _safe_rpc_error_init(self, value=None, rpc_name=None, is_unknown=False, is_signed=False):
    super(pyrogram.errors.rpc_error.RPCError, self).__init__("Telegram says: [{}{} {}] - {} {}".format(
        "-" if is_signed else "",
        self.CODE,
        self.ID or self.NAME,
        self.MESSAGE.format(value=value),
        f'(caused by "{rpc_name}")' if rpc_name else ""
    ))
    try:
        self.value = int(value)
    except (ValueError, TypeError):
        self.value = value
    if is_unknown:
        print(f"[Pyrogram RPC] Unknown Telegram error: {value} (caused by {rpc_name})", flush=True)

pyrogram.errors.rpc_error.RPCError.__init__ = _safe_rpc_error_init

# Monkey-patch pyrogram.session.Session.send to guarantee:
# 1. Clean RPC cancellation: self.results.pop(msg_id, None) in a finally block ensures cancelled requests (e.g. on seek)
#    never leave orphaned 1MB chunk buffers in memory, preventing Large Object Space GC pauses on entry-level Android devices.
# 2. Resilient pop: using .pop(msg_id, None) instead of .pop(msg_id) completely eliminates KeyError crashes when sessions reset.
import pyrogram.session.session as _pss

async def _safe_session_send(self, data, wait_response=True, timeout=Session.WAIT_TIMEOUT):
    message = self.msg_factory(data)
    msg_id = message.msg_id

    if wait_response:
        self.results[msg_id] = _pss.Result()

    _pss.log.debug("Sent: %s", message)

    payload = await self.loop.run_in_executor(
        _pss.pyrogram.crypto_executor,
        _pss.mtproto.pack,
        message,
        self.salt,
        self.session_id,
        self.auth_key,
        self.auth_key_id
    )

    try:
        await self.connection.send(payload)
    except OSError as e:
        self.results.pop(msg_id, None)
        raise e

    if wait_response:
        try:
            try:
                await _pss.asyncio.wait_for(self.results[msg_id].event.wait(), timeout)
            except _pss.asyncio.TimeoutError:
                pass

            res_obj = self.results.pop(msg_id, None)
            result = res_obj.value if res_obj is not None else None

            if result is None:
                raise TimeoutError("Request timed out")

            if isinstance(result, _pss.raw.types.RpcError):
                if isinstance(data, (_pss.raw.functions.InvokeWithoutUpdates, _pss.raw.functions.InvokeWithTakeout)):
                    data = data.query

                _pss.RPCError.raise_it(result, type(data))

            if isinstance(result, _pss.raw.types.BadMsgNotification):
                _pss.log.warning("%s: %s", _pss.BadMsgNotification.__name__, _pss.BadMsgNotification(result.error_code))

            if isinstance(result, _pss.raw.types.BadServerSalt):
                self.salt = result.new_server_salt
                return await self.send(data, wait_response, timeout)

            return result
        finally:
            self.results.pop(msg_id, None)

Session.send = _safe_session_send

def _auth_log(msg: str, level: str = "I"):
    # Diagnostic trail for the login flow. Never pass credentials, the
    # phone number, codes or passwords here — stage names and exception
    # types only, so a user can safely share the log file.
    try:
        _log_stream(f"[Auth] {msg}", level)
    except Exception:
        print(f"[{level}/tg_bridge] [Auth] {msg}", flush=True)

def _normalize_phone(raw: str) -> str:
    # Accept the formats people actually type: spaces, dashes, brackets,
    # dots and the 00 international prefix. Returns "" when the result
    # is not a plausible international number.
    cleaned = re.sub(r"[\s\-().]", "", (raw or "").strip())
    if cleaned.startswith("00"):
        cleaned = "+" + cleaned[2:]
    if not re.fullmatch(r"\+\d{7,15}", cleaned):
        return ""
    return cleaned

# Telegram production DCs (Pyrogram's DataCenter.PROD). A fresh Pyrogram
# session always starts on DC2 (149.154.167.51): load_session() hardcodes
# dc_id(2). On 30 Dec 2026 a user could not log in at all because his
# ISP/network could not reach DC2, while DC5 (91.108.56.130, the home DC
# for +91 numbers) worked fine in another app. Pyrogram has no DC
# fallback: Connection.connect() retries the same DC 3 times and then
# raises a bare ConnectionError with an empty message, which reached the
# UI as a blank toast. The auth flow below therefore tries DCs in order
# until one connects. This is login-only; the streaming per-DC session
# pool is untouched.
_AUTH_DC_IPS = {
    1: "149.154.175.53",
    2: "149.154.167.51",
    3: "149.154.175.100",
    4: "149.154.167.91",
    5: "91.108.56.130",
}
# Country prefixes whose accounts normally live on DC5 (Singapore).
_DC5_PREFIXES = ("+91", "+92", "+880", "+94", "+977", "+65", "+60", "+62", "+63", "+66", "+84", "+61", "+64", "+81", "+82", "+86", "+852", "+886")
_last_good_auth_dc = 0

def _auth_dc_order(phone: str, preferred_dc: int = 0):
    order = []
    candidates = [preferred_dc, _last_good_auth_dc]
    if phone.startswith(_DC5_PREFIXES):
        candidates.append(5)
    candidates += [2, 5, 4, 1, 3]
    for dc in candidates:
        if dc in _AUTH_DC_IPS and dc not in order:
            order.append(dc)
    return order

async def _connect_auth_client_on_dc(dc_id: int):
    # Force a fresh in-memory session onto a specific DC. Pyrogram would
    # otherwise pick DC2 in load_session(); pre-seeding storage with an
    # auth key created on the target DC makes connect() use that DC.
    # user_id/is_bot are seeded non-None so load_session() does not treat
    # the session as empty and reset it back to DC2.
    client = Client(
        ":memory:",
        api_id=_auth_state["api_id"],
        api_hash=_auth_state["api_hash"],
        in_memory=True
    )
    await client.storage.open()
    await client.storage.api_id(_auth_state["api_id"])
    await client.storage.dc_id(dc_id)
    await client.storage.date(0)
    await client.storage.test_mode(False)
    await client.storage.auth_key(await Auth(client, dc_id, False).create())
    await client.storage.user_id(0)
    await client.storage.is_bot(False)
    await client.connect()
    return client

def _format_auth_error(e: Exception) -> str:
    # This must NEVER return an empty string. A blank error reached the
    # UI as an icon-only toast for a user whose login failed before the
    # OTP page (30 Dec 2026): several exceptions on this path — notably
    # asyncio/concurrent TimeoutError — stringify to "". Every branch
    # below ends in a non-empty, human-readable message that still names
    # the exception type so a screenshot alone is diagnosable.
    msg = str(e).strip()
    name = type(e).__name__
    if "SEND_CODE_UNAVAILABLE" in msg:
        return "Telegram could not deliver a code right now (SEND_CODE_UNAVAILABLE). Check the official Telegram app service chat, wait a few minutes, then try once more."
    if "PHONE_NUMBER_FLOOD" in msg:
        return "Too many code requests for this number (PHONE_NUMBER_FLOOD). Telegram has temporarily blocked new codes — wait several hours before trying again."
    if "API_ID_INVALID" in msg or "API_ID_PUBLISHED_FLOOD" in msg:
        return "Telegram rejected the API ID / API hash (API_ID_INVALID). Re-copy both from my.telegram.org exactly, with no extra spaces."
    if "PHONE_CODE_EXPIRED" in msg:
        return "Verification code expired. Please request a new code."
    if "PHONE_CODE_INVALID" in msg:
        return "Invalid confirmation code. Please check and re-enter."
    if "PHONE_NUMBER_INVALID" in msg:
        return "Invalid phone number. Include country code (e.g. +91...)."
    if "PHONE_NUMBER_BANNED" in msg:
        return "This phone number is banned from Telegram."
    if "PHONE_NUMBER_APP_SIGNUP_FORBIDDEN" in msg:
        return "Telegram requires you to register on the official Telegram app first."
    if "AUTH_KEY_UNREGISTERED" in msg or "SESSION_REVOKED" in msg:
        return "Session expired. Please request a new code."
    if "FLOOD_WAIT" in msg or name == "FloodWait":
        # e.value holds the real wait; regex on the message picks up the 420 error code
        sec = getattr(e, "value", None)
        return f"Too many attempts. Please wait {sec if isinstance(sec, int) and sec > 0 else 'some'} seconds before trying again. Repeated requests make the wait longer."
    if isinstance(e, TimeoutError) or name in ("TimeoutError", "CancelledError"):
        return f"Timed out talking to Telegram ({name}). Check your connection, disable VPN/private DNS if used, and try once more. If it keeps failing, share the app log."
    if isinstance(e, OSError):
        detail = msg or getattr(e, "strerror", "") or "connection failed"
        errno = getattr(e, "errno", None)
        suffix = f", errno {errno}" if errno else ""
        return f"Network error reaching Telegram ({name}{suffix}): {detail}"
    # Strip raw MTProto noise: 'Telegram says: [400 Bad Request] - [400 ...]'
    clean = re.sub(r'Telegram says: \[\d+ [^\]]+\] - \[\d+ ([^\]]+)\]', r'\1', msg)
    clean = re.sub(r'\(caused by "[^"]+"\)', '', clean).strip()
    if clean:
        return f"{clean} ({name})" if name not in clean else clean
    return f"Login failed with an unexpected error ({name}). Please share the app log so this can be diagnosed."

# Global persistent client instances
_auth_client = None
_stream_client = None
_auth_state = {
    "api_id": 0,
    "api_hash": "",
    "phone": "",
    "phone_code_hash": ""
}

# Active streaming sessions and cache
_active_streams: Dict[str, Any] = {}
# Bounded LRU: library scans insert thousands of entries and each resolve adds
# peer-alias keys; unbounded growth + stale file_references were the cost.
_FILE_ID_CACHE_MAX_ENTRIES = 1024
_file_id_cache: OrderedDict[Tuple[int, int], FileId] = OrderedDict()

def _file_id_cache_get(key: Tuple[int, int]) -> Optional[FileId]:
    obj = _file_id_cache.get(key)
    if obj is not None:
        _file_id_cache.move_to_end(key)
    return obj

def _file_id_cache_put(key: Tuple[int, int], obj: FileId):
    _file_id_cache[key] = obj
    _file_id_cache.move_to_end(key)
    while len(_file_id_cache) > _FILE_ID_CACHE_MAX_ENTRIES:
        _file_id_cache.popitem(last=False)

def _file_id_cache_pop_message(msg_id: int):
    # Drop every peer-alias key for this message so a stale file_reference
    # cannot come back via a different peer form. Same msg_id in another
    # channel is only a cache miss, never a correctness issue.
    for k in [k for k in _file_id_cache if k[1] == msg_id]:
        _file_id_cache.pop(k, None)
_media_sessions: Dict[Tuple[int, int], Session] = {}
_dc_auth_keys: Dict[int, bytes] = {}
_media_session_lock = asyncio.Lock()

# System architecture detection (32-bit vs 64-bit)
IS_32BIT: bool = (sys.maxsize <= 2**31 - 1)

# Multi-Session MTProto Connection Pool: N distinct TCP sockets per DC.
# Measured 27 Dec 2026 on a low-end device: each session sustains only
# ~0.49 MiB/s, so the old 3 sessions capped throughput at ~12 Mbps —
# below a 15.41 Mbps file's bitrate, draining the player buffer. The
# session count is user-configurable (default 6, range 3-8); sessions
# are created lazily on first use per index, so raising the count does
# not slow startup. The pool holds one extra token beyond the worker
# count so a hedged head-chunk fetch (Phase 2) never waits for a slot
# while all workers are busy.
_STREAM_SESSION_COUNT_DEFAULT = 6
_STREAM_SESSION_COUNT_MIN = 3
_STREAM_SESSION_COUNT_MAX = 8
_stream_session_count: int = _STREAM_SESSION_COUNT_DEFAULT
# Abandoned-stream kill, deliberately separate from pause protection:
# a stream that delivered almost nothing, filled its buffer window and
# then stopped being read is an orphan left behind by a sequential
# range player, not a paused movie. Measured 27 Dec 2026: range-0
# streams delivered 1 MiB and sat queue-full prefetching against the
# pool while real playback starved. A genuinely paused playback
# stream (more delivered) keeps the 10-minute protection below.
_ABANDONED_MAX_DELIVERED_BYTES = 2 * 1024 * 1024
_ABANDONED_IDLE_SEC = 5.0
_ABANDONED_MIN_AGE_SEC = 8.0
_dc_session_pools: Dict[int, asyncio.Queue] = {}
_dc_pool_token_counts: Dict[int, int] = {}
_dc_pool_next_idx: Dict[int, int] = {}
_pool_init_lock = asyncio.Lock()

def _desired_pool_tokens() -> int:
    # Workers + 1 dedicated hedge slot.
    return _stream_session_count + 1

async def _get_dc_pool(dc_id: int) -> asyncio.Queue:
    async with _pool_init_lock:
        q = _dc_session_pools.get(dc_id)
        if q is None:
            q = asyncio.Queue()
            _dc_session_pools[dc_id] = q
            _dc_pool_token_counts[dc_id] = 0
            _dc_pool_next_idx[dc_id] = 0
        # Grow lazily if the configured session count was raised. Fresh
        # indexes are used so a token can never duplicate an in-flight one.
        while _dc_pool_token_counts[dc_id] < _desired_pool_tokens():
            q.put_nowait(_dc_pool_next_idx[dc_id])
            _dc_pool_next_idx[dc_id] += 1
            _dc_pool_token_counts[dc_id] += 1
    return q

def _pool_release(dc_id: int, pool: asyncio.Queue, session_idx: int):
    # Shrink lazily: if the configured count was lowered, excess tokens
    # are dropped as they return instead of going back into the pool.
    if _dc_pool_token_counts.get(dc_id, 0) > _desired_pool_tokens():
        _dc_pool_token_counts[dc_id] -= 1
        return
    pool.put_nowait(session_idx)

# NOTE: per-DC concurrency is capped by the session pool tokens above
# (session count + 1 hedge slot concurrent GetFile per DC).

# Global fetch budget across all streams and DCs. Pool tokens cap each
# DC, but several pipelines (or files on different DCs) could still run
# far more concurrent GetFile calls than the configured session count.
# Measured 27 Dec 2026: orphan pipelines duplicated 40 of 173 chunk
# fetches. Every network fetch now takes a global slot first
# (sessions + 1, so the hedge slot is included), then a pool token.
_global_fetch_inflight: int = 0
_global_fetch_waiters: deque = deque()

async def _acquire_global_fetch_budget():
    global _global_fetch_inflight
    if _global_fetch_inflight < _desired_pool_tokens() and not _global_fetch_waiters:
        _global_fetch_inflight += 1
        return
    loop = asyncio.get_running_loop()
    fut = loop.create_future()
    _global_fetch_waiters.append(fut)
    t_wait = time.time()
    try:
        await fut
    except asyncio.CancelledError:
        try:
            _global_fetch_waiters.remove(fut)
        except ValueError:
            pass
        if fut.done() and not fut.cancelled():
            # Slot was transferred to us but we were cancelled before
            # resuming: hand it on instead of leaking it.
            _release_global_fetch_budget()
        raise
    wait_ms = int((time.time() - t_wait) * 1000)
    if wait_ms > 2000:
        _log_stream(f"GLOBAL BUDGET WAIT: waited {wait_ms}ms for a fetch slot (inflight={_global_fetch_inflight}/{_desired_pool_tokens()})", "W")

def _release_global_fetch_budget():
    global _global_fetch_inflight
    while _global_fetch_waiters:
        fut = _global_fetch_waiters.popleft()
        if not fut.done():
            # Transfer the slot directly; inflight count is unchanged.
            fut.set_result(None)
            return
    _global_fetch_inflight = max(0, _global_fetch_inflight - 1)
_channel_peer_lock = asyncio.Lock()
_resolved_channels: Dict[int, int] = {}
_file_id_lock = asyncio.Lock()
_pending_file_resolutions: Dict[Tuple[int, int], asyncio.Task] = {}

# High-Performance In-Memory LRU Chunk Cache
# 48 chunks x 1MB = ~48 MB RAM on 64-bit; 6 chunks x 1MB = ~6 MB RAM on 32-bit to eliminate Large Object Space (LOS) GC pauses
_CHUNK_CACHE_MAX_ENTRIES = 6 if IS_32BIT else 48
_chunk_cache: OrderedDict[Tuple[int, int, int], bytes] = OrderedDict()
_fetch_dedup_lock = asyncio.Lock()
# key -> [task, waiter_count]. Waiter-refcounted so one stream closing/seeking
# cannot cancel a chunk fetch another stream is still waiting on.
_pending_fetches: Dict[Tuple[int, int, int], list] = {}

# Persistent On-Disk Chunk Cache & Buffer Pipeline Config
_disk_cache_dir: Optional[str] = None
_disk_cache_max_mb: int = 2048
_buffer_pipeline_mb: int = 64
_last_prune_time: float = 0.0
_stream_log_path: Optional[str] = None

def configure_stream_logger(log_file_path: str):
    global _stream_log_path
    _stream_log_path = str(log_file_path).strip() if log_file_path else None
    if _stream_log_path:
        _log_stream(f"Python streaming logger connected to {_stream_log_path}")

def _log_stream(msg: str, level: str = "I"):
    print(f"[{level}/tg_bridge] {msg}", flush=True)
    if _stream_log_path:
        try:
            now_str = datetime.now().strftime("%m-%d %H:%M:%S.%f")[:-3]
            line = f"{now_str} {level}/tg_bridge: {msg}\n"
            with open(_stream_log_path, "a", encoding="utf-8") as f:
                f.write(line)
        except Exception:
            pass

def configure_cache(cache_dir: str, max_disk_mb: int, buffer_mb: int, session_count: int = _STREAM_SESSION_COUNT_DEFAULT):
    global _disk_cache_dir, _disk_cache_max_mb, _buffer_pipeline_mb, _stream_session_count
    _disk_cache_dir = cache_dir
    _disk_cache_max_mb = int(max_disk_mb)
    _buffer_pipeline_mb = max(2, int(buffer_mb))
    try:
        new_count = max(_STREAM_SESSION_COUNT_MIN, min(_STREAM_SESSION_COUNT_MAX, int(session_count)))
    except Exception:
        new_count = _STREAM_SESSION_COUNT_DEFAULT
    if new_count != _stream_session_count:
        _log_stream(f"Stream session count {_stream_session_count} -> {new_count} (applies to new streams; pool resizes lazily)")
        _stream_session_count = new_count
    if _disk_cache_dir and not os.path.exists(_disk_cache_dir):
        try:
            os.makedirs(_disk_cache_dir, exist_ok=True)
        except Exception:
            pass

def _save_chunk_to_disk_sync(chat_id: int, msg_id: int, fetch_off: int, limit: int, data: bytes):
    global _last_prune_time
    try:
        if not _disk_cache_dir or _disk_cache_max_mb <= 0:
            return
        chunk_file = os.path.join(_disk_cache_dir, f"{abs(chat_id)}_{msg_id}_{fetch_off}_{limit}.bin")
        temp_file = chunk_file + f".{uuid.uuid4().hex[:6]}.tmp"
        with open(temp_file, "wb") as f:
            f.write(data)
        os.replace(temp_file, chunk_file)

        now = time.time()
        if _disk_cache_max_mb > 0 and (now - _last_prune_time > 30):
            _last_prune_time = now
            _prune_disk_cache()
    except Exception as e:
        print(f"[DiskCache] Write error: {e}", flush=True)

# Dedicated bounded executor for disk-cache writes: the default executor is
# unbounded, so slow storage queued unlimited 1MiB write jobs. Cache writes
# are best-effort — when the queue is full the write is dropped, streaming
# never blocks on cache.
_disk_write_executor = ThreadPoolExecutor(max_workers=2, thread_name_prefix="DiskCacheWrite")
_DISK_WRITE_QUEUE_MAX = 16
_disk_write_pending = 0
_disk_write_pending_keys = set()
_disk_write_lock = threading.Lock()

def _save_chunk_to_disk(chat_id: int, msg_id: int, fetch_off: int, limit: int, data: bytes):
    global _disk_write_pending
    if not _disk_cache_dir or _disk_cache_max_mb <= 0:
        return
    write_key = (chat_id, msg_id, fetch_off, limit)
    with _disk_write_lock:
        # Duplicate pipelines/hedges must not queue duplicate writes of
        # the same chunk and crowd out unique chunks (dropped writes
        # later become duplicate network fetches after RAM eviction).
        if write_key in _disk_write_pending_keys:
            return
        if _disk_write_pending >= _DISK_WRITE_QUEUE_MAX:
            return
        _disk_write_pending += 1
        _disk_write_pending_keys.add(write_key)
    def _job():
        global _disk_write_pending
        try:
            _save_chunk_to_disk_sync(chat_id, msg_id, fetch_off, limit, data)
        finally:
            with _disk_write_lock:
                _disk_write_pending -= 1
                _disk_write_pending_keys.discard(write_key)
    try:
        _disk_write_executor.submit(_job)
    except Exception:
        with _disk_write_lock:
            _disk_write_pending -= 1
            _disk_write_pending_keys.discard(write_key)

def _prune_disk_cache():
    try:
        if not _disk_cache_dir or _disk_cache_max_mb <= 0:
            return
        max_bytes = _disk_cache_max_mb * 1024 * 1024
        entries = []
        total_size = 0
        for entry in os.scandir(_disk_cache_dir):
            if entry.is_file() and entry.name.endswith(".bin"):
                try:
                    stat = entry.stat()
                    total_size += stat.st_size
                    entries.append((stat.st_mtime, stat.st_size, entry.path))
                except Exception:
                    pass

        if total_size > max_bytes:
            entries.sort(key=lambda x: x[0])
            target_size = int(max_bytes * 0.85)
            for _, size, path in entries:
                try:
                    os.remove(path)
                    total_size -= size
                    if total_size <= target_size:
                        break
                except Exception:
                    pass
    except Exception as e:
        print(f"[DiskCache] Prune error: {e}", flush=True)

def _cache_get(key: Tuple[int, int, int]) -> Optional[bytes]:
    if key in _chunk_cache:
        _chunk_cache.move_to_end(key)
        return _chunk_cache[key]
    return None

def _cache_put(key: Tuple[int, int, int], data: bytes):
    if not data:
        return
    _chunk_cache[key] = data
    _chunk_cache.move_to_end(key)
    while len(_chunk_cache) > _CHUNK_CACHE_MAX_ENTRIES:
        _chunk_cache.popitem(last=False)

# Dedicated persistent asyncio event loop on a background daemon thread
_main_loop = None
_main_thread = None
_loop_lock = threading.Lock()

def _ensure_event_loop():
    global _main_loop, _main_thread
    with _loop_lock:
        if _main_loop is None or not _main_loop.is_running():
            _main_loop = asyncio.new_event_loop()
            def _loop_runner(l):
                asyncio.set_event_loop(l)
                l.run_forever()
            _main_thread = threading.Thread(target=_loop_runner, args=(_main_loop,), daemon=True, name="PyrogramMainLoop")
            _main_thread.start()
    return _main_loop

def run_async(coro, timeout=30):
    loop = _ensure_event_loop()
    future = asyncio.run_coroutine_threadsafe(coro, loop)
    return future.result(timeout=timeout)

# --- Authentication Bridge ---

def send_code(api_id: int, api_hash: str, phone_number: str, preferred_dc: int = 0) -> str:
    global _auth_client, _auth_state, _last_good_auth_dc

    clean_phone = _normalize_phone(phone_number)
    if not clean_phone:
        _auth_log("send_code rejected: phone number not in international format", "W")
        return json.dumps({"status": "error", "error": "Enter the phone number in international format with country code (e.g. +91 98765 43210)."})
    clean_hash = re.sub(r"\s+", "", (api_hash or ""))
    if int(api_id) <= 0 or len(clean_hash) < 20:
        _auth_log("send_code rejected: API credentials missing or malformed", "W")
        return json.dumps({"status": "error", "error": "API ID / API hash look incomplete. Re-copy both from my.telegram.org."})
    _auth_state["api_id"] = int(api_id)
    _auth_state["api_hash"] = clean_hash
    _auth_state["phone"] = clean_phone
    dc_order = _auth_dc_order(clean_phone, int(preferred_dc or 0))
    _auth_log(f"send_code started (phone_len={len(clean_phone)}, api_id_digits={len(str(int(api_id)))}, dc_order={dc_order})")

    async def _async_send():
        global _auth_client, _last_good_auth_dc
        if _auth_client is not None:
            try:
                if _auth_client.is_connected:
                    await _auth_client.disconnect()
            except Exception:
                pass
            _auth_client = None

        # Try DCs in order. Connection-class failures (unreachable DC,
        # timeout) fall through to the next DC; Telegram-level answers
        # (FloodWait, invalid number, bad API credentials) are final and
        # surface immediately. A connection failure during send_code can
        # in theory mean a code was already dispatched; the next DC then
        # issues a fresh code and the user simply uses the latest one.
        last_error = None
        tried = []
        for dc_id in dc_order:
            tried.append(dc_id)
            stage = "connect"
            try:
                _auth_log(f"trying DC{dc_id} ({_AUTH_DC_IPS[dc_id]})")
                _auth_client = await asyncio.wait_for(_connect_auth_client_on_dc(dc_id), timeout=12)
                _auth_log(f"connected on DC{dc_id}, requesting code")
                stage = "send_code"
                sent_code = await asyncio.wait_for(_auth_client.send_code(clean_phone), timeout=25)
                _auth_state["phone_code_hash"] = sent_code.phone_code_hash
                sent_type = getattr(sent_code.type, "name", str(sent_code.type))
                next_type = getattr(sent_code.next_type, "name", str(sent_code.next_type)) if getattr(sent_code, "next_type", None) else ""
                timeout = getattr(sent_code, "timeout", 60)
                try:
                    final_dc = await _auth_client.storage.dc_id()
                except Exception:
                    final_dc = dc_id
                _last_good_auth_dc = int(final_dc or dc_id)
                _auth_log(f"code requested ok (dc={_last_good_auth_dc}, type={sent_type}, next_type={next_type or 'none'}, timeout={timeout})")
                return {
                    "status": "success",
                    "phone_code_hash": sent_code.phone_code_hash,
                    "timeout": timeout,
                    "type": sent_type,
                    "next_type": next_type,
                    "dc_id": _last_good_auth_dc
                }
            except Exception as e:
                last_error = e
                _auth_log(f"DC{dc_id} failed at stage={stage}: {type(e).__name__}: {str(e).strip() or '(empty message)'}", "E")
                _auth_log("traceback:\n" + traceback.format_exc(), "E")
                try:
                    if _auth_client is not None and _auth_client.is_connected:
                        await _auth_client.disconnect()
                except Exception:
                    pass
                _auth_client = None
                if not isinstance(e, (TimeoutError, OSError)):
                    raise
                _auth_log(f"DC{dc_id} unreachable, falling back to next DC", "W")
        _auth_log(f"all DCs unreachable (tried={tried})", "E")
        raise ConnectionError(
            "Could not reach any Telegram data center (tried DC "
            + ", DC ".join(str(d) for d in tried)
            + "). Your network/ISP may be blocking Telegram's servers. "
            "Try another network or a VPN, then request the code once more."
        ) from last_error

    try:
        res = run_async(_async_send(), timeout=90)
        return json.dumps(res)
    except Exception as e:
        _auth_log(f"send_code error surfaced to UI: {type(e).__name__}", "E")
        return json.dumps({"status": "error", "error": _format_auth_error(e)})

def resend_code() -> str:
    global _auth_client, _auth_state
    
    async def _async_resend():
        global _auth_client
        # Reconnect if session was lost
        if not _auth_client:
            return {"status": "error", "error": "Session expired. Please request a new code."}
        if not _auth_client.is_connected:
            try:
                await _auth_client.connect()
            except Exception as e:
                _auth_log(f"resend reconnect failed: {type(e).__name__}", "E")
                return {"status": "error", "error": "Could not reconnect: " + _format_auth_error(e)}

        _auth_log("resend_code requested")
        res = await _auth_client.resend_code(
            _auth_state["phone"],
            _auth_state["phone_code_hash"]
        )
        _auth_state["phone_code_hash"] = res.phone_code_hash
        sent_type = getattr(res.type, "name", str(res.type))
        next_type = getattr(res.next_type, "name", str(res.next_type)) if getattr(res, "next_type", None) else ""
        return {
            "status": "success",
            "phone_code_hash": res.phone_code_hash,
            "timeout": getattr(res, "timeout", 60),
            "type": sent_type,
            "next_type": next_type
        }

    try:
        res = run_async(_async_resend(), timeout=45)
        if res.get("status") == "success":
            _auth_log(f"resend ok (type={res.get('type')}, next_type={res.get('next_type') or 'none'}, timeout={res.get('timeout')})")
        return json.dumps(res)
    except Exception as e:
        _auth_log(f"resend_code failed: {type(e).__name__}: {str(e).strip() or '(empty message)'}", "E")
        return json.dumps({"status": "error", "error": _format_auth_error(e)})

async def _download_user_avatar(client: Client, user, target_path: str = "") -> str:
    """Helper to download user profile photo using file_id or get_chat_photos."""
    if not target_path:
        target_path = "profile_avatar.jpg"
    try:
        if getattr(user, "photo", None):
            file_id = getattr(user.photo, "big_file_id", None) or getattr(user.photo, "small_file_id", None)
            if file_id:
                downloaded = await client.download_media(file_id, file_name=target_path)
                if downloaded and os.path.exists(downloaded):
                    return str(downloaded)
    except Exception as e:
        print(f"Avatar download via user.photo notice: {e}", flush=True)

    try:
        async for photo in client.get_chat_photos("me", limit=1):
            downloaded = await client.download_media(photo, file_name=target_path)
            if downloaded and os.path.exists(downloaded):
                return str(downloaded)
    except Exception as e:
        print(f"Avatar download via get_chat_photos notice: {e}", flush=True)

    return ""

async def _download_chat_photo(client: Client, chat, target_path: str = "") -> str:
    """Helper to download channel/chat photo using small_file_id/big_file_id or get_chat_photos."""
    if not target_path:
        return ""
    try:
        if getattr(chat, "photo", None):
            file_id = getattr(chat.photo, "small_file_id", None) or getattr(chat.photo, "big_file_id", None)
            if file_id:
                downloaded = await client.download_media(file_id, file_name=target_path)
                if downloaded and os.path.exists(downloaded):
                    return str(downloaded)
    except Exception as e:
        print(f"Chat photo download notice via chat.photo: {e}", flush=True)

    try:
        chat_id = getattr(chat, "id", None)
        if chat_id:
            async for photo in client.get_chat_photos(chat_id, limit=1):
                downloaded = await client.download_media(photo, file_name=target_path)
                if downloaded and os.path.exists(downloaded):
                    return str(downloaded)
    except Exception as e:
        print(f"Chat photo download notice via get_chat_photos: {e}", flush=True)

    return ""

def verify_code(code: str, target_avatar_path: str = "") -> str:
    global _auth_client, _auth_state
    
    async def _async_verify():
        global _auth_client
        if not _auth_client or not _auth_client.is_connected:
            return {"status": "error", "error": "Session expired. Please request a new code."}
            
        clean_code = code.strip()
        _auth_log("verify_code submitted")
        user = await _auth_client.sign_in(
            _auth_state["phone"],
            _auth_state["phone_code_hash"],
            clean_code
        )
        
        session_str = await _auth_client.export_session_string()
        photo_path = await _download_user_avatar(_auth_client, user, target_avatar_path)
        
        return {
            "status": "success",
            "user_id": user.id,
            "first_name": user.first_name or "Telegram User",
            "username": user.username or f"user_{user.id}",
            "session_string": session_str,
            "photo_path": photo_path
        }

    try:
        res = run_async(_async_verify(), timeout=30)
        return json.dumps(res)
    except errors.SessionPasswordNeeded:
        _auth_log("verify_code ok, 2FA password required")
        return json.dumps({"status": "2fa_required", "message": "2-Step verification password required"})
    except errors.PhoneCodeInvalid:
        return json.dumps({"status": "error", "error": "Invalid verification code. Please check and re-enter."})
    except errors.PhoneCodeExpired:
        return json.dumps({"status": "error", "error": "Verification code expired. Please request a new code."})
    except Exception as e:
        return json.dumps({"status": "error", "error": _format_auth_error(e)})

def check_password(password: str, target_avatar_path: str = "") -> str:
    global _auth_client
    
    async def _async_check_pwd():
        global _auth_client
        if not _auth_client or not _auth_client.is_connected:
            return {"status": "error", "error": "Session expired. Please request a new code."}
            
        _auth_log("2FA password submitted")
        user = await _auth_client.check_password(password.strip())
        session_str = await _auth_client.export_session_string()
        photo_path = await _download_user_avatar(_auth_client, user, target_avatar_path)
        
        return {
            "status": "success",
            "user_id": user.id,
            "first_name": user.first_name or "Telegram User",
            "username": user.username or f"user_{user.id}",
            "session_string": session_str,
            "photo_path": photo_path
        }

    try:
        res = run_async(_async_check_pwd(), timeout=30)
        return json.dumps(res)
    except errors.PasswordHashInvalid:
        return json.dumps({"status": "error", "error": "Incorrect 2FA password."})
    except Exception as e:
        return json.dumps({"status": "error", "error": _format_auth_error(e)})

# --- Streaming Client & Media Session Management ---

async def _get_connected_stream_client(api_id: int, api_hash: str, session_str: str) -> Client:
    global _stream_client
    if _stream_client is not None and _stream_client.is_connected:
        if getattr(_stream_client, "me", None) is None:
            try:
                _stream_client.me = await _stream_client.get_me()
            except Exception:
                pass
            if getattr(_stream_client, "me", None) is None:
                class _FallbackMe:
                    id = 0
                    is_premium = False
                _stream_client.me = _FallbackMe()
        return _stream_client

    if _stream_client is not None:
        try:
            await _stream_client.disconnect()
        except Exception:
            pass

    _stream_client = Client(
        ":memory:",
        api_id=int(api_id),
        api_hash=api_hash.strip(),
        session_string=session_str.strip(),
        in_memory=True,
        no_updates=True
    )
    await _stream_client.start()

    # Ensure client.me is initialized so Pyrogram's send_document / save_file doesn't crash with None.is_premium
    if getattr(_stream_client, "me", None) is None:
        try:
            _stream_client.me = await _stream_client.get_me()
        except Exception:
            pass
        if getattr(_stream_client, "me", None) is None:
            class _FallbackMe:
                id = 0
                is_premium = False
            _stream_client.me = _FallbackMe()

    # Pre-cache initial dialogs (limit=20, timeout 3s) so user's channel access hashes are known
    try:
        async def _quick_dialogs():
            async for _ in _stream_client.get_dialogs(limit=20):
                pass
        await asyncio.wait_for(_quick_dialogs(), timeout=3.0)
    except Exception as e:
        print(f"Pre-caching dialogs notice: {e}", flush=True)

    return _stream_client

def fetch_user_profile(api_id: int, api_hash: str, session_str: str, target_avatar_path: str = "") -> str:
    """Fetches user info (name, username, id) and downloads profile avatar to target_avatar_path."""
    async def _async_fetch():
        client = await _get_connected_stream_client(int(api_id), str(api_hash), str(session_str))
        me = await client.get_me()
        if not me:
            return {"status": "error", "error": "Could not retrieve user info"}

        photo_path = await _download_user_avatar(client, me, target_avatar_path)

        return {
            "status": "success",
            "user_id": me.id,
            "first_name": me.first_name or "Telegram User",
            "username": me.username or f"user_{me.id}",
            "photo_path": photo_path
        }

    try:
        res = run_async(_async_fetch(), timeout=30)
        return json.dumps(res)
    except Exception as e:
        print(f"Error in fetch_user_profile: {e}", flush=True)
        return json.dumps({"status": "error", "error": str(e)})

def parse_media(filename: str, caption: str = "") -> str:
    """Parses a media filename and returns JSON metadata."""
    res = media_parser.parse_media_filename(filename, caption)
    return json.dumps(res)

def resolve_channel(api_id: int, api_hash: str, session_str: str, identifier: str, target_avatar_path: str = "") -> str:
    """
    Connects to Telegram via Pyrogram and verifies/resolves the channel.
    Accepts @username, t.me link, private link (t.me/c/...), -100... ID, or bare numeric ID.
    Returns JSON with channel title, real ID, username, photo_path, or error.
    """
    async def _async_resolve():
        client = await _get_connected_stream_client(api_id, api_hash, session_str)
        raw = identifier.strip().strip("'\"")

        # 1. Private channel message link pattern: t.me/c/<channel_id>/...
        c_match = re.search(r"t\.me/c/(\d+)", raw)
        if c_match:
            chat_target = int(f"-100{c_match.group(1)}")
        else:
            target = raw
            if target.startswith("https://t.me/"):
                target = target.removeprefix("https://t.me/").strip()
            elif target.startswith("http://t.me/"):
                target = target.removeprefix("http://t.me/").strip()
            elif target.startswith("t.me/"):
                target = target.removeprefix("t.me/").strip()

            target = target.strip("/")

            # Check if private invite link: +hash or joinchat/hash
            if target.startswith("+") or target.startswith("joinchat/"):
                chat_target = target
            elif target.startswith("-100") and target[4:].isdigit():
                chat_target = int(target)
            elif target.startswith("-") and target[1:].isdigit():
                bare = target[1:]
                if not bare.startswith("100"):
                    chat_target = int(f"-100{bare}")
                else:
                    chat_target = int(target)
            elif target.isdigit():
                if target.startswith("100"):
                    chat_target = int(f"-{target}")
                else:
                    chat_target = int(f"-100{target}")
            else:
                if not target.startswith("@"):
                    target = f"@{target}"
                chat_target = target

        chat = None
        # 1. Try direct get_chat first
        try:
            chat = await client.get_chat(chat_target)
        except Exception:
            chat = None

        # 2. If get_chat failed, search the user's dialogs (vital for private/numeric channel IDs)
        if chat is None:
            target_id_variants = set()
            if isinstance(chat_target, int):
                target_id_variants.add(chat_target)
                bare = str(abs(chat_target)).removeprefix("100")
                if bare.isdigit():
                    b_int = int(bare)
                    target_id_variants.add(b_int)
                    target_id_variants.add(-b_int)
                    target_id_variants.add(int(f"-100{b_int}"))

            try:
                async for dialog in client.get_dialogs():
                    d_chat = dialog.chat
                    if not d_chat:
                        continue
                    d_id = d_chat.id
                    d_bare = str(abs(d_id)).removeprefix("100")

                    if d_id in target_id_variants or (isinstance(chat_target, int) and (str(abs(chat_target)).endswith(d_bare) or d_bare.endswith(str(abs(chat_target))))):
                        chat = d_chat
                        break

                    if isinstance(chat_target, str) and d_chat.username:
                        if d_chat.username.lower() == str(chat_target).removeprefix("@").lower():
                            chat = d_chat
                            break
            except Exception:
                pass

        # 3. If direct matching didn't catch it, retry get_chat now that dialogs populated peer cache
        if chat is None and isinstance(chat_target, int):
            try:
                chat = await client.get_chat(chat_target)
            except Exception:
                pass

        # 4. If still None and invite link, attempt join_chat
        if chat is None and isinstance(chat_target, str) and (chat_target.startswith("+") or chat_target.startswith("joinchat/")):
            try:
                chat = await client.join_chat(chat_target)
            except Exception:
                try:
                    chat = await client.get_chat(chat_target)
                except Exception:
                    pass

        if chat is not None:
            title = chat.title or getattr(chat, "first_name", None) or "Telegram Channel"
            uname = getattr(chat, "username", None) or str(chat.id)
            photo_path = ""
            if target_avatar_path:
                try:
                    photo_path = await _download_chat_photo(client, chat, target_avatar_path)
                except Exception as ex:
                    print(f"Chat photo download notice: {ex}", flush=True)
            return {
                "status": "success",
                "id": chat.id,
                "title": title,
                "username": uname,
                "type": str(getattr(chat, "type", "channel")),
                "photo_path": photo_path
            }
        else:
            if isinstance(chat_target, int):
                return {
                    "status": "error",
                    "error": f"Channel ID {chat_target} not found. Please ensure your Telegram account is a member of this channel."
                }
            else:
                return {
                    "status": "error",
                    "error": f"Channel '{raw}' not found. Please check the username or link."
                }

    try:
        res = run_async(_async_resolve(), timeout=30)
        return json.dumps(res)
    except errors.UsernameNotOccupied:
        return json.dumps({"status": "error", "error": "Channel not found. Check username or link."})
    except errors.ChatIdInvalid:
        return json.dumps({"status": "error", "error": "Invalid Telegram channel ID."})
    except errors.ChannelPrivate:
        return json.dumps({"status": "error", "error": "Channel is private and your account is not a member."})
    except Exception as e:
        print(f"Error in resolve_channel: {e}", flush=True)
        return json.dumps({"status": "error", "error": str(e)})

def fetch_channel_avatar(api_id: int, api_hash: str, session_str: str, channel_id: int, target_avatar_path: str = "") -> str:
    """Downloads the avatar of a specific channel to target_avatar_path."""
    async def _async_fetch():
        client = await _get_connected_stream_client(int(api_id), str(api_hash), str(session_str))
        chat = None
        target_id = int(channel_id)
        try:
            chat = await client.get_chat(target_id)
        except Exception:
            pass

        if chat is None:
            target_id_variants = {target_id}
            bare = str(abs(target_id)).removeprefix("100")
            if bare.isdigit():
                b_int = int(bare)
                target_id_variants.add(b_int)
                target_id_variants.add(-b_int)
                target_id_variants.add(int(f"-100{b_int}"))
            try:
                async for dialog in client.get_dialogs():
                    if dialog.chat and (dialog.chat.id in target_id_variants):
                        chat = dialog.chat
                        break
            except Exception:
                pass

        if not chat:
            return {"status": "error", "error": f"Channel {target_id} not found"}

        photo_path = await _download_chat_photo(client, chat, target_avatar_path)
        return {"status": "success", "photo_path": photo_path}

    try:
        res = run_async(_async_fetch(), timeout=30)
        return json.dumps(res)
    except Exception as e:
        print(f"Error in fetch_channel_avatar: {e}", flush=True)
        return json.dumps({"status": "error", "error": str(e)})
    except Exception as e:
        return json.dumps({"status": "error", "error": str(e)})

def sync_channel_media(api_id: int, api_hash: str, session_str: str, channel_id: int, limit: int = 150, is_anime: bool = False) -> str:
    """
    Scans recent messages from channel, extracts video and document media,
    parses filenames, groups split files into virtual items, and returns JSON.
    """
    async def _async_sync():
        client = await _get_connected_stream_client(api_id, api_hash, session_str)
        chat_id = int(channel_id)
        
        # Ensure channel peer is known
        try:
            await client.get_chat(chat_id)
        except Exception:
            try:
                async for dialog in client.get_dialogs():
                    if dialog.chat and (dialog.chat.id == chat_id or str(abs(dialog.chat.id)).endswith(str(abs(chat_id)))):
                        break
            except Exception:
                pass

        items_map = {}
        split_groups = {}

        video_exts = (".mkv", ".mp4", ".avi", ".ts", ".m4v", ".mov", ".webm")
        
        async for msg in client.get_chat_history(chat_id, limit=int(limit)):
            media = msg.video or msg.document or msg.animation
            if not media:
                continue

            try:
                _file_id_cache_put((chat_id, msg.id), FileId.decode(media.file_id))
            except Exception:
                pass

            file_name = getattr(media, "file_name", None) or f"video_{msg.id}.mp4"
            file_size = getattr(media, "file_size", 0)
            mime_type = getattr(media, "mime_type", "video/mp4") or "video/mp4"
            duration = getattr(media, "duration", 0) or 0

            caption = msg.caption or ""
            best_file_name = media_parser.extract_best_filename(file_name, caption)

            # Only process if video mime or video extension
            is_video = (
                mime_type.startswith("video/") or
                any(best_file_name.lower().endswith(ext) for ext in video_exts) or
                media_parser.parse_split_part(best_file_name) is not None
            )
            if not is_video or file_size <= 0:
                continue

            parsed = media_parser.parse_media_filename(best_file_name, caption, is_anime=bool(is_anime))
            
            clean_base = parsed["clean_base_name"]
            is_split = parsed["is_split"]
            part_num = parsed["part_number"]
            msg_date = int(msg.date.timestamp() * 1000) if hasattr(msg, "date") and msg.date else int(time.time() * 1000)

            if is_split:
                if clean_base not in split_groups:
                    split_groups[clean_base] = {
                        "parsed": parsed,
                        "mimeType": mime_type,
                        "duration": duration,
                        "dateAdded": msg_date,
                        "parts": []
                    }
                split_groups[clean_base]["parts"].append({
                    "messageId": msg.id,
                    "partNumber": part_num,
                    "sizeBytes": file_size
                })
            else:
                item_id = f"tg_{chat_id}_{msg.id}"
                items_map[item_id] = {
                    "id": item_id,
                    "channelId": chat_id,
                    "messageId": msg.id,
                    "title": parsed["title"],
                    "type": parsed["type"],
                    "year": parsed["year"],
                    "season": parsed["season"],
                    "episode": parsed["episode"],
                    "quality": parsed["quality"],
                    "qualityBadge": parsed["quality_badge"],
                    "sizeBytes": file_size,
                    "durationSeconds": duration,
                    "mimeType": mime_type,
                    "fileName": parsed["clean_base_name"],
                    "isSplit": False,
                    "parts": [],
                    "dateAdded": msg_date
                }

        # Process grouped split files
        for clean_base, group in split_groups.items():
            parsed = group["parsed"]
            sorted_parts = sorted(group["parts"], key=lambda p: p["partNumber"])
            cum_start = 0
            computed_parts = []
            for p in sorted_parts:
                computed_parts.append({
                    "messageId": p["messageId"],
                    "partNumber": p["partNumber"],
                    "sizeBytes": p["sizeBytes"],
                    "cumStart": cum_start
                })
                cum_start += p["sizeBytes"]

            first_msg_id = computed_parts[0]["messageId"]
            item_id = f"tg_{chat_id}_{first_msg_id}_split"
            items_map[item_id] = {
                "id": item_id,
                "channelId": chat_id,
                "messageId": first_msg_id,
                "title": parsed["title"],
                "type": parsed["type"],
                "year": parsed["year"],
                "season": parsed["season"],
                "episode": parsed["episode"],
                "quality": parsed["quality"],
                "qualityBadge": parsed["quality_badge"],
                "sizeBytes": cum_start,
                "durationSeconds": group["duration"],
                "mimeType": group["mimeType"],
                "fileName": clean_base,
                "isSplit": True,
                "parts": computed_parts,
                "dateAdded": group.get("dateAdded", int(time.time() * 1000))
            }

        return list(items_map.values())

    try:
        res = run_async(_async_sync(), timeout=60)
        return json.dumps({"status": "success", "media": res})
    except Exception as e:
        traceback.print_exc()
        return json.dumps({"status": "error", "error": str(e)})

def scan_channel_batch(api_id: int, api_hash: str, session_str: str, channel_id: int, offset_id: int = 0, limit: int = 100, is_anime: bool = False, min_id: int = 0) -> str:
    """
    Scans a single batch (chunk) of messages from chat_history starting at offset_id.
    Returns JSON with items, split parts, skipped/unsupported files, last_msg_id, and has_more flag.
    Gracefully handles FloodWait.
    If min_id > 0, stops scanning once msg.id <= min_id (incremental scan for new messages only).
    """
    async def _async_scan():
        client = await _get_connected_stream_client(api_id, api_hash, session_str)
        chat_id = int(channel_id)
        peer = await _ensure_channel_peer(client, chat_id)

        items = []
        split_parts = []
        skipped = []
        last_msg_id = 0
        messages_scanned = 0
        first_msg_id = 0
        max_msg_id = 0
        reached_min = False
        min_msg_cutoff = int(min_id) if min_id else 0
        video_exts = (".mkv", ".mp4", ".avi", ".ts", ".m4v", ".mov", ".webm", ".flv", ".wmv", ".m2ts")

        try:
            async for msg in client.get_chat_history(peer, limit=int(limit), offset_id=int(offset_id)):
                if first_msg_id == 0:
                    first_msg_id = msg.id
                if min_msg_cutoff > 0 and msg.id <= min_msg_cutoff:
                    reached_min = True
                    break

                messages_scanned += 1
                last_msg_id = msg.id
                if msg.id > max_msg_id:
                    max_msg_id = msg.id

                media = msg.video or msg.document or msg.animation
                if not media:
                    continue

                try:
                    _file_id_cache_put((chat_id, msg.id), FileId.decode(media.file_id))
                except Exception:
                    pass

                file_name = getattr(media, "file_name", None) or f"video_{msg.id}.mp4"
                file_size = getattr(media, "file_size", 0) or 0
                mime_type = getattr(media, "mime_type", "") or ""
                duration = getattr(media, "duration", 0) or 0
                caption = msg.caption or ""

                best_file_name = media_parser.extract_best_filename(file_name, caption)
                split_info = media_parser.parse_split_part(best_file_name)

                is_video = (
                    mime_type.startswith("video/") or
                    any(best_file_name.lower().endswith(ext) for ext in video_exts) or
                    split_info is not None
                )

                if not is_video or file_size <= 0:
                    skipped.append({
                        "messageId": msg.id,
                        "fileName": best_file_name,
                        "rawFileName": file_name,
                        "sizeBytes": file_size,
                        "mimeType": mime_type or "application/octet-stream",
                        "reason": "Unsupported format (non-video file)" if file_size > 0 else "Empty file (0 bytes)"
                    })
                    continue

                parsed = media_parser.parse_media_filename(best_file_name, caption, is_anime=bool(is_anime))
                clean_base = parsed["clean_base_name"]
                is_split = parsed["is_split"]
                part_num = parsed["part_number"]

                if is_split:
                    split_parts.append({
                        "messageId": msg.id,
                        "partNumber": part_num,
                        "sizeBytes": file_size,
                        "duration": duration,
                        "mimeType": mime_type or "video/mp4",
                        "cleanBase": clean_base,
                        "rawFileName": file_name,
                        "title": parsed["title"],
                        "type": parsed["type"],
                        "year": parsed["year"],
                        "season": parsed["season"],
                        "episode": parsed["episode"],
                        "quality": parsed["quality"],
                        "qualityBadge": parsed["quality_badge"]
                    })
                else:
                    item_id = f"tg_{chat_id}_{msg.id}"
                    items.append({
                        "id": item_id,
                        "channelId": chat_id,
                        "messageId": msg.id,
                        "title": parsed["title"],
                        "type": parsed["type"],
                        "year": parsed["year"],
                        "season": parsed["season"],
                        "episode": parsed["episode"],
                        "quality": parsed["quality"],
                        "qualityBadge": parsed["quality_badge"],
                        "sizeBytes": file_size,
                        "durationSeconds": duration,
                        "mimeType": mime_type or "video/mp4",
                        "fileName": parsed["clean_base_name"],
                        "rawFileName": file_name,
                        "isSplit": False,
                        "parts": []
                    })
        except errors.FloodWait as e:
            return {
                "status": "flood_wait",
                "wait_seconds": e.value,
                "last_msg_id": last_msg_id,
                "messages_scanned": messages_scanned,
                "first_msg_id": first_msg_id,
                "max_msg_id": max_msg_id,
                "reached_min": reached_min,
                "items": items,
                "split_parts": split_parts,
                "skipped": skipped
            }

        return {
            "status": "success",
            "items": items,
            "split_parts": split_parts,
            "skipped": skipped,
            "last_msg_id": last_msg_id,
            "messages_scanned": messages_scanned,
            "first_msg_id": first_msg_id,
            "max_msg_id": max_msg_id,
            "reached_min": reached_min,
            "has_more": (not reached_min) and messages_scanned >= int(limit) and last_msg_id > 0
        }

    try:
        res = run_async(_async_scan(), timeout=45)
        return json.dumps(res)
    except errors.FloodWait as e:
        return json.dumps({"status": "flood_wait", "wait_seconds": e.value, "last_msg_id": 0, "messages_scanned": 0, "items": [], "split_parts": [], "skipped": []})
    except Exception as e:
        traceback.print_exc()
        return json.dumps({"status": "error", "error": str(e)})

# --- Byte Streaming Across Single / Split Parts ---

async def _ensure_channel_peer(client: Client, chat_id: int) -> int:
    """
    Safely resolves and caches the channel's MTProto access_hash once in Pyrogram memory.
    Prevents repeated expensive dialog scans and concurrent request collisions.
    """
    if chat_id in _resolved_channels:
        return _resolved_channels[chat_id]

    async with _channel_peer_lock:
        if chat_id in _resolved_channels:
            return _resolved_channels[chat_id]

        target_ids = {chat_id}
        chat_str = str(chat_id).strip()
        if chat_str.startswith("-100") and chat_str[4:].isdigit():
            bare = int(chat_str[4:])
            target_ids.add(bare)
            target_ids.add(-bare)
        elif chat_str.startswith("-") and chat_str[1:].isdigit():
            bare_str = chat_str[1:]
            bare = int(bare_str)
            target_ids.add(bare)
            if not bare_str.startswith("100"):
                target_ids.add(int(f"-100{bare_str}"))
        elif chat_str.isdigit():
            bare = int(chat_str)
            target_ids.add(-bare)
            if not chat_str.startswith("100"):
                target_ids.add(int(f"-100{chat_str}"))
            else:
                target_ids.add(int(f"-{chat_str}"))

        # 1. Try get_chat directly first (works for public channels or pre-cached peers)
        for tid in target_ids:
            try:
                c = await client.get_chat(tid)
                if c:
                    real_id = c.id
                    for x in (target_ids | {real_id, chat_id}):
                        _resolved_channels[x] = real_id
                    return real_id
            except Exception:
                pass

        # 2. Iterate dialogs up to 200 to resolve and cache the peer in Pyrogram
        try:
            async for dialog in client.get_dialogs(limit=200):
                dchat = dialog.chat
                if dchat:
                    did = dchat.id
                    d_str = str(abs(did)).removeprefix("100")
                    matched = False
                    for tid in target_ids:
                        t_str = str(abs(tid)).removeprefix("100")
                        if did == tid or did in target_ids or d_str == t_str:
                            matched = True
                            break
                    if matched:
                        real_id = dchat.id
                        for x in (target_ids | {real_id, chat_id}):
                            _resolved_channels[x] = real_id
                        print(f"[PeerResolve] Resolved chat {chat_id} -> {real_id} ({getattr(dchat, 'title', '')})", flush=True)
                        return real_id
        except Exception as e:
            print(f"[PeerResolve] Dialog scan notice for {chat_id}: {e}", flush=True)

        return chat_id

async def _get_media_session(client: Client, dc_id: int, session_idx: int = 0) -> Session:
    """
    Obtains or initializes a reliable authenticated media Session for datacenter dc_id.
    Supports MTProto multi-socket session striping on 32-bit devices.
    """
    key = (dc_id, session_idx)
    session = _media_sessions.get(key)
    if session and getattr(session, "is_started", None) and session.is_started.is_set():
        return session

    async with _media_session_lock:
        session = _media_sessions.get(key)
        if session and getattr(session, "is_started", None) and session.is_started.is_set():
            return session

        test_mode = await client.storage.test_mode()
        current_dc = await client.storage.dc_id()

        auth_key = _dc_auth_keys.get(dc_id)
        if not auth_key:
            if dc_id != current_dc:
                auth_key = await Auth(client, dc_id, test_mode).create()
            else:
                auth_key = await client.storage.auth_key()
            _dc_auth_keys[dc_id] = auth_key

        session = Session(client, dc_id, auth_key, test_mode, is_media=True)
        session.no_updates = True
        session.timeout = 15
        session.sleep_threshold = 60

        await session.start()

        if dc_id != current_dc:
            exported_ok = False
            for _ in range(6):
                try:
                    exported = await client.invoke(raw.functions.auth.ExportAuthorization(dc_id=dc_id))
                    await session.invoke(raw.functions.auth.ImportAuthorization(id=exported.id, bytes=exported.bytes), timeout=12.0)
                    exported_ok = True
                    break
                except errors.AuthBytesInvalid:
                    await asyncio.sleep(0.5)
                except OSError:
                    await asyncio.sleep(0.8)
                except Exception:
                    await asyncio.sleep(0.5)

            if not exported_ok:
                try:
                    await session.stop()
                except Exception:
                    pass
                raise RuntimeError(f"Failed to export/import authorization for DC {dc_id} (session {session_idx})")

        _media_sessions[key] = session
        if not hasattr(client, "media_sessions"):
            client.media_sessions = {}
        if session_idx == 0:
            client.media_sessions[dc_id] = session
        _log_stream(f"Media session ready: DC{dc_id} (session_idx={session_idx})")
        return session

async def _reset_media_session(client: Client, dc_id: int, bad_session: Optional[Session] = None, session_idx: int = 0):
    key = (dc_id, session_idx)
    async with _media_session_lock:
        current_session = _media_sessions.get(key)
        if bad_session is not None and current_session is not bad_session:
            # Another concurrent worker already reset and replaced this session
            return
        old_session = _media_sessions.pop(key, None)
        if hasattr(client, "media_sessions") and session_idx == 0:
            client.media_sessions.pop(dc_id, None)

    if old_session:
        try:
            if hasattr(old_session, "results") and old_session.results:
                for r in list(old_session.results.values()):
                    try:
                        r.value = None
                        r.event.set()
                    except Exception:
                        pass
                # DO NOT call old_session.results.clear()!
                # Pyrogram's Session.send needs self.results.pop(msg_id) to find the entry,
                # see that r.value is None, and cleanly raise TimeoutError rather than crashing with KeyError.
            if hasattr(old_session, "ping_task") and old_session.ping_task and not old_session.ping_task.done():
                try:
                    old_session.ping_task.cancel()
                except Exception:
                    pass
            if hasattr(old_session, "recv_task") and old_session.recv_task and not old_session.recv_task.done():
                try:
                    old_session.recv_task.cancel()
                except Exception:
                    pass
            try:
                await old_session.stop()
            except Exception:
                pass
            if hasattr(old_session, "connection") and old_session.connection:
                try:
                    await old_session.connection.close()
                except Exception:
                    pass
        except Exception:
            pass

async def _reset_all_media_sessions():
    """
    Unblocks all pending RPC futures and closes all active MTProto media session sockets cleanly.
    Called only during full logout / shutdown.
    """
    async with _media_session_lock:
        sessions_to_close = list(_media_sessions.values())
        _media_sessions.clear()
        if _stream_client and hasattr(_stream_client, "media_sessions"):
            _stream_client.media_sessions.clear()

    for s in sessions_to_close:
        try:
            if hasattr(s, "results") and s.results:
                for r in list(s.results.values()):
                    try:
                        r.value = None
                        r.event.set()
                    except Exception:
                        pass
            if hasattr(s, "ping_task") and s.ping_task and not s.ping_task.done():
                try:
                    s.ping_task.cancel()
                except Exception:
                    pass
            if hasattr(s, "recv_task") and s.recv_task and not s.recv_task.done():
                try:
                    s.recv_task.cancel()
                except Exception:
                    pass
            try:
                await s.stop()
            except Exception:
                pass
            if hasattr(s, "connection") and s.connection:
                try:
                    await s.connection.close()
                except Exception:
                    pass
        except Exception as ex:
            print(f"[ResetAllMediaSessions] Notice: {ex}", flush=True)

    async with _fetch_dedup_lock:
        for k, entry in list(_pending_fetches.items()):
            _pending_fetches.pop(k, None)
            t = entry[0]
            if t and not t.done():
                t.cancel()

    _log_stream("All MTProto media sessions stopped cleanly", "I")

def reset_media_sessions():
    """
    Exposed bridge method: cancels all dangling in-flight fetch tasks across streams.
    Preserves active MTProto media session TCP sockets to eliminate the 10-20s TCP + Auth re-handshake delay.
    """
    async def _cleanup_dangling():
        async with _fetch_dedup_lock:
            for k, entry in list(_pending_fetches.items()):
                _pending_fetches.pop(k, None)
                t = entry[0]
                if t and not t.done():
                    t.cancel()
    try:
        run_async(_cleanup_dangling(), timeout=2)
        _log_stream("Dangling chunk fetch tasks cancelled (media session preserved warm)", "I")
    except Exception as e:
        _log_stream(f"Notice in reset_media_sessions: {e}", "W")

def _get_location_from_file_id(file_id_obj: FileId):
    if file_id_obj.file_type == FileType.PHOTO:
        return raw.types.InputPhotoFileLocation(
            id=file_id_obj.media_id,
            access_hash=file_id_obj.access_hash,
            file_reference=file_id_obj.file_reference,
            thumb_size=file_id_obj.thumbnail_size or ""
        )
    return raw.types.InputDocumentFileLocation(
        id=file_id_obj.media_id,
        access_hash=file_id_obj.access_hash,
        file_reference=file_id_obj.file_reference,
        thumb_size=file_id_obj.thumbnail_size or ""
    )

async def _resolve_file_id(client: Client, chat_id: int, msg_id: int) -> Optional[FileId]:
    key = (chat_id, msg_id)
    cached = _file_id_cache_get(key)
    if cached:
        return cached

    async with _file_id_lock:
        cached = _file_id_cache_get(key)
        if cached:
            return cached
        task = _pending_file_resolutions.get(key)
        if task is None:
            task = asyncio.create_task(_do_resolve_file_id(client, chat_id, msg_id, key))
            _pending_file_resolutions[key] = task

    try:
        return await asyncio.shield(task)
    except Exception as e:
        print(f"[ResolveFileId] Error resolving {key}: {e}", flush=True)
        return None
    finally:
        async with _file_id_lock:
            if _pending_file_resolutions.get(key) is task and task.done():
                _pending_file_resolutions.pop(key, None)

async def _do_resolve_file_id(client: Client, chat_id: int, msg_id: int, key: Tuple[int, int]) -> Optional[FileId]:
    resolved_chat_id = await _ensure_channel_peer(client, chat_id)

    target_peers = [resolved_chat_id, chat_id]
    chat_str = str(chat_id)
    if chat_str.startswith("-100"):
        try:
            target_peers.append(int(chat_str[4:]))
        except Exception:
            pass
    elif not chat_str.startswith("-"):
        try:
            target_peers.append(int(f"-100{chat_str}"))
        except Exception:
            pass

    msg = None
    for peer in target_peers:
        try:
            msg = await client.get_messages(peer, msg_id)
            if msg and (msg.video or msg.document or msg.animation or msg.audio):
                break
        except Exception:
            msg = None

    if not msg:
        try:
            async for dialog in client.get_dialogs(limit=50):
                dchat = dialog.chat
                if dchat and (dchat.id == chat_id or str(abs(dchat.id)).endswith(str(abs(chat_id))) or str(abs(chat_id)).endswith(str(abs(dchat.id)))):
                    try:
                        msg = await client.get_messages(dchat.id, msg_id)
                        if msg and (msg.video or msg.document or msg.animation or msg.audio):
                            break
                    except Exception:
                        pass
        except Exception as e:
            print(f"[ResolveFileId] Dialog fallback notice: {e}", flush=True)

    if not msg:
        print(f"[ResolveFileId] Failed to resolve message {msg_id} in chat {chat_id} (resolved={resolved_chat_id})", flush=True)
        return None

    media = msg.video or msg.document or msg.animation or msg.audio
    if not media:
        return None

    try:
        file_id_obj = FileId.decode(media.file_id)
        _file_id_cache_put(key, file_id_obj)
        for peer in set(target_peers) | {resolved_chat_id}:
            _file_id_cache_put((peer, msg_id), file_id_obj)
        return file_id_obj
    except Exception as e:
        print(f"Error decoding file_id for {chat_id}:{msg_id}: {e}", flush=True)
        return None

async def _fetch_chunk_bytes(client: Client, chat_id: int, msg_id: int, file_id_obj: FileId, offset: int, limit: int, expected_len: Optional[int] = None) -> Optional[bytes]:
    location = _get_location_from_file_id(file_id_obj)
    dc_id = file_id_obj.dc_id

    # Multi-Session Socket Striping via Dynamic Connection Pool (3 distinct TCP sockets per DC)
    pool = await _get_dc_pool(dc_id)
    t_pool_wait = time.time()
    session_idx = await pool.get()
    pool_wait_ms = int((time.time() - t_pool_wait) * 1000)
    if pool_wait_ms > 2000:
        _log_stream(f"POOL WAIT: Chunk[off={offset // (1024*1024)}MB] waited {pool_wait_ms}ms for a DC{dc_id} pool slot", "W")
    try:
        tries = 0
        while tries < 3:
            t_start = time.time()
            session = None
            try:
                session = await _get_media_session(client, dc_id, session_idx)
                r = await asyncio.wait_for(
                    session.invoke(
                        raw.functions.upload.GetFile(
                            location=location,
                            offset=offset,
                            limit=limit
                        ),
                        timeout=18.0
                    ),
                    timeout=20.0
                )
                elapsed_ms = int((time.time() - t_start) * 1000)

                chunk_bytes = None
                if isinstance(r, raw.types.upload.File):
                    chunk_bytes = r.bytes
                elif isinstance(r, raw.types.upload.FileCdnRedirect):
                    cdn_session = Session(
                        client, r.dc_id, await Auth(client, r.dc_id, await client.storage.test_mode()).create(),
                        await client.storage.test_mode(), is_media=True, is_cdn=True
                    )
                    try:
                        await cdn_session.start()
                        r2 = await cdn_session.invoke(
                            raw.functions.upload.GetCdnFile(
                                file_token=r.file_token,
                                offset=offset,
                                limit=limit
                            ),
                            timeout=14.0
                        )
                        from pyrogram.crypto import aes
                        decrypted_chunk = aes.ctr256_decrypt(
                            r2.bytes,
                            r.encryption_key,
                            bytearray(r.encryption_iv[:-4] + (offset // 16).to_bytes(4, "big"))
                        )
                        chunk_bytes = decrypted_chunk
                    finally:
                        await cdn_session.stop()
                else:
                    chunk_bytes = getattr(r, "bytes", None)

                if chunk_bytes is not None and expected_len is not None and len(chunk_bytes) < expected_len:
                    # Short/truncated chunk: never treat as success (it would be
                    # cached and poison every replay). Retry within fetch tries.
                    # Legit last-chunk short returns are safe: expected_len already
                    # accounts for the remaining part size.
                    _log_stream(f"SHORT CHUNK: Chunk[off={offset // (1024*1024)}MB] got {len(chunk_bytes)}/{expected_len} bytes from DC{dc_id} s{session_idx} (try {tries + 1}/3), retrying", "W")
                    tries += 1
                    await asyncio.sleep(0.2)
                    continue
                if chunk_bytes is not None:
                    if expected_len is not None and len(chunk_bytes) > expected_len:
                        chunk_bytes = chunk_bytes[:expected_len]
                    speed_mb = (len(chunk_bytes) / (1024 * 1024)) / max(0.001, (elapsed_ms / 1000.0))
                    _log_stream(f"Chunk[off={offset // (1024*1024)}MB]: fetched {len(chunk_bytes)//1024}KB in {elapsed_ms}ms from DC{dc_id} s{session_idx} ({speed_mb:.1f} MB/s) cache=net len={len(chunk_bytes)}/{limit} tries={tries + 1} pool_wait={pool_wait_ms}ms", "I")
                    return chunk_bytes
                return None
            except asyncio.CancelledError:
                raise
            except (asyncio.TimeoutError, TimeoutError):
                tries += 1
                if tries < 2:
                    _log_stream(f"⚠️ SLOW CHUNK: Chunk[off={offset // (1024*1024)}MB] took >18s on DC{dc_id} (s{session_idx}, try {tries}/3). Retrying...", "W")
                    await asyncio.sleep(0.1)
                else:
                    _log_stream(f"⚠️ PACKET LOSS / TIMEOUT: Chunk[off={offset // (1024*1024)}MB] timed out on DC{dc_id} (s{session_idx}, try {tries}/3). Resetting socket...", "W")
                    await _reset_media_session(client, dc_id, bad_session=session, session_idx=session_idx)
                    await asyncio.sleep(0.3)
            except Exception as e:
                err_str = str(e)
                if "FILE_REFERENCE" in err_str or "file_reference" in err_str.lower():
                    _file_id_cache_pop_message(msg_id)
                    refreshed = await _resolve_file_id(client, chat_id, msg_id)
                    if refreshed:
                        file_id_obj = refreshed
                        location = _get_location_from_file_id(refreshed)
                elif "FloodWait" in type(e).__name__ or "flood" in err_str.lower():
                    # e.value is the real wait seconds; regex on the message matched the
                    # 420 error code, sleeping a pool slot for 420s on every flood.
                    raw_w = getattr(e, "value", None)
                    w = min(raw_w, 60) if isinstance(raw_w, int) and raw_w > 0 else 3
                    _log_stream(f"⚠️ FLOOD WAIT: Sleeping {w}s on DC{dc_id} s{session_idx}", "W")
                    await asyncio.sleep(w + 0.5)
                elif any(x in err_str for x in ["AuthKey", "SessionRevoked", "ConnectionReset", "BrokenPipe", "Bad file descriptor", "OSError"]):
                    _log_stream(f"⚠️ SOCKET ERROR: {err_str} on DC{dc_id} s{session_idx}, resetting socket...", "W")
                    await _reset_media_session(client, dc_id, bad_session=session, session_idx=session_idx)
                tries += 1
                await asyncio.sleep(0.2)
        return None
    finally:
        _pool_release(dc_id, pool, session_idx)

async def _get_or_fetch_chunk(client: Client, chat_id: int, msg_id: int, fetch_off: int, limit: int, expected_len: Optional[int] = None, force_network: bool = False) -> Optional[bytes]:
    key = (chat_id, msg_id, fetch_off)
    # L1: Memory Cache
    cached = _cache_get(key)
    if cached is not None:
        if expected_len is not None and len(cached) < expected_len:
            _log_stream(f"SHORT CHUNK: evicting poisoned RAM cache entry off={fetch_off} len={len(cached)}/{expected_len} msg={msg_id}", "W")
            _chunk_cache.pop(key, None)
        else:
            _log_stream(f"Chunk[off={fetch_off // (1024*1024)}MB]: cache=ram len={len(cached)}/{limit} msg={msg_id}", "I")
            return cached[:expected_len] if expected_len is not None and len(cached) > expected_len else cached

    # L2: Fast Local Disk Cache (0ms replay/seeking)
    if _disk_cache_dir and _disk_cache_max_mb != 0:
        chunk_file = os.path.join(_disk_cache_dir, f"{abs(chat_id)}_{msg_id}_{fetch_off}_{limit}.bin")
        if os.path.isfile(chunk_file):
            try:
                os.utime(chunk_file, None)
                with open(chunk_file, "rb") as f:
                    disk_bytes = f.read()
                if disk_bytes:
                    if expected_len is not None and len(disk_bytes) < expected_len:
                        _log_stream(f"SHORT CHUNK: deleting poisoned disk cache entry off={fetch_off} len={len(disk_bytes)}/{expected_len} msg={msg_id}", "W")
                        try:
                            os.remove(chunk_file)
                        except Exception:
                            pass
                    else:
                        if expected_len is not None and len(disk_bytes) > expected_len:
                            disk_bytes = disk_bytes[:expected_len]
                        _log_stream(f"Chunk[off={fetch_off // (1024*1024)}MB]: cache=disk len={len(disk_bytes)}/{limit} msg={msg_id}", "I")
                        _cache_put(key, disk_bytes)
                        return disk_bytes
            except Exception as e:
                print(f"[DiskCache] Read error: {e}")

    if force_network:
        # If the original fetch already landed (or the chunk reached the
        # cache while the hedge was being set up), reuse it instead of
        # burning a second network fetch on the same bytes.
        entry = _pending_fetches.get(key)
        if entry is not None and entry[0].done() and not entry[0].cancelled():
            try:
                done_chunk = entry[0].result()
            except Exception:
                done_chunk = None
            if done_chunk:
                return done_chunk[:expected_len] if expected_len is not None and len(done_chunk) > expected_len else done_chunk
        # Hedged duplicate fetch: bypass dedup so this runs as a second,
        # independent network fetch racing the original. Cache checks above
        # still apply, and length validation/cache-put inside
        # _do_fetch_chunk_network are identical, so the loser cannot poison
        # the cache and the winner is stored exactly once per key value.
        return await _do_fetch_chunk_network(client, chat_id, msg_id, fetch_off, limit, key, expected_len)

    # L3: Deduplicated Network Fetch (shared across streams, waiter-refcounted)
    async with _fetch_dedup_lock:
        entry = _pending_fetches.get(key)
        if entry is None or entry[0].done():
            task = asyncio.create_task(_do_fetch_chunk_network(client, chat_id, msg_id, fetch_off, limit, key, expected_len))
            entry = [task, 0]
            _pending_fetches[key] = entry
        entry[1] += 1
        task = entry[0]

    try:
        # shield: this waiter being cancelled must not cancel the shared fetch
        return await asyncio.shield(task)
    except asyncio.CancelledError:
        raise
    except Exception:
        return None
    finally:
        async with _fetch_dedup_lock:
            entry[1] -= 1
            if entry[1] <= 0:
                if _pending_fetches.get(key) is entry:
                    _pending_fetches.pop(key, None)
                if not task.done():
                    task.cancel()
            elif task.done() and _pending_fetches.get(key) is entry:
                _pending_fetches.pop(key, None)

async def _do_fetch_chunk_network(client: Client, chat_id: int, msg_id: int, fetch_off: int, limit: int, key: Tuple[int, int, int], expected_len: Optional[int] = None) -> Optional[bytes]:
    # Another pipeline/hedge may have cached this chunk after our caller
    # checked: never fetch the same bytes twice when they are in RAM.
    cached = _cache_get(key)
    if cached is not None and (expected_len is None or len(cached) >= expected_len):
        return cached[:expected_len] if expected_len is not None and len(cached) > expected_len else cached
    await _acquire_global_fetch_budget()
    try:
        # Re-check after waiting for a slot: the winner may have cached
        # the chunk while this fetch queued behind the global budget.
        cached = _cache_get(key)
        if cached is not None and (expected_len is None or len(cached) >= expected_len):
            return cached[:expected_len] if expected_len is not None and len(cached) > expected_len else cached
        file_id_obj = await _resolve_file_id(client, chat_id, msg_id)
        if not file_id_obj:
            return None
        chunk = await _fetch_chunk_bytes(client, chat_id, msg_id, file_id_obj, fetch_off, limit, expected_len)
        if chunk and expected_len is not None and len(chunk) < expected_len:
            return None
        if chunk and expected_len is not None and len(chunk) > expected_len:
            chunk = chunk[:expected_len]
        if chunk:
            _cache_put(key, chunk)
            if _disk_cache_dir and _disk_cache_max_mb != 0:
                _save_chunk_to_disk(chat_id, msg_id, fetch_off, limit, chunk)
        return chunk
    except asyncio.CancelledError:
        raise
    except Exception as e:
        print(f"[ChunkFetch] Error fetching chunk {key}: {e}")
        return None
    finally:
        _release_global_fetch_budget()

def _stream_is_abandoned(session, now: float, completed_count: int = 0) -> bool:
    if getattr(session, "_is_reading", False) or getattr(session, "_closed", False):
        return False
    if session.bytes_read <= 0 or session.bytes_read > _ABANDONED_MAX_DELIVERED_BYTES:
        return False
    if now - session._created_at < _ABANDONED_MIN_AGE_SEC:
        return False
    if now - session._last_active < _ABANDONED_IDLE_SEC:
        return False
    deque_chunks = (session.chunk_deque_bytes + (1024 * 1024) - 1) // (1024 * 1024)
    buffered = session.queue.qsize() + completed_count + deque_chunks + (1 if session.current_partial else 0)
    return buffered >= max(1, session.window_chunks - 1)

class VirtualStreamSession:
    def __init__(self, client: Client, chat_id: int, parts: List[Dict[str, Any]], start_byte: int, end_byte: int, stream_id: str = "", is_probe: bool = False, client_key: str = ""):
        self.stream_id = stream_id or str(uuid.uuid4())
        self.client = client
        self.chat_id = chat_id
        self.is_probe = bool(is_probe)
        self.client_key = str(client_key or "")
        # Dynamically sort parts by partNumber and compute cumStart from sizeBytes reliably
        sorted_parts = sorted(parts, key=lambda p: int(p.get("partNumber", 1)))
        running_cum = 0
        computed = []
        for p in sorted_parts:
            p_size = int(p.get("sizeBytes") or p.get("size", 0))
            computed.append({
                "messageId": int(p.get("messageId") or p.get("message_id")),
                "partNumber": int(p.get("partNumber", 1)),
                "sizeBytes": p_size,
                "cumStart": running_cum
            })
            running_cum += p_size
        self.parts = computed
        self.start_byte = start_byte
        self.end_byte = end_byte
        self.total_to_read = max(0, end_byte - start_byte + 1)
        self.bytes_read = 0
        self.chunk_deque: deque = deque()
        self.chunk_deque_bytes: int = 0
        self.current_partial: Optional[bytes] = None
        self.current_partial_offset: int = 0
        # Pipeline window (in 1 MiB chunks): probes capped at 2; 32-bit
        # baseline 4-6 and 64-bit baseline 48-128 as before. But the
        # window must also leave room for every configured worker to run:
        # flow control counts queue + completed + deque + active tasks
        # against it, so the old 6-chunk 32-bit cap starved 6 workers
        # down to ~4 concurrent fetches (measured 27 Dec 2026). The
        # window therefore grows to sessions + 6 chunks, capped by the
        # user's Buffer Pipe setting; the pre-existing baseline is never
        # reduced. Still fully byte-bounded: 6 sessions -> 12 MiB,
        # 8 sessions -> 14 MiB maximum on 32-bit.
        # Snapshot the session count with the window so a settings
        # change never reshapes a running pipeline mid-flight.
        self.session_count = _stream_session_count
        if self.is_probe:
            q_size = 2
        elif IS_32BIT:
            baseline = max(4, min(6, _buffer_pipeline_mb))
            q_size = max(baseline, min(_buffer_pipeline_mb, self.session_count + 6))
        else:
            baseline = max(24, min(128, max(48, _buffer_pipeline_mb)))
            q_size = max(baseline, min(_buffer_pipeline_mb, self.session_count + 6))
        self.window_chunks = q_size
        self.queue: asyncio.Queue = asyncio.Queue(maxsize=q_size)
        self._closed = False
        self._eof = False
        self._is_reading = False
        # Phase 0 instrumentation (no behaviour change): stall/first-byte/end-reason stats
        self._created_at = time.time()
        self._first_byte_ms: Optional[int] = None
        self._stall_count = 0
        self._stall_total_ms = 0
        self._end_reason = "open"
        self._last_active = time.time()
        self.tasks = self._plan_tasks()
        self.prefetch_task: Optional[asyncio.Task] = None
        self.active_tasks: Set[asyncio.Task] = set()
        self.in_flight_keys: Set[Tuple[int, int, int]] = set()
        _log_stream(f"Stream[{self.stream_id[:8]}]: Init chat={chat_id}, parts_count={len(self.parts)}, range={start_byte}-{end_byte} ({(self.total_to_read)/(1024*1024):.2f}MB), total_tasks={len(self.tasks)}, buffer_mb={q_size if self.is_probe else _buffer_pipeline_mb}, sessions={self.session_count}, window_chunks={self.window_chunks}, is_32bit={IS_32BIT}, is_probe={self.is_probe}")
        if self.tasks:
            _log_stream(f"Stream[{self.stream_id[:8]}]: Task[0] msg_id={self.tasks[0]['msg_id']}, off={self.tasks[0]['fetch_off']}, slice={self.tasks[0]['s_start']}-{self.tasks[0]['s_end']}")

    def _plan_tasks(self) -> List[Dict[str, Any]]:
        CHUNK_SIZE = 1024 * 1024 # 1 MB MTProto chunk
        pos = self.start_byte
        end = self.end_byte
        tasks = []

        for p in self.parts:
            part_size = int(p.get("sizeBytes", 0))
            cum_start = int(p.get("cumStart", 0))
            cum_end = cum_start + part_size - 1

            if cum_end < pos:
                continue
            if cum_start > end:
                break

            local_start = max(pos, cum_start) - cum_start
            local_end = min(end, cum_end) - cum_start
            msg_id = int(p.get("messageId", 0))

            offset = local_start - (local_start % CHUNK_SIZE)
            first_part_cut = local_start - offset
            last_part_cut = (local_end % CHUNK_SIZE) + 1
            part_count = math.ceil((local_end + 1) / CHUNK_SIZE) - (offset // CHUNK_SIZE)

            for i in range(part_count):
                fetch_off = offset + (i * CHUNK_SIZE)
                if fetch_off >= part_size:
                    break
                curr_idx = i + 1
                if part_count == 1:
                    s_start = first_part_cut
                    s_end = last_part_cut
                elif curr_idx == 1:
                    s_start = first_part_cut
                    s_end = CHUNK_SIZE
                elif curr_idx == part_count:
                    s_start = 0
                    s_end = last_part_cut
                else:
                    s_start = 0
                    s_end = CHUNK_SIZE

                tasks.append({
                    "msg_id": msg_id,
                    "fetch_off": fetch_off,
                    "limit": CHUNK_SIZE,
                    "s_start": s_start,
                    "s_end": s_end,
                    # Full expected chunk length (last chunk of a part is legitimately
                    # short); used to reject truncated chunks before they are cached.
                    "expected_len": min(CHUNK_SIZE, part_size - fetch_off)
                })

            pos = cum_end + 1
            if pos > end:
                break

        return tasks

    def start_prefetch(self):
        if not self._closed and self.prefetch_task is None:
            self.prefetch_task = asyncio.create_task(self._prefetch_loop())

    async def _fetch_task_slice(self, t_info: Dict[str, Any], force_network: bool = False) -> Optional[bytes]:
        msg_id = t_info["msg_id"]
        fetch_off = t_info["fetch_off"]
        limit = t_info["limit"]
        s_start = t_info["s_start"]
        s_end = t_info["s_end"]
        key = (self.chat_id, msg_id, fetch_off)
        self.in_flight_keys.add(key)
        try:
            raw_chunk = await _get_or_fetch_chunk(self.client, self.chat_id, msg_id, fetch_off, limit, t_info.get("expected_len"), force_network=force_network)
            if raw_chunk is None:
                return None

            chunk_len = len(raw_chunk)
            if chunk_len < s_end:
                _log_stream(f"HOLE: Stream[{self.stream_id[:8]}] msg={msg_id} off={fetch_off} chunk_len={chunk_len} needed_slice_end={s_end}", "W")
            if s_start >= chunk_len:
                return b""
            end_idx = min(chunk_len, s_end) if s_end is not None else chunk_len
            return raw_chunk[s_start:end_idx]
        finally:
            self.in_flight_keys.discard(key)

    async def _prefetch_loop(self):
        try:
            # Pre-resolve part 1 message file_id cleanly so chunk 0 begins downloading with 0ms delay
            if self.tasks:
                first_msg_id = self.tasks[0]["msg_id"]
                await _resolve_file_id(self.client, self.chat_id, first_msg_id)

            total_tasks = len(self.tasks)
            if total_tasks == 0:
                await self.queue.put(None)
                return

            if self.is_probe:
                # Probes only need Chunk 0 upfront for instantaneous header / cues demuxing.
                # Never speculatively pipeline background tasks for probes so 100% bandwidth remains dedicated to playback.
                t0_info = self.tasks[0]
                slice0 = await self._fetch_task_slice(t0_info)
                if self._closed:
                    return
                if slice0 is not None and len(slice0) > 0:
                    _log_stream(f"Stream[{self.stream_id[:8]}]: First chunk fetched from TG ({len(slice0)} bytes)")
                    await self.queue.put(slice0)

                if total_tasks <= 1:
                    await self.queue.put(None)
                    return

                # For multi-chunk probes, fetch sequentially ONLY on-demand when the player consumes data
                for t_idx in range(1, total_tasks):
                    if self._closed:
                        break
                    while (self.queue.qsize() > 0 or self.chunk_deque_bytes > 0) and not self._closed:
                        await asyncio.sleep(0.04)
                    if self._closed:
                        break
                    slice_n = await self._fetch_task_slice(self.tasks[t_idx])
                    if self._closed:
                        break
                    if slice_n:
                        await self.queue.put(slice_n)
                    else:
                        break
                await self.queue.put(None)
                return

            # Fast-Start Cushion: Fetch Chunk 0 first, and on 32-bit immediately pipeline Chunk 1
            # so the player starts with a guaranteed cushion and never drains queue to 0
            t0_info = self.tasks[0]
            slice0 = await self._fetch_task_slice(t0_info)
            if self._closed:
                return
            if slice0 is not None and len(slice0) > 0:
                _log_stream(f"Stream[{self.stream_id[:8]}]: First chunk fetched from TG ({len(slice0)} bytes)")
                await self.queue.put(slice0)
                next_seq_to_emit = 1
            else:
                next_seq_to_emit = 0

            # Fast-Start Cushion: eagerly fetch Chunk 1 alongside Chunk 0 so queue always has >= 2MB head start
            if next_seq_to_emit == 1 and total_tasks > 1 and not self._closed:
                t1_info = self.tasks[1]
                t1_task = asyncio.create_task(self._fetch_task_slice(t1_info))
                # Wait briefly (up to 1.2s) for Chunk 1 to form cushion, but don't block player if it takes longer
                try:
                    slice1 = await asyncio.wait_for(asyncio.shield(t1_task), timeout=1.2)
                    if slice1:
                        await self.queue.put(slice1)
                        next_seq_to_emit = 2
                except (asyncio.TimeoutError, Exception):
                    pass

            # Worker concurrency = configured session count (default 6),
            # snapshotted with the pipeline window at stream creation:
            # a settings change applies to new streams, never reshapes
            # a running pipeline mid-flight.
            MAX_IN_FLIGHT = self.session_count
            next_task_idx = next_seq_to_emit
            completed_chunks: Dict[int, bytes] = {}
            # task -> {idx, started, hedge}. A hedged head chunk has two
            # entries with the same idx racing; first success wins.
            active_tasks_map: Dict[asyncio.Task, Dict[str, Any]] = {}
            task_retries: Dict[int, int] = {}
            hedged_task_idxs: Set[int] = set()
            # Fixed threshold, deliberately above normal chunk latency:
            # measured median 2.46s / p90 3.80s, so the old 2.75s hedged
            # roughly every third chunk (38 starts, 13 wins) and wasted
            # bandwidth on duplicates during a deficit. 4.5s keeps the
            # hedge for genuine tail cases only.
            HEDGE_AFTER_SEC = 4.5

            def _track(task: asyncio.Task, idx: int, hedge: bool = False):
                self.active_tasks.add(task)
                active_tasks_map[task] = {"idx": idx, "started": time.time(), "hedge": hedge}

            # If t1_task is still in flight from cushion attempt, attach it
            if 't1_task' in locals() and not t1_task.done() and next_seq_to_emit == 1:
                _track(t1_task, 1)
                next_task_idx = 2

            while (next_seq_to_emit < total_tasks) and not self._closed:
                # Flow control & Abandoned stream check:
                # Only check idle timeout if the player is NOT currently inside read_bytes
                idle_sec = time.time() - self._last_active
                if not getattr(self, "_is_reading", False):
                    if _stream_is_abandoned(self, time.time(), len(completed_chunks)):
                        _log_stream(f"Stream[{self.stream_id[:8]}]: Abandoned stream kill (delivered={self.bytes_read / (1024*1024):.2f}MB, queue={self.queue.qsize()}/{self.window_chunks}, idle={idle_sec:.1f}s). Terminating orphan pipeline.", "W")
                        self._end_reason = "abandoned_kill"
                        self._closed = True
                        break
                    # 10 minutes, not 60s: pausing a movie is normal, and a
                    # paused stream holds only its bounded buffer window.
                    # Killing at 60s forced a truncated resume.
                    if (self.queue.qsize() > 0 or len(completed_chunks) > 0) and idle_sec > 600.0:
                        _log_stream(f"Stream[{self.stream_id[:8]}]: Abandoned stream detected ({idle_sec:.1f}s without player reads while data waiting). Terminating background prefetch.", "I")
                        self._end_reason = "idle_kill"
                        self._closed = True
                        break
                    elif idle_sec > 660.0:
                        _log_stream(f"Stream[{self.stream_id[:8]}]: Idle timeout ({idle_sec:.1f}s without player reads). Terminating stream.", "I")
                        self._end_reason = "idle_kill"
                        self._closed = True
                        break

                effective_max_in_flight = MAX_IN_FLIGHT

                # 1. Fill available worker slots up to effective_max_in_flight
                while next_task_idx < total_tasks and len(active_tasks_map) < effective_max_in_flight and not self._closed:
                    # Flow control (byte-based window): queue + completed + deque +
                    # partial must stay within the pipeline limit. The deque was
                    # previously uncounted, so buffered RAM could grow unbounded.
                    deque_chunks = (self.chunk_deque_bytes + (1024 * 1024) - 1) // (1024 * 1024)
                    buffered_chunks = self.queue.qsize() + len(completed_chunks) + deque_chunks + len(active_tasks_map) + (1 if self.current_partial else 0)
                    if buffered_chunks >= self.window_chunks:
                        break
                    t_idx = next_task_idx
                    t_info = self.tasks[t_idx]
                    next_task_idx += 1
                    task = asyncio.create_task(self._fetch_task_slice(t_info))
                    _track(task, t_idx)

                if not active_tasks_map:
                    if next_seq_to_emit < total_tasks:
                        # Queue is full, yield briefly to let player consume
                        await asyncio.sleep(0.08)
                        continue
                    break

                # 2. Wait for ANY task to complete (Sliding Window out-of-order).
                # Short timeout so the head-of-line hedge check below runs
                # even when nothing completes.
                done, _ = await asyncio.wait(active_tasks_map.keys(), timeout=0.25, return_when=asyncio.FIRST_COMPLETED)

                # Hedged head chunk: if the chunk blocking emit has been in
                # flight >4.5s while the player has nothing buffered, race
                # a duplicate fetch on another session (pool has a dedicated
                # extra token for this). Only the head chunk, once per chunk:
                # hedging everything would waste bandwidth in a deficit.
                if (not self._closed
                        and next_seq_to_emit not in completed_chunks
                        and next_seq_to_emit not in hedged_task_idxs
                        and self.queue.qsize() == 0
                        and self.chunk_deque_bytes == 0):
                    head_entries = [info for info in active_tasks_map.values() if info["idx"] == next_seq_to_emit]
                    if len(head_entries) == 1:
                        head_age = time.time() - head_entries[0]["started"]
                        if head_age > HEDGE_AFTER_SEC:
                            hedged_task_idxs.add(next_seq_to_emit)
                            hedge_task = asyncio.create_task(
                                self._fetch_task_slice(self.tasks[next_seq_to_emit], force_network=True))
                            _track(hedge_task, next_seq_to_emit, hedge=True)
                            _log_stream(f"HEDGE: Stream[{self.stream_id[:8]}] task {next_seq_to_emit} stuck {head_age:.1f}s at head, duplicate fetch started", "W")

                for done_task in done:
                    done_info = active_tasks_map.pop(done_task, None)
                    self.active_tasks.discard(done_task)
                    if done_info is None:
                        continue
                    t_idx = done_info["idx"]
                    was_hedge = done_info["hedge"]

                    try:
                        chunk_data = done_task.result()
                    except asyncio.CancelledError:
                        if self._closed:
                            break
                        # A cancelled fetch must not leave a permanent hole at
                        # next_seq_to_emit: fall through to the retry path below.
                        _log_stream(f"HOLE: Stream[{self.stream_id[:8]}] task {t_idx} fetch cancelled, retrying", "W")
                        chunk_data = None
                    except Exception as e:
                        print(f"[VirtualStreamSession] Exception in task {t_idx}: {e}", flush=True)
                        chunk_data = None

                    # Sibling = the other racer for the same chunk (hedge pair)
                    siblings = [t for t, info in active_tasks_map.items() if info["idx"] == t_idx]
                    if chunk_data is not None:
                        if t_idx not in completed_chunks:
                            completed_chunks[t_idx] = chunk_data
                            if siblings or was_hedge:
                                _log_stream(f"HEDGE: Stream[{self.stream_id[:8]}] task {t_idx} {'hedge won' if was_hedge else 'original won, hedge cancelled'} after {time.time() - done_info['started']:.1f}s", "W")
                            if len(chunk_data) > 0 and ((t_idx + 1) % 10 == 0 or (t_idx + 1) == total_tasks):
                                _log_stream(f"Stream[{self.stream_id[:8]}]: Prefetched task {t_idx+1}/{total_tasks} (queue={self.queue.qsize()}, buffered={len(completed_chunks)})")
                        # Loser(s) must not double-emit or keep burning a
                        # session: cancel them; waiter-refcounting keeps any
                        # shared fetch alive for other streams.
                        for sib in siblings:
                            active_tasks_map.pop(sib, None)
                            self.active_tasks.discard(sib)
                            sib.cancel()
                    elif siblings:
                        # One racer failed but the other is still in flight:
                        # wait for it instead of consuming a retry.
                        _log_stream(f"HEDGE: Stream[{self.stream_id[:8]}] task {t_idx} {'hedge' if was_hedge else 'original'} failed, waiting for sibling", "W")
                    else:
                        # Resilient Retry
                        curr_retries = task_retries.get(t_idx, 0) + 1
                        task_retries[t_idx] = curr_retries
                        if curr_retries <= 3 and not self._closed:
                            print(f"[VirtualStreamSession] Task {t_idx} returned None, retry {curr_retries}/3...", flush=True)
                            retry_task = asyncio.create_task(self._fetch_task_slice(self.tasks[t_idx]))
                            _track(retry_task, t_idx)
                        else:
                            print(f"[VirtualStreamSession] Task {t_idx} exhausted retries, stopping stream", flush=True)
                            self._end_reason = "backend_eof"
                            self._closed = True
                            break

                # 3. Deliver contiguous completed chunks in strict sequential order
                while next_seq_to_emit in completed_chunks:
                    chunk_to_emit = completed_chunks.pop(next_seq_to_emit)
                    if len(chunk_to_emit) > 0:
                        await self.queue.put(chunk_to_emit)
                    next_seq_to_emit += 1

        except asyncio.CancelledError:
            pass
        except Exception as e:
            print(f"[VirtualStreamSession] prefetch loop error: {e}", flush=True)
            traceback.print_exc()
        finally:
            for t in list(self.active_tasks):
                if not t.done():
                    t.cancel()
            self.active_tasks.clear()
            await self.queue.put(None)

    def _drain_queue_into_deque(self, max_deque_bytes: int):
        # Move at most enough queued chunks to cover one read (+1 chunk slack).
        # Draining the whole queue here is what made chunk_deque unbounded:
        # queue refilled while the deque kept growing whenever download
        # outran playback.
        while not self.queue.empty() and self.chunk_deque_bytes < max_deque_bytes:
            item = self.queue.get_nowait()
            if item is None:
                self._eof = True
                break
            if item:
                self.chunk_deque.append(item)
                self.chunk_deque_bytes += len(item)

    async def read_bytes(self, max_bytes: int) -> bytes:
        self._is_reading = True
        self._last_active = time.time()
        try:
            if self.bytes_read == 0 and not getattr(self, "_has_logged_first_read", False):
                self._has_logged_first_read = True
                _log_stream(f"Stream[{self.stream_id[:8]}]: First read_bytes from player (max_bytes={max_bytes})")

            # Drain only enough queued items to cover this read (+1 chunk slack)
            drain_limit = max_bytes + (1024 * 1024)
            self._drain_queue_into_deque(drain_limit)

            # If buffer is empty and stream is active, wait for the incoming chunk
            if not self.chunk_deque and self.current_partial is None and not self._closed and not self._eof:
                t_wait = time.time()
                try:
                    item = await asyncio.wait_for(self.queue.get(), timeout=25.0)
                    wait_ms = int((time.time() - t_wait) * 1000)
                    if wait_ms > 1000:
                        self._stall_count += 1
                        self._stall_total_ms += wait_ms
                    self._last_active = time.time()
                    if item is None:
                        self._eof = True
                    elif item:
                        self.chunk_deque.append(item)
                        self.chunk_deque_bytes += len(item)
                        # Drain any additional items that completed in the meantime,
                        # still bounded by this read's drain limit
                        self._drain_queue_into_deque(drain_limit)
                except asyncio.TimeoutError:
                    self._stall_count += 1
                    self._stall_total_ms += int((time.time() - t_wait) * 1000)
                    _log_stream(f"Stream[{self.stream_id[:8]}]: Temporary queue wait timeout", level="W")
                    if self.prefetch_task and self.prefetch_task.done():
                        self._eof = True

            if not self.chunk_deque and self.current_partial is None:
                return b""

            parts = []
            collected = 0

            # First consume leftover from previous partial chunk
            if self.current_partial is not None:
                rem = len(self.current_partial) - self.current_partial_offset
                if rem <= (max_bytes - collected):
                    parts.append(self.current_partial[self.current_partial_offset:])
                    collected += rem
                    self.current_partial = None
                    self.current_partial_offset = 0
                else:
                    take = max_bytes - collected
                    parts.append(self.current_partial[self.current_partial_offset:self.current_partial_offset + take])
                    self.current_partial_offset += take
                    collected += take
                    self.bytes_read += collected
                    if self._first_byte_ms is None and collected > 0:
                        self._first_byte_ms = int((time.time() - self._created_at) * 1000)
                    return parts[0] if len(parts) == 1 else b"".join(parts)

            # Pull whole or partial chunks from deque without memmove
            while self.chunk_deque and collected < max_bytes:
                head = self.chunk_deque[0]
                needed = max_bytes - collected
                if len(head) <= needed:
                    parts.append(self.chunk_deque.popleft())
                    self.chunk_deque_bytes -= len(head)
                    collected += len(head)
                else:
                    parts.append(head[:needed])
                    self.current_partial = self.chunk_deque.popleft()
                    self.chunk_deque_bytes -= len(head)
                    self.current_partial_offset = needed
                    collected += needed
                    break

            self.bytes_read += collected
            if self._first_byte_ms is None and collected > 0:
                self._first_byte_ms = int((time.time() - self._created_at) * 1000)
            return parts[0] if len(parts) == 1 else b"".join(parts)
        finally:
            self._is_reading = False
            self._last_active = time.time()

    def close(self):
        if not self._closed:
            self._closed = True
            self._eof = True
            try:
                loop = _ensure_event_loop()
                if loop.is_running():
                    loop.call_soon_threadsafe(self._do_close_loop_safe)
                else:
                    self._do_close_loop_safe()
            except Exception as e:
                print(f"[VirtualStreamSession.close] Error: {e}", flush=True)

    def _do_close_loop_safe(self):
        try:
            pct = (self.bytes_read * 100 / max(1, self.total_to_read))
            end_reason = self._end_reason
            if end_reason == "open":
                end_reason = "complete" if self.bytes_read >= self.total_to_read else "client_disconnect"
            duration_ms = int((time.time() - self._created_at) * 1000)
            _log_stream(f"Stream[{self.stream_id[:8]}]: Closed. Delivered {self.bytes_read / (1024*1024):.2f} MB of {self.total_to_read / (1024*1024):.2f} MB ({pct:.1f}%) promised={self.total_to_read} delivered={self.bytes_read} duration={duration_ms}ms first_byte={self._first_byte_ms}ms stalls={self._stall_count}/{self._stall_total_ms}ms end_reason={end_reason} deque_chunks={len(self.chunk_deque)} deque_bytes={self.chunk_deque_bytes} queue={self.queue.qsize()}")
            self._closed = True
            self._eof = True
            if self.prefetch_task and not self.prefetch_task.done():
                self.prefetch_task.cancel()
            for t in list(self.active_tasks):
                if not t.done():
                    t.cancel()
            self.active_tasks.clear()
            self.chunk_deque.clear()
            self.chunk_deque_bytes = 0
            self.current_partial = None
            self.current_partial_offset = 0
            while not self.queue.empty():
                try:
                    self.queue.get_nowait()
                except Exception:
                    break
            try:
                self.queue.put_nowait(None)
            except Exception:
                pass

            # Shared chunk fetches are waiter-refcounted: cancelling this stream's
            # own tasks above drops its waiter refs, and a fetch is only cancelled
            # when its last waiter goes away. Never pop/cancel _pending_fetches here,
            # another stream may be waiting on the same chunk.
            self.in_flight_keys.clear()
        except Exception as e:
            print(f"[VirtualStreamSession._do_close_loop_safe] Error: {e}", flush=True)

def create_stream(api_id: int, api_hash: str, session_str: str, chat_id: int, parts_json: str, start_byte: int, end_byte: int, is_probe: bool = False, client_key: str = "") -> str:
    """
    Initializes a virtual byte stream with concurrent pre-buffering and returns a unique stream_id.
    Supports concurrent HTTP 206 range requests (header demuxing, cues indexing, and playback).
    """
    global _active_streams

    async def _async_create():
        now = time.time()
        # Evict abandoned orphans quickly; genuinely paused playback
        # keeps the same 10-minute protection as the prefetch loop.
        expired = [sid for sid, s in list(_active_streams.items())
                   if _stream_is_abandoned(s, now)
                   or (not getattr(s, "_is_reading", False) and now - s._last_active > 660.0)]
        for sid in expired:
            s = _active_streams.pop(sid, None)
            if s:
                _log_stream(f"Stream[{sid[:8]}]: Evicted stale stream due to {now - s._last_active:.1f}s inactivity")
                s.close()

        parts = json.loads(parts_json)
        client = await _get_connected_stream_client(api_id, api_hash, session_str)
        # Ensure channel peer access hash is resolved in Pyrogram's memory cache before tasks start
        await _ensure_channel_peer(client, int(chat_id))

        stream_id = str(uuid.uuid4())
        _log_stream(f"create_stream: id={stream_id[:8]}, chat={chat_id}, range={start_byte}-{end_byte} ({(end_byte - start_byte + 1)/(1024*1024):.2f}MB), parts={len(parts)}, is_probe={bool(is_probe)}")
        session = VirtualStreamSession(client, int(chat_id), parts, int(start_byte), int(end_byte), stream_id=stream_id, is_probe=bool(is_probe), client_key=str(client_key or ""))
        # Single playback pipeline per client, enforced here in the event
        # loop so racing HTTP requests cannot both survive: a new
        # non-probe stream closes every earlier non-probe stream from the
        # same client. Sequential range players (Infuse) otherwise leave
        # orphan pipelines prefetching against the same pool tokens.
        # No await between this check and registration, so it is atomic
        # with respect to other create_stream coroutines. Probes are
        # exempt and never supersede playback.
        if not session.is_probe and session.client_key:
            for old_id, old in list(_active_streams.items()):
                if (old_id != stream_id and not getattr(old, "is_probe", False)
                        and getattr(old, "client_key", "") == session.client_key):
                    _log_stream(f"Stream[{old_id[:8]}]: Superseded by new playback stream {stream_id[:8]} from same client, closing orphan pipeline", "W")
                    _active_streams.pop(old_id, None)
                    old._end_reason = "superseded"
                    old._do_close_loop_safe()
        _active_streams[stream_id] = session
        session.start_prefetch()
        return stream_id

    try:
        return run_async(_async_create(), timeout=35)
    except Exception as e:
        tb = traceback.format_exc()
        _log_stream(f"Error creating stream: {e}\n{tb}", level="E")
        print(f"[create_stream] Error creating stream: {e}", flush=True)
        if "AUTH_KEY_UNREGISTERED" in str(e) or "SESSION_REVOKED" in str(e):
            raise RuntimeError(f"AUTH_KEY_UNREGISTERED: Telegram session expired: {e}")
        return ""

def read_stream_chunk(stream_id: str, max_bytes: int = 2097152) -> bytes:
    """
    Reads the next slice of bytes from pre-buffered queue for the given stream_id synchronously.
    Returns bytes or empty bytes(0) when finished. Matches 1MB MTProto chunking.
    """
    global _active_streams
    session = _active_streams.get(stream_id)
    if not session:
        return b""

    try:
        return run_async(session.read_bytes(int(max_bytes)), timeout=40)
    except Exception as e:
        _log_stream(f"Error reading chunk for stream {stream_id[:8]}: {e}", level="E")
        traceback.print_exc()
        return b""

def close_stream(stream_id: str, is_seek: bool = False):
    """
    Closes and cancels an active stream session and cleans up its prefetch buffer synchronously.
    Preserves MTProto media session TCP sockets across seeks so subsequent range requests start instantly.
    """
    global _active_streams
    session = _active_streams.pop(stream_id, None)
    if session:
        _log_stream(f"close_stream: called for {stream_id[:8]} (is_seek={bool(is_seek)})")
        async def _async_close():
            session._do_close_loop_safe()
        try:
            run_async(_async_close(), timeout=3)
        except Exception as e:
            _log_stream(f"Notice closing stream {stream_id[:8]}: {e}", "W")

def check_dead_messages(api_id: int, api_hash: str, session_str: str, chat_id: int, message_ids_json: str) -> str:
    """
    Checks whether the specified message IDs in a channel still exist and contain media on Telegram.
    Returns JSON string with 'dead_ids' and 'alive_ids'.
    """
    async def _async_check():
        client = await _get_connected_stream_client(api_id, api_hash, session_str)
        peer = await _ensure_channel_peer(client, int(chat_id))

        try:
            raw_ids = json.loads(message_ids_json)
            msg_ids = [int(x) for x in raw_ids if int(x) > 0]
        except Exception as e:
            return json.dumps({"status": "error", "error": f"Invalid IDs: {e}", "dead_ids": [], "alive_ids": []})

        if not msg_ids:
            return json.dumps({"status": "ok", "dead_ids": [], "alive_ids": []})

        dead_ids = []
        alive_ids = []

        # Batch in chunks of 100 messages (Pyrogram limit per RPC call)
        batch_size = 100
        for i in range(0, len(msg_ids), batch_size):
            batch = msg_ids[i:i + batch_size]
            try:
                messages = await client.get_messages(peer, batch)
                if not isinstance(messages, list):
                    messages = [messages]

                for idx, m in enumerate(messages):
                    orig_id = batch[idx] if idx < len(batch) else (getattr(m, "id", None) or 0)
                    if m is None or getattr(m, "empty", False):
                        dead_ids.append(orig_id)
                    else:
                        has_media = bool(getattr(m, "video", None) or getattr(m, "document", None) or getattr(m, "audio", None) or getattr(m, "media", None))
                        if not has_media:
                            dead_ids.append(orig_id)
                        else:
                            alive_ids.append(orig_id)
            except Exception as e:
                print(f"Error checking message batch {batch} in chat {chat_id}: {e}", flush=True)

        return json.dumps({
            "status": "ok",
            "dead_ids": dead_ids,
            "alive_ids": alive_ids
        })

    try:
        return run_async(_async_check(), timeout=45)
    except Exception as e:
        print(f"Error checking dead messages: {e}", flush=True)
        return json.dumps({"status": "error", "error": str(e), "dead_ids": [], "alive_ids": []})


def _parse_backup_target_chat(chat_val: str):
    c = str(chat_val).strip()
    if not c or c.lower() in ("me", "self", "saved", "saved messages", "null"):
        return "me"

    # Handle private channel message links: t.me/c/1234567890/...
    c_match = re.search(r"t\.me/c/(\d+)", c)
    if c_match:
        return int(f"-100{c_match.group(1)}")

    if "t.me/" in c:
        c = c.split("t.me/")[-1].replace("+", "").replace("/", "").strip()
        if not c.startswith("@") and not c.startswith("-100") and not c.isdigit():
            c = "@" + c

    # Normalize numeric channel IDs
    if c.startswith("-100") and c[4:].isdigit():
        return int(c)
    elif c.startswith("-") and c[1:].isdigit():
        bare = c[1:]
        return int(f"-100{bare}" if not bare.startswith("100") else c)
    elif c.isdigit():
        return int(f"-{c}" if c.startswith("100") else f"-100{c}")

    try:
        return int(c)
    except ValueError:
        return c


def upload_backup_file(api_id: int, api_hash: str, session_str: str, file_path: str, caption: str = "#NoxMediaBackup", destination: str = "me") -> str:
    """Uploads a backup JSON file to Telegram Saved Messages or target chat, cleaning up older backup files."""
    async def _async_upload():
        client = await _get_connected_stream_client(int(api_id), str(api_hash), str(session_str))
        target_chat = _parse_backup_target_chat(destination)
        if target_chat != "me":
            if isinstance(target_chat, int):
                target_chat = await _ensure_channel_peer(client, target_chat)
            else:
                try:
                    c = await client.get_chat(target_chat)
                    if c:
                        target_chat = c.id
                except Exception as ex:
                    _log_stream(f"Notice resolving backup target chat {target_chat}: {ex}", "W")

        # 1. Clean up older backup messages to keep target chat tidy
        try:
            old_ids = []
            async for m in client.search_messages(target_chat, query="#NoxMediaBackup", limit=10):
                if m and getattr(m, "id", None):
                    old_ids.append(m.id)
            if old_ids:
                await client.delete_messages(target_chat, old_ids)
                _log_stream(f"Purged {len(old_ids)} older backup message(s) from {target_chat}")
        except Exception as e:
            _log_stream(f"Notice cleaning older backups: {e}", "W")

        # Ensure client.me is initialized so Pyrogram's send_document/save_file does not fail with 'NoneType' object has no attribute 'is_premium'
        if getattr(client, "me", None) is None:
            try:
                client.me = await client.get_me()
            except Exception:
                pass
            if getattr(client, "me", None) is None:
                class _FallbackMe:
                    id = 0
                    is_premium = False
                client.me = _FallbackMe()

        # 2. Send the document
        sent = await client.send_document(
            chat_id=target_chat,
            document=file_path,
            caption=caption
        )
        return json.dumps({
            "status": "success",
            "message_id": sent.id,
            "chat": str(target_chat)
        })

    try:
        return run_async(_async_upload(), timeout=60)
    except Exception as e:
        _log_stream(f"Error uploading backup to Telegram: {e}", "E")
        return json.dumps({"status": "error", "error": str(e)})


def upload_logs_to_telegram(api_id: int, api_hash: str, session_str: str, file_path: str, caption: str = "#NoxMediaLogs", destination: str = "me") -> str:
    """Uploads a diagnostic log text file directly to Telegram Saved Messages ('me') or target chat."""
    async def _async_upload_logs():
        client = await _get_connected_stream_client(int(api_id), str(api_hash), str(session_str))
        target_chat = _parse_backup_target_chat(destination)
        if target_chat != "me":
            if isinstance(target_chat, int):
                target_chat = await _ensure_channel_peer(client, target_chat)
            else:
                try:
                    c = await client.get_chat(target_chat)
                    if c:
                        target_chat = c.id
                except Exception as ex:
                    _log_stream(f"Notice resolving logs target chat {target_chat}: {ex}", "W")

        # Ensure client.me is initialized so Pyrogram's send_document/save_file does not fail with 'NoneType' object has no attribute 'is_premium'
        if getattr(client, "me", None) is None:
            try:
                client.me = await client.get_me()
            except Exception:
                pass
            if getattr(client, "me", None) is None:
                class _FallbackMe:
                    id = 0
                    is_premium = False
                client.me = _FallbackMe()

        sent = await client.send_document(
            chat_id=target_chat,
            document=file_path,
            caption=caption[:1024]
        )
        _log_stream(f"Diagnostic logs exported to Telegram ({target_chat}): message_id={sent.id}")
        return json.dumps({
            "status": "success",
            "message_id": sent.id,
            "chat": str(target_chat)
        })

    try:
        return run_async(_async_upload_logs(), timeout=60)
    except Exception as e:
        _log_stream(f"Error exporting logs to Telegram: {e}", "E")
        return json.dumps({"status": "error", "error": str(e)})


def fetch_latest_backup_file(api_id: int, api_hash: str, session_str: str, target_download_path: str, source: str = "me", min_timestamp: int = 0) -> str:
    """Finds and downloads the latest #NoxMediaBackup JSON file from Saved Messages or target chat."""
    async def _async_fetch():
        client = await _get_connected_stream_client(int(api_id), str(api_hash), str(session_str))
        target_chat = _parse_backup_target_chat(source)
        if target_chat != "me":
            if isinstance(target_chat, int):
                target_chat = await _ensure_channel_peer(client, target_chat)
            else:
                try:
                    c = await client.get_chat(target_chat)
                    if c:
                        target_chat = c.id
                except Exception as ex:
                    _log_stream(f"Notice resolving backup target chat {target_chat}: {ex}", "W")

        latest_msg = None
        # 1. Try search by hashtag
        try:
            async for m in client.search_messages(target_chat, query="#NoxMediaBackup", limit=5):
                if m and getattr(m, "document", None) is not None:
                    latest_msg = m
                    break
        except Exception as e:
            _log_stream(f"Search for #NoxMediaBackup: {e}, falling back to chat history", "W")

        # 2. Fallback: scan recent chat history for backup file
        if not latest_msg:
            try:
                async for m in client.get_chat_history(target_chat, limit=30):
                    doc = getattr(m, "document", None)
                    if doc and getattr(doc, "file_name", None):
                        fname = doc.file_name.lower()
                        cap = (m.caption or "").lower()
                        if "noxmedia_backup" in fname or "#noxmediabackup" in cap:
                            latest_msg = m
                            break
            except Exception as e:
                _log_stream(f"Chat history search fallback: {e}", "W")

        if not latest_msg or not getattr(latest_msg, "document", None):
            return json.dumps({"status": "not_found", "message": "No backup found in Telegram chat"})

        doc = latest_msg.document
        fname = getattr(doc, "file_name", "") or ""
        ts_match = re.search(r"backup_(\d+)", fname)
        backup_ts = int(ts_match.group(1)) if ts_match else (int(latest_msg.date.timestamp() * 1000) if getattr(latest_msg, "date", None) else 0)

        # Fast metadata check: if latest backup on Telegram is older than or equal to local last sync, avoid downloading
        min_ts = 0
        try:
            min_ts = int(min_timestamp)
        except Exception:
            pass

        if min_ts > 0 and backup_ts > 0 and backup_ts <= min_ts:
            return json.dumps({
                "status": "up_to_date",
                "message": "Cloud backup is already up to date",
                "timestamp": backup_ts,
                "message_id": latest_msg.id
            })

        if os.path.exists(target_download_path):
            try:
                os.remove(target_download_path)
            except Exception:
                pass

        downloaded = await client.download_media(latest_msg.document, file_name=target_download_path)
        date_str = latest_msg.date.strftime("%Y-%m-%d %H:%M:%S") if getattr(latest_msg, "date", None) else ""
        return json.dumps({
            "status": "success",
            "file_path": str(downloaded),
            "date": date_str,
            "message_id": latest_msg.id
        })

    try:
        return run_async(_async_fetch(), timeout=60)
    except Exception as e:
        _log_stream(f"Error fetching backup from Telegram: {e}", "E")
        return json.dumps({"status": "error", "error": str(e)})


def reset_session_and_cache() -> str:
    """Disconnects Pyrogram clients and purges in-memory chunk caches, streams, and resolved channel maps upon logout."""
    async def _async_reset():
        global _auth_client, _stream_client, _chunk_cache, _file_id_cache, _active_streams, _resolved_channels
        global _pending_fetches, _pending_file_resolutions, _dc_auth_keys

        # 1. Close active streams. Values are VirtualStreamSession objects, not
        # dicts — the old s_info.get("task") raised AttributeError per stream
        # (swallowed), so streams were never actually cancelled on logout.
        for s_id, stream in list(_active_streams.items()):
            try:
                stream._end_reason = "logout"
                stream.close()
            except Exception:
                pass
        _active_streams.clear()

        # 2. Stop media sessions and cancel pending fetches so the next account
        # cannot reuse the previous user's authenticated MTProto sessions.
        try:
            await _reset_all_media_sessions()
        except Exception as e:
            _log_stream(f"Notice resetting media sessions on logout: {e}", "W")
        _dc_auth_keys.clear()

        # 3. Disconnect stream client
        if _stream_client is not None:
            try:
                if _stream_client.is_connected:
                    await _stream_client.disconnect()
            except Exception as e:
                _log_stream(f"Notice disconnecting stream client on logout: {e}", "W")
            _stream_client = None

        # 4. Disconnect auth client
        if _auth_client is not None:
            try:
                if _auth_client.is_connected:
                    await _auth_client.disconnect()
            except Exception as e:
                _log_stream(f"Notice disconnecting auth client on logout: {e}", "W")
            _auth_client = None

        # 5. Clear LRU RAM cache and metadata mappings
        _chunk_cache.clear()
        _file_id_cache.clear()
        _resolved_channels.clear()
        _pending_fetches.clear()
        for _key, _task in list(_pending_file_resolutions.items()):
            if _task and not _task.done():
                _task.cancel()
        _pending_file_resolutions.clear()
        _log_stream("All in-memory caches and client sessions reset on logout", "I")
        return "ok"

    try:
        run_async(_async_reset(), timeout=10)
        return json.dumps({"status": "ok"})
    except Exception as e:
        _log_stream(f"Error in reset_session_and_cache: {e}", "W")
        return json.dumps({"status": "error", "error": str(e)})


def prewarm_media_session(api_id: int, api_hash: str, session_str: str, dc_id: int = 0) -> str:
    """
    Pre-warm the MTProto media sessions for key datacenters (target DC, home DC, and DC4/DC5).
    Call this at app startup (after login, before first stream) to eliminate the 8-24 second
    cold-start delay that occurs when the first stream request has to authenticate a fresh session.

    Returns JSON: {"status": "ok", "dc_id": N} or {"status": "error", "error": "..."}.
    """
    async def _async_prewarm():
        client = await _get_connected_stream_client(int(api_id), str(api_hash), str(session_str))
        home_dc = await client.storage.dc_id()
        target_dc = int(dc_id) if int(dc_id) > 0 else home_dc

        # Pre-warm target DC and popular media DCs (DC4 and DC5 where most videos reside)
        dcs_to_warm = [target_dc]
        for dc in (4, 5):
            if dc not in dcs_to_warm:
                dcs_to_warm.append(dc)

        for dc in dcs_to_warm:
            try:
                _log_stream(f"prewarm_media_session: pre-warming DC{dc} MTProto session...")
                await _get_media_session(client, dc, 0)
                pool_size = _POOL_SIZE_32BIT if IS_32BIT else _POOL_SIZE_64BIT
                for s_idx in range(1, pool_size):
                    try:
                        await _get_media_session(client, dc, s_idx)
                    except Exception as e:
                        _log_stream(f"prewarm_media_session: notice warming DC{dc} s{s_idx}: {e}", "W")
                _log_stream(f"prewarm_media_session: DC{dc} sessions ready ✓")
            except Exception as e:
                _log_stream(f"prewarm_media_session: DC{dc} warming notice: {e}", "W")
        return target_dc

    try:
        warmed_dc = run_async(_async_prewarm(), timeout=35)
        return json.dumps({"status": "ok", "dc_id": warmed_dc})
    except Exception as e:
        _log_stream(f"prewarm_media_session: warning — {e}", "W")
        return json.dumps({"status": "error", "error": str(e)})

