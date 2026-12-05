"""
1333 Monitor для Windows — накамерный монитор для Canon по Wi-Fi (Canon CCAPI).

Программа поднимает локальный сервер http://127.0.0.1:1333, сама общается с камерой
(обходит ограничения браузера на прямые запросы к камере) и открывает окно монитора в Edge/Chrome.
Вся обработка картинки (LUT, зебра, false color, пикинг, скоупы) идёт в окне на видеокарте.
"""

import http.client
import json
import os
import queue
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = 1333
URL = f"http://127.0.0.1:{PORT}/"
APP_DIR = os.path.join(os.environ.get("APPDATA") or os.path.expanduser("~"), "1333Monitor")
LUT_DIR = os.path.join(APP_DIR, "luts")
PING_TIMEOUT = 150  # сек без запросов из окна → программа завершается


def resource(rel):
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, rel)


def log(*a):
    try:
        print(time.strftime("%H:%M:%S"), *a, flush=True)
    except Exception:
        pass


class Camera:
    """Клиент Canon CCAPI. Все запросы к камере идут из одного рабочего потока."""

    SETTINGS = {
        "iso": "iso",
        "shutter": "tv",
        "aperture": "av",
        "wb": "wb",
        "kelvin": "colortemperature",
    }

    def __init__(self):
        self.cond = threading.Condition()
        self.frame = None
        self.frame_id = 0
        self.host = None
        self.status = "Не подключено"
        self.live = False
        self.props = {}
        self.recording = False
        self.fps = 0.0
        self.running = False
        self.thread = None
        self.cmds = queue.Queue()
        self.endpoints = {}
        self.conn = None
        self.conn_key = None
        self.lock = threading.Lock()

    # ---------- публичное API ----------

    def connect(self, host):
        self.disconnect()
        self.host = host.strip()
        self.props = {}
        self.recording = False
        self.running = True
        self.thread = threading.Thread(target=self._loop, daemon=True)
        self.thread.start()

    def disconnect(self):
        if self.running:
            self.running = False
            with self.cond:
                self.cond.notify_all()
            if self.thread:
                self.thread.join(4)
            host = self.host
            threading.Thread(target=self._liveview_off, args=(host,), daemon=True).start()
        self.thread = None
        self.live = False
        self.status = "Не подключено"

    def set_prop(self, key, value):
        name = self.SETTINGS.get(key)
        if not name:
            return

        def cmd():
            v = int(value) if key == "kelvin" else value
            st, _ = self._req("PUT", self._ep(f"shooting/settings/{name}"), {"value": v})
            if 200 <= st < 300:
                with self.lock:
                    p = self.props.setdefault(key, {"current": None, "options": []})
                    p["current"] = str(value)
            else:
                log(f"PUT {name}={value}: HTTP {st}")

        self.cmds.put(cmd)

    def set_recording(self, on):
        def cmd():
            st, _ = self._req("POST", self._ep("shooting/control/recbutton"), {"action": "start" if on else "stop"})
            if 200 <= st < 300:
                self.recording = bool(on)
            else:
                log(f"REC {'start' if on else 'stop'}: HTTP {st}")

        self.cmds.put(cmd)

    def wait_frame(self, after, timeout=1.0):
        with self.cond:
            self.cond.wait_for(lambda: self.frame_id > after or not self.running, timeout)
            if self.frame_id > after and self.frame is not None:
                return self.frame_id, self.frame
        return None

    def state(self):
        with self.lock:
            props = json.loads(json.dumps(self.props))
        return {
            "host": self.host,
            "connected": self.running,
            "status": self.status,
            "live": self.live,
            "recording": self.recording,
            "fps": round(self.fps, 1),
            "props": props,
        }

    # ---------- рабочий поток ----------

    def _set_status(self, text, live):
        if text != self.status:
            log(text)
        self.status = text
        self.live = live

    def _loop(self):
        while self.running:
            try:
                self._session()
            except Exception as e:  # noqa: BLE001
                if not self.running:
                    break
                self._set_status(f"Нет связи с {self.host}: {e}", False)
                self._close_conn()
                for _ in range(15):
                    if not self.running:
                        break
                    time.sleep(0.1)
        self._close_conn()

    def _session(self):
        self._set_status(f"Подключаюсь к {self.host}…", False)
        self._discover()
        st, _ = self._req("POST", self._ep("shooting/liveview"), {"liveviewsize": "medium", "cameradisplay": "on"})
        if not (200 <= st < 300 or st == 503):
            raise IOError(f"live view: HTTP {st}")
        self._refresh()
        last_refresh = time.time()
        count = 0
        t0 = time.time()
        misses = 0
        while self.running:
            while True:
                try:
                    cmd = self.cmds.get_nowait()
                except queue.Empty:
                    break
                try:
                    cmd()
                except Exception as e:  # noqa: BLE001
                    log("команда не выполнена:", e)
                last_refresh = 0

            st, body = self._req("GET", self._ep("shooting/liveview/flip"))
            if st == 200 and len(body) > 200:
                with self.cond:
                    self.frame = body
                    self.frame_id += 1
                    self.cond.notify_all()
                if not self.live:
                    self._set_status("Live", True)
                count += 1
                misses = 0
            else:
                misses += 1
                if misses % 40 == 0:
                    self._set_status("Камера не отдаёт картинку — включи видеорежим", False)
                    self._req("POST", self._ep("shooting/liveview"), {"liveviewsize": "medium", "cameradisplay": "on"})
                time.sleep(0.06)

            now = time.time()
            if now - t0 >= 1:
                self.fps = count / (now - t0)
                count = 0
                t0 = now
            if now - last_refresh > 2:
                self._refresh()
                last_refresh = now

    def _discover(self):
        st, body = self._req("GET", f"http://{self.host}:8080/ccapi")
        if st != 200:
            raise IOError(f"CCAPI не отвечает (HTTP {st}). CCAPI активирован на камере?")
        data = json.loads(body.decode("utf-8", "replace"))
        eps = {}
        for ver in sorted(data.keys()):
            arr = data.get(ver)
            if not isinstance(arr, list):
                continue
            for item in arr:
                path = item.get("path") if isinstance(item, dict) else None
                if not path or "/ccapi/" not in path:
                    continue
                rest = path.split("/ccapi/", 1)[1]
                if "/" not in rest:
                    continue
                eps[rest.split("/", 1)[1]] = path
        self.endpoints = eps

    def _ep(self, suffix):
        return self.endpoints.get(suffix) or f"http://{self.host}:8080/ccapi/ver100/{suffix}"

    def _refresh(self):
        for key, name in self.SETTINGS.items():
            try:
                st, body = self._req("GET", self._ep(f"shooting/settings/{name}"), timeout=2)
            except Exception:  # noqa: BLE001
                continue
            if st != 200:
                continue
            try:
                o = json.loads(body.decode("utf-8", "replace"))
            except ValueError:
                continue
            cur = o.get("value")
            ab = o.get("ability")
            opts = None
            if isinstance(ab, list):
                opts = [str(x) for x in ab]
            elif isinstance(ab, dict):
                lo = int(ab.get("min", 2500))
                hi = int(ab.get("max", 10000))
                step = max(1, int(ab.get("step", 100)))
                opts = [str(x) for x in range(lo, hi + 1, step)]
            with self.lock:
                p = self.props.setdefault(key, {"current": None, "options": []})
                if cur is not None:
                    p["current"] = str(cur)
                if opts is not None:
                    p["options"] = opts
        try:
            st, body = self._req("GET", self._ep("shooting/control/recbutton"), timeout=2)
            if st == 200:
                o = json.loads(body.decode("utf-8", "replace"))
                s = str(o.get("status", o.get("action", ""))).lower()
                if s in ("start", "on", "recording"):
                    self.recording = True
                elif s in ("stop", "off", "idle"):
                    self.recording = False
        except Exception:  # noqa: BLE001
            pass

    def _close_conn(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:  # noqa: BLE001
                pass
        self.conn = None
        self.conn_key = None

    def _req(self, method, url, body=None, timeout=4):
        u = urllib.parse.urlsplit(url)
        key = (u.hostname, u.port or 80)
        path = (u.path or "/") + (("?" + u.query) if u.query else "")
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json"} if data is not None else {}
        for attempt in range(2):
            if self.conn is None or self.conn_key != key:
                self._close_conn()
                self.conn = http.client.HTTPConnection(key[0], key[1], timeout=timeout)
                self.conn_key = key
            try:
                if self.conn.sock is not None:
                    self.conn.sock.settimeout(timeout)
                self.conn.request(method, path, body=data, headers=headers)
                r = self.conn.getresponse()
                payload = r.read()
                if r.getheader("Connection", "").lower() == "close":
                    self._close_conn()
                return r.status, payload
            except (http.client.HTTPException, OSError):
                self._close_conn()
                if attempt == 1:
                    raise
        return 0, b""

    @staticmethod
    def _liveview_off(host):
        if not host:
            return
        try:
            c = http.client.HTTPConnection(host, 8080, timeout=2)
            c.request("POST", "/ccapi/ver100/shooting/liveview", body=json.dumps({"liveviewsize": "off"}),
                      headers={"Content-Type": "application/json"})
            c.getresponse().read()
            c.close()
        except Exception:  # noqa: BLE001
            pass


CAMERA = Camera()
LAST_PING = [0.0]

STATIC = {
    "/": ("index.html", "text/html; charset=utf-8"),
    "/index.html": ("index.html", "text/html; charset=utf-8"),
    "/app.js": ("app.js", "application/javascript; charset=utf-8"),
    "/style.css": ("style.css", "text/css; charset=utf-8"),
    "/favicon.ico": ("favicon.ico", "image/x-icon"),
}

LUT_NAME_RE = re.compile(r"[^\w.\- ]", re.UNICODE)


def safe_lut_name(name):
    name = os.path.basename(urllib.parse.unquote(name or "")).strip()
    name = LUT_NAME_RE.sub("_", name)
    if not name.lower().endswith(".cube"):
        name += ".cube"
    if name in (".cube", "..cube"):
        name = "lut.cube"
    return name


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "1333Monitor"

    def log_message(self, *args):
        pass

    def _send(self, code, body=b"", ctype="application/json; charset=utf-8", extra=None):
        if isinstance(body, (dict, list)):
            body = json.dumps(body, ensure_ascii=False).encode("utf-8")
        elif isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json_body(self):
        n = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(n) if n > 0 else b""
        return raw

    def do_GET(self):
        LAST_PING[0] = time.time()
        u = urllib.parse.urlsplit(self.path)
        p = u.path
        q = urllib.parse.parse_qs(u.query)

        if p in STATIC:
            fname, ctype = STATIC[p]
            fp = resource(os.path.join("web", fname))
            if not os.path.exists(fp):
                return self._send(404, "not found", "text/plain")
            with open(fp, "rb") as f:
                return self._send(200, f.read(), ctype)

        if p == "/api/frame":
            after = int((q.get("after") or ["0"])[0] or 0)
            res = CAMERA.wait_frame(after, 1.0)
            if res is None:
                return self._send(204)
            fid, data = res
            return self._send(200, data, "image/jpeg", {"X-Frame": str(fid)})

        if p == "/api/state":
            return self._send(200, CAMERA.state())

        if p == "/api/ping":
            return self._send(200, {"ok": True})

        if p == "/api/luts":
            os.makedirs(LUT_DIR, exist_ok=True)
            names = sorted((f for f in os.listdir(LUT_DIR) if f.lower().endswith(".cube")), key=str.lower)
            return self._send(200, names)

        if p.startswith("/api/luts/"):
            name = safe_lut_name(p[len("/api/luts/"):])
            fp = os.path.join(LUT_DIR, name)
            if not os.path.isfile(fp):
                return self._send(404, {"error": "нет такого LUT"})
            with open(fp, "rb") as f:
                return self._send(200, f.read(), "text/plain; charset=utf-8")

        return self._send(404, {"error": "not found"})

    def do_POST(self):
        LAST_PING[0] = time.time()
        u = urllib.parse.urlsplit(self.path)
        p = u.path
        q = urllib.parse.parse_qs(u.query)
        raw = self._json_body()

        if p == "/api/luts":
            name = safe_lut_name((q.get("name") or ["lut.cube"])[0])
            os.makedirs(LUT_DIR, exist_ok=True)
            with open(os.path.join(LUT_DIR, name), "wb") as f:
                f.write(raw)
            return self._send(200, {"name": name})

        try:
            body = json.loads(raw.decode("utf-8")) if raw else {}
        except ValueError:
            return self._send(400, {"error": "bad json"})

        if p == "/api/connect":
            host = str(body.get("host", "")).strip()
            if not re.fullmatch(r"[A-Za-z0-9.\-:\[\]]{1,100}", host):
                return self._send(400, {"error": "неверный адрес"})
            CAMERA.connect(host)
            return self._send(200, {"ok": True})
        if p == "/api/disconnect":
            CAMERA.disconnect()
            return self._send(200, {"ok": True})
        if p == "/api/set":
            CAMERA.set_prop(str(body.get("prop")), str(body.get("value")))
            return self._send(200, {"ok": True})
        if p == "/api/rec":
            CAMERA.set_recording(bool(body.get("on")))
            return self._send(200, {"ok": True})
        return self._send(404, {"error": "not found"})

    def do_DELETE(self):
        LAST_PING[0] = time.time()
        p = urllib.parse.urlsplit(self.path).path
        if p.startswith("/api/luts/"):
            fp = os.path.join(LUT_DIR, safe_lut_name(p[len("/api/luts/"):]))
            if os.path.isfile(fp):
                os.remove(fp)
            return self._send(200, {"ok": True})
        return self._send(404, {"error": "not found"})


def open_ui(url):
    pf86 = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")
    pf = os.environ.get("ProgramFiles", r"C:\Program Files")
    local = os.environ.get("LOCALAPPDATA", "")
    candidates = [
        os.path.join(pf86, r"Microsoft\Edge\Application\msedge.exe"),
        os.path.join(pf, r"Microsoft\Edge\Application\msedge.exe"),
        os.path.join(pf, r"Google\Chrome\Application\chrome.exe"),
        os.path.join(pf86, r"Google\Chrome\Application\chrome.exe"),
        os.path.join(local, r"Google\Chrome\Application\chrome.exe"),
    ]
    profile = os.path.join(APP_DIR, "window")
    for c in candidates:
        if c and os.path.exists(c):
            try:
                subprocess.Popen([
                    c, f"--app={url}", "--window-size=1440,860", f"--user-data-dir={profile}",
                    "--no-first-run", "--no-default-browser-check", "--disable-features=Translate",
                ])
                return
            except OSError:
                pass
    webbrowser.open(url)


def watchdog():
    while True:
        time.sleep(5)
        if LAST_PING[0] and time.time() - LAST_PING[0] > PING_TIMEOUT:
            log("Окно монитора закрыто — выхожу.")
            CAMERA.disconnect()
            os._exit(0)


def main():
    os.makedirs(LUT_DIR, exist_ok=True)
    no_browser = "--no-browser" in sys.argv
    try:
        srv = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    except OSError:
        log("Монитор уже запущен — открываю окно.")
        if not no_browser:
            open_ui(URL)
        return
    srv.daemon_threads = True
    if os.name == "nt":
        os.system("title 1333 Monitor")
    log("1333 Monitor запущен:", URL)
    log("LUT хранятся в", LUT_DIR)
    log("Это окно можно свернуть. Закроешь окно монитора — программа завершится сама.")
    threading.Thread(target=watchdog, daemon=True).start()
    if not no_browser:
        open_ui(URL)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        CAMERA.disconnect()


if __name__ == "__main__":
    main()
