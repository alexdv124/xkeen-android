"""Mihomo subscription checks, using only local HTTP endpoints and synthetic nodes."""
import json
import os
import socket
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

SCRIPT = (Path(__file__).resolve().parents[2] / "main/resources/xk-sub.sh").read_text()
BINARY = os.getenv("MIHOMO_TEST_BINARY")


@unittest.skipUnless(BINARY, "Set MIHOMO_TEST_BINARY for the real core")
class NativeHealthTest(unittest.TestCase):
    def test_reload_while_first_probes_are_running(self):
        started = threading.Event()
        release = threading.Event()
        feed = {"version": 1}

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_HEAD(self):
                started.set()
                release.wait(4)
                time.sleep(0.04)
                self.send_response(204)
                self.end_headers()

            def do_GET(self):
                payload = ("# version %s\nproxies:\n" % feed["version"] + "".join(
                    "  - {type: direct, name: node%d}\n" % n for n in range(59))).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        class Server(ThreadingHTTPServer):
            request_queue_size = 100

        with tempfile.TemporaryDirectory() as directory, Server(("127.0.0.1", 0), Handler) as http:
            threading.Thread(target=http.serve_forever, daemon=True).start()
            self.addCleanup(http.shutdown)
            base = "http://127.0.0.1:%s" % http.server_port
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", 0))
                ctrl = "127.0.0.1:%s" % sock.getsockname()[1]
            provider = "http://" + ctrl + "/providers/proxies/xk-sub"
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            Path(directory, "config.yaml").write_text(f"""
external-controller: {ctrl}
proxy-providers:
  xk-sub:
    type: http
    proxy: DIRECT
    path: ./cache.yaml
    url: {base}/feed
    interval: 86400
    health-check: {{enable: true, url: {base}/test, interval: 600, timeout: 5000, lazy: false}}
proxy-groups:
  - {{name: SUB-BEST, type: url-test, use: [xk-sub], url: {base}/test, interval: 300, lazy: false}}
rules: ['MATCH,SUB-BEST']
""")
            proc = subprocess.Popen([BINARY, "-d", directory], stdout=subprocess.DEVNULL)
            try:
                self.assertTrue(started.wait(5))
                feed["version"] += 1
                with opener.open(urllib.request.Request(provider, method="PUT"), timeout=5) as res:
                    self.assertEqual(204, res.status)
                release.set()
                with opener.open(provider + "/healthcheck", timeout=10) as res:
                    self.assertEqual(204, res.status)
                with opener.open(provider, timeout=5) as res:
                    nodes = json.load(res)["proxies"]
                self.assertEqual(59, len(nodes))
                self.assertEqual(0, sum(bool(n["history"]) for n in nodes))
                # Run exactly the same collector as the router, including the 10s retry.
                result = run_script(directory, f"""
                    CTRL={ctrl}
                    health_candidates candidates last_error
                """, timeout=60)
                self.assertEqual(0, result.returncode, result.stdout)
                self.assertEqual(59, len(Path(directory, "candidates").read_text().splitlines()))
            finally:
                release.set()
                proc.terminate()
                proc.wait(timeout=5)


def run_script(directory, body, timeout=10):
    # All state, locks and temporary files are confined to this fixture.
    functions = SCRIPT[SCRIPT.index("api() {"):SCRIPT.index("cmd_status() {")]
    prelude = """
        XK_DIR=.; STATE=state; RESULT=bench.json; GEO_RESULT=geo.json
        PROVIDERS=xk-sub; PROVIDER=xk-sub; SOURCE_FILE=fixture
        BENCH_GROUP=SUB-BENCH; GEO_GROUP=SUB-GEO; TOP_N=2
        CANDIDATES=2; DL_TIME=2; DL_BYTES=512; UP_KB=1; UP_TIME=2; MIN_DOWN_MBIT=5
        log() { echo "$*"; }
        die() { log "$*"; exit 1; }
        provider_file() { echo fixture; }
        server_map() { :; }
        has_provider() { return 0; }
        lock() { :; }
        mihomo_up() { return 0; }
    """
    return subprocess.run(["sh"], cwd=directory, text=True, timeout=timeout,
                          input=functions.replace("/tmp/xk-", "./xk-") + "\n" + prelude + "\n" + body,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT)


class HealthTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.previous = '{"servers":[{"name":"previous","chosen":true}]}'
        for name in ("bench.json", "geo.json"):
            (self.folder / name).write_text(self.previous)
        (self.folder / "state").write_text("last_bench=123\nprovider_hash=previous\n")

    def run_mock(self, body):
        return run_script(self.folder, """
            sleep() { echo "$1" >> pauses; }
            api_code() { echo 204; }
            api() { echo '{"proxies":[{"name":"test","history":[{"delay":41}]}]}'; }
            set_filter() { echo "unexpected install" >> installed; return 1; }
            curl() { echo 0; }
        """ + body)

    def test_incomplete_or_failed_probes_preserve_selection(self):
        for case, message in [
            ("""api() { echo '{"proxies":[{"name":"A","history":[],"alive":true}]}'; }""", "без результата"),
            ("""api() { echo '{"proxies":[{"name":"A","history":[{"delay":0}]}]}'; }""", "Ни один из 1"),
            ("api_code() { echo 503; }", "получить результаты"),
            ("api() { echo invalid; }", "получить результаты"),
            ("api() { echo '{}'; }", "получить результаты"),
        ]:
            with self.subTest(message=message):
                (self.folder / "pauses").write_text("")
                result = self.run_mock(case + "\nbench")
                self.assertNotEqual(0, result.returncode)
                self.assertEqual(["10", "30"], (self.folder / "pauses").read_text().splitlines())
                self.assertIn(message, (self.folder / "state").read_text())
                self.assert_prior_selection()

    def assert_prior_selection(self):
        self.assertFalse((self.folder / "installed").exists())
        self.assertIn("last_bench=123\nprovider_hash=previous\n", (self.folder / "state").read_text())
        for name in ("bench.json", "geo.json"):
            self.assertEqual(self.previous, (self.folder / name).read_text())

    def test_google_failure_preserves_previous_selection(self):
        for reply in ("echo 302", "echo 200", "echo 429", "echo 000; return 28", "echo 204; return 1"):
            with self.subTest(reply=reply):
                result = self.run_mock("""
                    BENCH_PORT=17899
                    curl() {
                        case "$*" in
                            *google.com*) %s ;;
                            *) echo 10000000 ;;
                        esac
                    }
                    bench
                """ % reply)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("www.google.com", (self.folder / "state").read_text())
                self.assert_prior_selection()

    def test_google_is_mandatory_only_for_best_and_backfills_in_speed_order(self):
        result = self.run_mock("""
            BENCH_PORT=17899; CANDIDATES=4
            api() { echo '{"proxies":[{"name":"A","history":[{"delay":10}]},
                {"name":"B","history":[{"delay":20}]},{"name":"C","history":[{"delay":30}]},
                {"name":"D","history":[{"delay":40}]}]}'; }
            api_code() {
                if [ "$1" = PUT ]; then printf '%s' "$3" | jq -r .name > node; fi
                echo 204
            }
            curl() {
                n="$(cat node)"
                case "$*" in
                    *google.com*)
                        echo "$n $*" >> probes
                        case "$n" in
                            D) echo 403 ;;
                            B) if [ -f tried ]; then echo 204; else touch tried; return 28; fi ;;
                            *) echo 204 ;;
                        esac ;;
                    *) case "$n" in D) echo 9000000 ;; B) echo 8000000 ;; C) echo 7000000 ;; A) echo 6000000 ;; esac ;;
                esac
            }
            set_filter() { echo "$1" > installed; }
            provider_hash() { echo updated; }
            geo() { cut -f2 "$1" > geo_candidates; }
            bench
        """)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual("^(?:B|C)$", (self.folder / "installed").read_text().strip())
        self.assertEqual(["A", "B", "C", "D"], (self.folder / "geo_candidates").read_text().splitlines())
        rows = json.loads((self.folder / "bench.json").read_text())["servers"]
        self.assertEqual(["B", "C"], [r["name"] for r in rows if r["chosen"]])
        probes = (self.folder / "probes").read_text().splitlines()
        self.assertEqual(["D", "D", "B", "B", "C"], [p.split()[0] for p in probes])
        for probe in probes:
            self.assertIn("socks5h://127.0.0.1:17899", probe)
            self.assertIn("https://www.google.com/generate_204", probe)
            self.assertNotIn("-k", probe)
            self.assertNotIn("-L", probe)

    def test_failed_selector_cannot_reuse_previous_server_for_google(self):
        result = self.run_mock("""
            echo candidate > ranked
            api_code() { echo 503; }
            curl() { touch unexpected; echo 204; }
            google_winners ranked > chosen
        """)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertFalse((self.folder / "unexpected").exists())
        self.assertEqual("", (self.folder / "chosen").read_text())

    def test_slow_download_keeps_prior_result_and_timestamp(self):
        result = self.run_mock("bench")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Мбит/с", (self.folder / "state").read_text())
        self.assert_prior_selection()

    def test_refresh_only_if_needed_on_activation(self):
        (self.folder / "cache").write_text("fixture")
        result = self.run_mock("""
            cache_path() { echo cache; }
            stat() { date +%s; }
            refresh_once() { echo REFRESH; }
            bench() { echo BENCH; }
            cmd_daily initial
            cmd_daily daily
            stat() { echo 123; }
            cmd_daily initial
        """)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual(["BENCH", "REFRESH", "BENCH", "REFRESH", "BENCH"],
                         [s for s in result.stdout.splitlines() if s in ("BENCH", "REFRESH")])

    def test_dual_wait_for_second_and_sort_only_positive_latest(self):
        result = self.run_mock("""
            PROVIDERS="xk-sub xk-sub-2"
            api() {
                if [ "$2" = /providers/proxies/xk-sub ]; then
                    echo '{"proxies":[{"name":"A","history":[{"delay":41}]},{"name":"C","history":[{"delay":1},{"delay":0}]}]}'
                elif [ ! -s pauses ]; then
                    echo '{"proxies":[{"name":"B","history":[]}]}'
                else
                    echo '{"proxies":[{"name":"B","history":[{"delay":22}]}]}'
                fi
            }
            health_candidates candidates last_error
        """)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual("10\n", (self.folder / "pauses").read_text())
        self.assertEqual("22\tB\n41\tA\n", (self.folder / "candidates").read_text())

    def test_replacement_during_retry_cancels_the_old_run(self):
        result = self.run_mock("""
            api_code() { echo 503; }
            provider_file() { if [ -f pauses ]; then echo new; else echo fixture; fi; }
            bench
        """)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("10\n", (self.folder / "pauses").read_text())
        self.assert_prior_selection()

    def test_reloaded_filter_does_not_erase_geo_candidates(self):
        result = self.run_mock("""
            GEO_N=1; GEO_MAX_TESTS=1
            set_filter() { touch reloaded; }
            has_group() { return 0; }
            set_group_filter() { echo "$1" > applied; }
            api() {
                if [ -f reloaded ]; then echo '{"proxies":[{"name":"test","history":[]}]}'
                else echo '{"proxies":[{"name":"test","history":[{"delay":42}]}]}'; fi
            }
            curl() { case "$*" in *google.com*) echo 204 ;; *) echo 10000000 ;; esac; }
            geo_ok() { return 0; }
            provider_hash() { echo newly_tested; }
            bench
        """)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual("SUB-GEO", (self.folder / "applied").read_text().strip())
        self.assertTrue(json.loads((self.folder / "geo.json").read_text())["servers"][0]["ok"])
        self.assertTrue(json.loads((self.folder / "bench.json").read_text())["servers"][0]["chosen"])

    @unittest.skipUnless(BINARY, "Run with yq on the Mihomo test path")
    def test_nodes_without_endpoint_are_not_duplicates(self):
        (self.folder / "nodes").write_text("""proxies:
  - {name: first, type: direct}
  - {name: second, type: direct}
  - {name: normal, server: example.org, port: 443}
""")
        result = self.run_mock("cache_path() { echo nodes; }\nserver_map_one xk-sub")
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual("normal\texample.org:443", result.stdout.strip())

    def test_zero_on_first_probe_can_recover_on_third_attempt(self):
        result = self.run_mock("""
            api() {
                if [ -f pauses ] && grep -q '^30$' pauses; then delay=63; else delay=0; fi
                printf '{"proxies":[{"name":"test","history":[{"delay":%s}]}]}' "$delay"
            }
            health_candidates candidates last_error
        """)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual("10\n30\n", (self.folder / "pauses").read_text())
        self.assertEqual("63\ttest\n", (self.folder / "candidates").read_text())
