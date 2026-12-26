# A pretend app: notes which buttons reached it. Only for trying Notified out.
from http.server import BaseHTTPRequestHandler, HTTPServer
class H(BaseHTTPRequestHandler):
    def do_POST(self):
        print("GOT", self.path, flush=True); self.send_response(200); self.end_headers()
    def log_message(self, *a): pass
HTTPServer(("", 9000), H).serve_forever()
