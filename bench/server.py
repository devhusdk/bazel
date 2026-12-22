"""Serves small archives after a fixed delay. Usage: server.py PORT DELAY_S STATS_FILE

STATS_FILE gets the highest number of simultaneous requests and the number of all requests."""
import gzip, io, pathlib, sys, tarfile, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
def archive(name="/r"):
    b = io.BytesIO()
    with gzip.GzipFile(fileobj=b, mode="wb", mtime=0) as g, tarfile.open(fileobj=g, mode="w") as t:
        def add(n, data):
            i = tarfile.TarInfo(n); i.size = len(data); t.addfile(i, io.BytesIO(data))
        add("BUILD.bazel", b'exports_files(["f0"])\n'); add("REPO.bazel", b"")
        for k in range(20): add(f"f{k}", (name * 200).encode())
    return b.getvalue()
DATA = archive()
lock = threading.Lock(); waiting = most = total = 0
class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def do_GET(self):
        global waiting, most, total
        with lock:
            waiting += 1; total += 1; most = max(most, waiting)
            pathlib.Path(sys.argv[3]).write_text(f"{most} {total}")
        d = DATA; time.sleep(float(sys.argv[2]))
        with lock: waiting -= 1
        self.send_response(200); self.send_header("Content-Length", str(len(d))); self.end_headers(); self.wfile.write(d)
    def log_message(self, *a): pass
class S(ThreadingHTTPServer): request_queue_size = 1024; daemon_threads = True
if __name__ == "__main__": S(("0.0.0.0", int(sys.argv[1])), H).serve_forever()
