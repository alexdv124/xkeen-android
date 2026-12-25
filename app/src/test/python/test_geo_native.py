"""Run the production geo worker against a real Mihomo with only loopback endpoints."""
import hashlib
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RES = Path(__file__).resolve().parents[2] / "main/resources"
BINARY = os.getenv("MIHOMO_TEST_BINARY")


def field(n, data):
    # Length-delimited protobuf field. All fixture fields are shorter than 128 bytes.
    return bytes([8 * n + 2, len(data)]) + data


def db(record):
    return b"".join(field(1, field(1, code) + field(2, record)) for code in (b"CN", b"FIXTURE"))


@unittest.skipUnless(BINARY, "Set MIHOMO_TEST_BINARY for the real core")
class NativeGeoTest(unittest.TestCase):
    def test_local_dat_reload(self):
        self.run_reload(False)

    def test_invalid_download_leaves_live_dat_untouched(self):
        self.run_reload(True)

    def run_reload(self, corrupt):
        requests = []

        class Probe(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                requests.append(self.path)
                time.sleep(0.02)
                self.send_response(204)
                self.end_headers()

        with tempfile.TemporaryDirectory() as tmp, ThreadingHTTPServer(("127.0.0.1", 0), Probe) as http:
            threading.Thread(target=http.serve_forever, daemon=True).start()
            root = Path(tmp).resolve()
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                ctrl = sock.getsockname()[1]
            cfg = root / "config.yaml"
            local = f"http://127.0.0.1:{http.server_port}"
            cfg.write_text(f"""
external-controller: 127.0.0.1:{ctrl}
secret: 'local-only'
geodata-mode: true
geo-auto-update: false
geox-url: {{geoip: '{local}/ip', geosite: '{local}/site'}}
proxy-groups:
  - {{name: PROXY, type: select, proxies: [DIRECT]}}
rules: ['GEOSITE,fixture,DIRECT', 'GEOIP,FIXTURE,DIRECT,no-resolve', 'MATCH,PROXY']
""")
            (root / "dat").mkdir()
            for new in (0, 1):
                prefix = "next-" if new else ""
                (root / (prefix + "geosite.dat")).write_bytes(db(b"\x08\x03" + field(2, f"{new}.example".encode())))
                (root / (prefix + "geoip.dat")).write_bytes(db(field(1, bytes([192, 0, 2, new])) + b"\x10\x20"))
            for name in ("geoip", "geosite"):
                (root / "dat" / (name + "_v2fly.dat")).write_bytes((root / (name + ".dat")).read_bytes())
            (root / "mihomo").symlink_to(Path(BINARY).resolve())
            if corrupt:
                (root / "next-geosite.dat").write_bytes(b"not a database")
            original = (root / "geosite.dat").read_bytes()
            proc = subprocess.Popen([BINARY, "-d", str(root)], stdout=subprocess.DEVNULL)
            try:
                for _ in range(60):
                    with socket.socket() as sock:
                        if sock.connect_ex(("127.0.0.1", ctrl)) == 0:
                            break
                    time.sleep(0.05)
                self.assertIsNone(proc.poll())
                worker = "\n".join((RES / f"xk-{s}.sh").read_text() for s in ("config-lock", "geo", "geo-worker"))
                worker = worker.replace("/opt/etc/xray/dat", str(root / "dat"))
                self.assertIn("https%3A%2F%2Fwww.google.com%2Fgenerate_204", worker)
                worker = worker.replace("https%3A%2F%2Fwww.google.com%2Fgenerate_204",
                                        urllib.parse.quote(local + "/probe", safe=""))
                script = root / "worker.sh"
                for action in ("update", "sync"):
                    script.write_text(f"""
pidof() {{ kill -0 {proc.pid}; }}
xkeen() {{
  cp next-geoip.dat dat/geoip_v2fly.dat
  cp next-geosite.dat dat/geosite_v2fly.dat
  echo 'Обновление установленных баз GeoFile/GeoIPSET завершено'
}}
""" + worker)
                    env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}", cfg=str(cfg), dat_mode="true",
                               expected=hashlib.sha256(cfg.read_bytes()).hexdigest(), XK_CONFIG_LOCK=str(root / "lock"),
                               action=action, core="mihomo", base=str(root / "job"), ack=str(root / "ack"))
                    result = subprocess.run(["sh", str(script)], env=env, cwd=root, timeout=35)
                    log = (root / "job" / (action + ".log")).read_text()
                    if corrupt and action == "sync":
                        self.assertNotEqual(0, result.returncode, log)
                        self.assertIn("Рабочие базы не менялись", log)
                        self.assertEqual(original, (root / "geosite.dat").read_bytes())
                        self.assertFalse(list(root.glob(".xk-geo.*")))
                        self.assertIsNone(proc.poll())
                        return
                    self.assertEqual(0, result.returncode, log)
                    self.assertNotIn("local-only", log)
                self.assertGreaterEqual(requests.count("/probe"), 3)
                for name in ("geoip.dat", "geosite.dat"):
                    self.assertEqual((root / name).read_bytes(), (root / ("next-" + name)).read_bytes())
            finally:
                proc.terminate()
                proc.wait(timeout=5)
                http.shutdown()
