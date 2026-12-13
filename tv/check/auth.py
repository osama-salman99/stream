"""A stand-in for the sign-in service's loopback /api/me, for the TV check's test copy of Stream only.

Stream holds no signing key: it asks the sign-in service who a cookie belongs to. This answers the one cookie
server.sh made as the owner, and anything else with the real service's 401.

Usage: auth.py <port> <cookie file>
"""
import http.server
import json
import sys

PORT = int(sys.argv[1])
with open(sys.argv[2]) as f:
    COOKIE = f.read().strip()


class Me(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != '/api/me':
            self.send_error(404)
            return
        sent = None
        for part in (self.headers.get('Cookie') or '').split(';'):
            name, _, value = part.strip().partition('=')
            if name == 'osmosis_sso':
                sent = value
        if sent == COOKIE:
            status, body = 200, {'user': 'owner', 'owner': True, 'role': 'osmosis', 'privileges': ['*']}
        else:
            status, body = 401, {'user': None, 'role': None, 'privileges': []}
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


http.server.ThreadingHTTPServer(('127.0.0.1', PORT), Me).serve_forever()
