"""In-process live dashboard: FastAPI + WebSocket, self-terminating after 1 h.

capture() feeds State.push(); the browser page (mycar/dashboard.html) renders
charts (Chart.js from CDN) and live stat cards. The server runs in a daemon
thread and shuts itself down after DASHBOARD_TTL_S so it never leaks a port.
"""

import asyncio
import json
import threading
import time
import uuid
from collections import deque
from datetime import datetime
from pathlib import Path

import uvicorn
from fastapi import Body, FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import HTMLResponse, JSONResponse

from mycar import config, sensors, tweaks

DASHBOARD_TTL_S = 3600  # hard lifetime: 1 hour, then the port is freed

# The page is a self-contained bundle (HTML + CSS + JS); norms are the only
# thing it cannot know, so they are injected from mycar/config.py — the single
# source of truth. No norm number is ever hardcoded in the page.
_TEMPLATE = Path(__file__).with_name("dashboard.html").read_text(encoding="utf-8")
assert "__NORMS_JSON__" in _TEMPLATE, "dashboard.html lost its __NORMS_JSON__ placeholder"
assert "__PROFILE_LABEL__" in _TEMPLATE, "dashboard.html lost its __PROFILE_LABEL__ placeholder"
PAGE = (_TEMPLATE
        .replace("__NORMS_JSON__", json.dumps(config.NORMS))
        .replace("__PROFILE_LABEL__", config.PROFILE["short"]))


class State:
    """Thread-safe buffer between capture and the websocket.

    Rows carry a monotonically increasing `seq` so websocket clients can
    resume reliably even after old rows are evicted from the deque (an
    index-based rows[sent:] slice would silently stop delivering at maxlen).
    """

    def __init__(self, maxlen: int = 6000):
        # 1 Hz sampling; 6000 rows ≈ 100 min — the whole session (45 min cap +
        # tail + hold window) always fits, so a page reload shows the full
        # current-session charts from the snapshot.
        self._lock = threading.Lock()
        self._rows: deque = deque(maxlen=maxlen)
        self._meta: dict = {}
        self._seq = 0
        self.run_id = uuid.uuid4().hex[:8]  # identifies THIS capture run; the
        self.elm_send_fn = None
        # client resets its seq bookkeeping when it changes (new session on the
        # same port restarts seq at 1 and must not be deduped against the old)

    def push(self, row: dict):
        with self._lock:
            self._seq += 1
            self._rows.append({**row, "seq": self._seq})

    def set_meta(self, **meta):
        with self._lock:
            self._meta.update(meta)

    def snapshot(self):
        with self._lock:
            return list(self._rows), dict(self._meta)


def make_app(state: State) -> FastAPI:
    app = FastAPI(title="mycar dashboard")

    @app.get("/")
    def index():
        return HTMLResponse(PAGE)

    @app.get("/api/tweaks")
    def get_tweaks():
        return JSONResponse({"tweaks": tweaks.list_tweaks()})

    @app.get("/api/tweaks/states")
    def get_tweak_states():
        _, meta = state.snapshot()
        try:
            res = tweaks.read_all_switches(
                elm_send_fn=state.elm_send_fn,
                is_sim=bool(meta.get("sim")),
            )
        except Exception as e:
            # a dropped BLE link or a race with session teardown must never
            # turn this endpoint into a plain-text 500 (the page does res.json())
            sf = state.elm_send_fn
            bound = getattr(sf, "__self__", None)
            diag = f"send_fn={'None' if sf is None else hex(id(sf))} alive={bound.alive() if bound else '?'}"
            res = {
                "states": {},
                "supported": {},
                "logs": [f"[{datetime.now():%H:%M:%S}] OFFLINE | read failed: {type(e).__name__}: {e} | {diag}"],
            }
        return JSONResponse(res)

    @app.post("/api/tweak")
    def post_tweak(payload: dict = Body(...)):
        tweak_id = str(payload.get("id", ""))
        enabled = bool(payload.get("enabled", True))
        if state.elm_send_fn is None:
            return JSONResponse({
                "ok": False,
                "tweak_id": tweak_id,
                "message": "Нет активного OBD-подключения — настройки доступны во время сессии capture",
                "log_line": "[-] OFFLINE | нет ELM-подключения, команда не отправлялась",
            })
        try:
            return JSONResponse(tweaks.execute_tweak(tweak_id, enabled=enabled, elm_send_fn=state.elm_send_fn))
        except Exception as e:
            return JSONResponse({
                "ok": False,
                "tweak_id": tweak_id,
                "message": f"Ошибка связи с адаптером: {e}",
                "log_line": f"[{datetime.now():%H:%M:%S}] EXC | {tweak_id} | {e}",
            })

    @app.websocket("/ws")
    async def ws(sock: WebSocket):
        await sock.accept()
        rows, meta = state.snapshot()
        await sock.send_json({
            "type": "snapshot",
            "run": state.run_id,
            "meta": meta,
            "columns": sensors.COLUMNS,
            "rows": rows,
        })
        last_seq = rows[-1]["seq"] if rows else 0
        try:
            while True:
                await asyncio.sleep(1.0)
                rows, meta = state.snapshot()
                new = [r for r in rows if r["seq"] > last_seq]
                if new:
                    last_seq = new[-1]["seq"]
                    await sock.send_json({"type": "samples", "run": state.run_id, "rows": new, "meta": meta})
                else:
                    await sock.send_json({"type": "samples", "run": state.run_id, "rows": [], "meta": meta})
        except (WebSocketDisconnect, RuntimeError):
            pass

    return app


def start(port: int = config.DASHBOARD_PORT) -> "Dashboard":
    state = State()
    server = uvicorn.Server(uvicorn.Config(
        make_app(state), host="127.0.0.1", port=port, log_level="warning",
    ))
    thread = threading.Thread(target=server.run, daemon=True, name="dashboard")
    thread.start()
    return Dashboard(state, server, thread)


class Dashboard:
    def __init__(self, state: State, server, thread):
        self.state = state
        self._server = server
        self._thread = thread
        self._started = time.monotonic()

    def wait(self, log=print):
        """Block until the 1 h TTL expires (server self-stops). Ctrl+C exits early."""
        log(f"Dashboard stays live until {time.strftime('%H:%M', time.localtime(time.time() + max(0, DASHBOARD_TTL_S - (time.monotonic() - self._started))))} (then closes itself). Ctrl+C to exit earlier.")
        try:
            while time.monotonic() - self._started < DASHBOARD_TTL_S:
                time.sleep(1)
        except KeyboardInterrupt:
            log("Bye.")
        finally:
            self.stop()

    def stop(self):
        self._server.should_exit = True
