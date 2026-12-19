# Test-only fault-injecting proxy between Kratos and MP (47254 -> 47251).
import http.server
import json
import socketserver
import sys
import threading
import time
import urllib.error
import urllib.request
MP = "http://127.0.0.1:47251"
state = {"delay": {}, "fail": {}, "steal": None, "token": None, "log": []}
class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    def log_message(self, format, *args): pass
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0); body = self.rfile.read(n)
        if self.path == "/__ctl":
            d = json.loads(body)
            if d.get("reset"): state.update(delay={}, fail={}, steal=None)
            for k in ("delay", "fail", "steal", "token"):
                if k in d: state[k] = d[k]
            return self.out(200, b"{}")
        if self.path == "/__log":
            return self.out(200, json.dumps(state["log"]).encode())
        short = self.path.split("/kratos/")[-1]
        state["log"].append(short)
        if short in state["delay"]: time.sleep(state["delay"][short])
        if short in state["fail"]: return self.out(state["fail"][short], b'{"err":"injected"}')
        if short == "subjects" and state["steal"]:
            login = state["steal"]; state["steal"] = None
            r = urllib.request.Request(MP + "/managementportal/api/subjects", method="POST",
                data=json.dumps({"login": login, "externalId": "stolen", "project": {"projectName": "t6-ongoing"}}).encode(),
                headers={"Content-Type": "application/json", "Authorization": "Bearer " + state["token"]})
            try: urllib.request.urlopen(r)
            except urllib.error.HTTPError as e: pass
        hdr = {k: v for k, v in self.headers.items() if k.lower() not in ("host", "content-length")}
        r = urllib.request.Request(MP + self.path, data=body, method="POST", headers=hdr)
        try:
            resp = urllib.request.urlopen(r, timeout=120); self.out(resp.status, resp.read())
        except urllib.error.HTTPError as e: self.out(e.code, e.read())
        except Exception as e: self.out(502, str(e).encode())
    def out(self, code, b):
        self.send_response(code); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
class S(socketserver.ThreadingMixIn, http.server.HTTPServer): daemon_threads = True
S(("0.0.0.0", 47254), H).serve_forever()
