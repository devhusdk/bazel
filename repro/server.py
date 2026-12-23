import http.server, threading, time

lock = threading.Lock()
running = most = 0

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        global running, most
        with lock:
            running += 1
            if running > most:
                most = running
                print("requests at once:", most, flush=True)
        time.sleep(0.2)
        with lock:
            running -= 1
        self.send_response(200)
        self.send_header("Content-Length", "2")
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *args):
        pass

class Server(http.server.ThreadingHTTPServer):
    request_queue_size = 1024

Server(("127.0.0.1", 8000), Handler).serve_forever()
