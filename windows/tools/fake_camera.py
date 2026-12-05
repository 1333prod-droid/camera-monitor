"""
Эмулятор Canon CCAPI для проверки 1333 Monitor без камеры.
Запуск: python fake_camera.py   → камера «живёт» на http://127.0.0.1:8080/ccapi
Нужен Pillow (pip install pillow).
"""

import io
import json
import math
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from PIL import Image, ImageDraw

STATE = {
    "iso": {"value": "800", "ability": ["auto", "100", "200", "400", "800", "1600", "3200", "6400"]},
    "tv": {"value": "1/50", "ability": ["1/25", "1/50", "1/100", "1/200"]},
    "av": {"value": "f4.0", "ability": ["f1.4", "f2.8", "f4.0", "f5.6", "f8.0"]},
    "wb": {"value": "colortemp", "ability": ["auto", "daylight", "shade", "colortemp"]},
    "colortemperature": {"value": 5600, "ability": {"min": 2500, "max": 10000, "step": 100}},
}
REC = {"status": "stop"}
T0 = time.time()


def frame():
    t = time.time() - T0
    im = Image.new("RGB", (640, 360), (96, 98, 100))
    d = ImageDraw.Draw(im)
    for i in range(11):
        v = min(255, 20 + i * 23)
        d.rectangle([20 + i * 54, 280, 70 + i * 54, 340], fill=(v, v, v))
    x = 320 + 220 * math.cos(t)
    d.ellipse([x - 50, 120, x + 50, 220], fill=(255, 255, 255))
    d.rectangle([30, 30, 200, 120], fill=(150, 110, 100))
    d.text((30, 140), f"FAKE R6 {t:6.1f}", fill=(230, 230, 230))
    b = io.BytesIO()
    im.save(b, "JPEG", quality=80)
    return b.getvalue()


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def send(self, code, body, ctype="application/json"):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(n) or b"{}")

    def do_GET(self):
        base = f"http://{self.headers.get('Host')}/ccapi"
        if self.path == "/ccapi":
            eps = ["shooting/liveview", "shooting/liveview/flip", "shooting/control/recbutton"] + [
                f"shooting/settings/{k}" for k in STATE]
            return self.send(200, {"ver100": [{"path": f"{base}/ver100/{e}", "get": True, "put": True,
                                                "post": True, "delete": False} for e in eps]})
        if self.path.endswith("/shooting/liveview/flip"):
            time.sleep(0.03)
            return self.send(200, frame(), "image/jpeg")
        for k, v in STATE.items():
            if self.path.endswith(f"/shooting/settings/{k}"):
                return self.send(200, v)
        if self.path.endswith("/shooting/control/recbutton"):
            return self.send(200, REC)
        self.send(404, {"message": "not found"})

    def do_PUT(self):
        for k, v in STATE.items():
            if self.path.endswith(f"/shooting/settings/{k}"):
                v["value"] = self.body()["value"]
                return self.send(200, v)
        self.send(404, {"message": "not found"})

    def do_POST(self):
        b = self.body()
        if self.path.endswith("/shooting/liveview"):
            return self.send(200, {})
        if self.path.endswith("/shooting/control/recbutton"):
            REC["status"] = "start" if b.get("action") == "start" else "stop"
            return self.send(200, {})
        self.send(404, {"message": "not found"})


if __name__ == "__main__":
    print("Fake Canon CCAPI: http://127.0.0.1:8080/ccapi")
    ThreadingHTTPServer(("127.0.0.1", 8080), H).serve_forever()
