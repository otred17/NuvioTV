"""Local-only BitTorrent fixture. No public tracker, external peers or protected media."""
import sys
import time
import threading
import struct
import socket
from pathlib import Path
from http.server import HTTPServer, BaseHTTPRequestHandler
import libtorrent as lt

assets = Path(sys.argv[1]).resolve()
fixture = assets / "filmr-playback-fixture.mp4"
peer_port = 19681
tracker_port = 19682
tracker_url = f"http://10.0.2.2:{tracker_port}/announce"

class Tracker(BaseHTTPRequestHandler):
    def do_GET(self):
        if not self.path.startswith("/announce?"):
            self.send_error(404)
            return
        peer = socket.inet_aton("10.0.2.2") + struct.pack("!H", peer_port)
        body = b"d8:intervali10e5:peers6:" + peer + b"e"
        self.send_response(200)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

tracker = HTTPServer(("0.0.0.0", tracker_port), Tracker)
threading.Thread(target=tracker.serve_forever, daemon=True).start()
files = lt.file_storage()
files.add_file(fixture.name, fixture.stat().st_size)
torrent = lt.create_torrent(files, 16384, flags=lt.create_torrent.v1_only)
torrent.add_tracker(tracker_url)
torrent.set_priv(True)
lt.set_piece_hashes(torrent, str(assets))
info = lt.torrent_info(torrent.generate())
session = lt.session({"listen_interfaces": f"0.0.0.0:{peer_port}",
                      "enable_dht": False, "enable_lsd": False, "enable_upnp": False,
                      "enable_natpmp": False})
handle = session.add_torrent({"ti": info, "save_path": str(assets)})
deadline = time.monotonic() + 30
while not handle.status().is_seeding:
    if time.monotonic() > deadline:
        raise RuntimeError("Fixture failed to seed")
    time.sleep(.2)
# Marker is atomically created only after seed is ready.
marker = assets / "filmr-test-magnet.txt"
tmp = marker.with_suffix(".tmp")
tmp.write_text(lt.make_magnet_uri(info) + "&x.pe=10.0.2.2%3A19681")
tmp.replace(marker)
print("Local fixture ready", flush=True)
while True:
    for alert in session.pop_alerts():
        print(type(alert).__name__, alert.message(), flush=True)
    time.sleep(2)
