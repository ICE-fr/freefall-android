"""Kotlin bridge that runs the stock Freefall brain inside the app.

FreefallService calls start(options_json) and polls status()/logs()/stop().
The brain itself is the unmodified upstream `freefall` package in this folder;
only the model keys and the 127.0.0.1 port come from the app's settings.
"""

from __future__ import annotations

import asyncio
import io
import json
import os
import sys
import threading
import traceback
from types import SimpleNamespace

_lock = threading.Lock()
_log_lock = threading.Lock()
_logs: list[str] = []
_state = {"phase": "idle", "error": ""}
_thread: threading.Thread | None = None
_loop: asyncio.AbstractEventLoop | None = None
_task: asyncio.Task | None = None
_stop_requested = False


class _LogStream(io.TextIOBase):
    """Line-buffered sink the Kotlin side drains with logs()."""

    def __init__(self) -> None:
        self._buf = ""

    def writable(self) -> bool:
        return True

    def write(self, s: str) -> int:
        self._buf += s
        while "\n" in self._buf:
            line, self._buf = self._buf.split("\n", 1)
            self._emit(line)
        return len(s)

    def flush(self) -> None:
        if self._buf:
            self._emit(self._buf)
            self._buf = ""

    def _emit(self, line: str) -> None:
        line = line.rstrip()
        if not line:
            return
        with _log_lock:
            _logs.append(line)
            if len(_logs) > 400:
                del _logs[:200]


def _set(phase: str, error: str = "") -> None:
    with _lock:
        _state["phase"] = phase
        _state["error"] = error


def status() -> str:
    with _lock:
        return json.dumps(_state)


def logs() -> str:
    with _log_lock:
        out = list(_logs)
        _logs.clear()
    return json.dumps(out)


def _request_stop(timeout: float) -> None:
    """Ask the running brain thread to stop and wait up to timeout seconds."""
    global _stop_requested
    _stop_requested = True
    loop, task, thread = _loop, _task, _thread
    if loop is not None and task is not None:
        try:
            loop.call_soon_threadsafe(task.cancel)
        except RuntimeError:
            pass
    if thread is not None and thread is not threading.current_thread():
        thread.join(timeout=timeout)


def start(options_json: str) -> None:
    """Start the brain server in a daemon thread; returns immediately."""
    global _thread, _stop_requested
    opts = json.loads(options_json)
    with _lock:
        phase = _state["phase"]
    old = _thread
    if phase in ("starting", "running") or (old is not None and old.is_alive()):
        _request_stop(6.0)
        if old is not None and old.is_alive():
            _set("error", "previous brain did not stop")
            return

    home = opts.get("home") or os.environ.get("HOME") or "/tmp"
    os.environ["HOME"] = home
    try:
        os.makedirs(os.path.join(home, ".freefall"), mode=0o700, exist_ok=True)
    except OSError:
        pass
    for key, value in (opts.get("env") or {}).items():
        if isinstance(key, str) and isinstance(value, str) and key and key.replace("_", "").isalnum():
            os.environ[key] = value

    # Brain diagnostics (notes, tracebacks) become app log lines.
    sys.stdout = _LogStream()  # type: ignore[assignment]
    sys.stderr = _LogStream()  # type: ignore[assignment]
    with _log_lock:
        _logs.clear()
    _stop_requested = False
    _set("starting")
    _thread = threading.Thread(target=_run, args=(opts,), name="freefall-brain", daemon=True)
    _thread.start()


def _run(opts: dict) -> None:
    global _loop, _task
    try:
        from freefall import cli
        from freefall.server import serve

        host = str(opts.get("host") or "127.0.0.1")
        port = int(opts.get("port") or 8765)
        args = SimpleNamespace(
            host=host,
            port=port,
            provider=opts.get("provider") or None,
            decider=opts.get("decider") or None,
            stt=opts.get("stt") or None,
            stt_language=opts.get("stt_language") or os.environ.get("FREEFALL_STT_LANGUAGE", "en"),
            config=None,
            app_provider=None,
            runs_dir=None,
            pointer=None,
            only_named_hosted=False,
            max_turns=None,
            fps=None,
            display=None,
            exclude_app=None,
            key_env=None,
        )
        cfg = cli._config_from_args(args)
        print(cli.interpreter_line(), flush=True)
        if cfg.provider_note:
            print(f"note: {cfg.provider_note}", flush=True)
        for note in cli.serve_notes(cfg):
            print(f"note: {note}", flush=True)
        if _stop_requested:
            _set("stopped")
            return

        # server.serve() leaves the unix control socket behind on shutdown.
        ctl = os.path.join(os.environ["HOME"], ".freefall", f"control-{port}.sock")
        try:
            if os.path.exists(ctl):
                os.unlink(ctl)
        except OSError:
            pass

        loop = asyncio.new_event_loop()
        _loop = loop
        asyncio.set_event_loop(loop)

        async def main() -> None:
            await serve(host, port, cfg)

        _task = loop.create_task(main())
        print(
            f"brain listening on ws://{host}:{port}/v1/session (provider={cfg.provider} decider={cfg.decider})",
            flush=True,
        )
        _set("running")
        try:
            loop.run_until_complete(_task)
        finally:
            loop.close()
        _set("stopped")
    except asyncio.CancelledError:
        _set("stopped")
    except BaseException as exc:  # noqa: BLE001 - every startup failure must reach the app
        traceback.print_exc()
        _set("error", f"{type(exc).__name__}: {exc}")
    finally:
        with _lock:
            if _state["phase"] not in ("error", "stopped"):
                _state["phase"] = "stopped"


def stop() -> None:
    """Cancel the server loop and wait briefly for the thread to finish."""
    _request_stop(5.0)
    with _lock:
        if _state["phase"] != "error":
            _state["phase"] = "stopped"
