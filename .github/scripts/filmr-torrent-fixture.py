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
# Android's 10.0.2.2 aliases the host loopback. Advertising it as a peer
# can be filtered as a local/self endpoint by the client. Use the runner's
# routable interface for the BitTorrent connection, not the loopback alias.
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
    probe.connect(("192.0.2.1", 9))
    peer_host = probe.getsockname()[0]
tracker_url = f"http://10.0.2.2:{tracker_port}/announce"
print(f"Fixture peer address: {peer_host}:{peer_port}", flush=True)

class Tracker(BaseHTTPRequestHandler):
    def do_GET(self):
        if not self.path.startswith("/announce?"):
            self.send_error(404)
            return
        peer = socket.inet_aton(peer_host) + struct.pack("!H", peer_port)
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
session = lt.session({"listen_interfaces": f"{peer_host}:{peer_port}",
                      "alert_mask": int(lt.alert.category_t.error_notification | lt.alert.category_t.peer_notification | lt.alert.category_t.connect_notification | lt.alert.category_t.tracker_notification | lt.alert.category_t.status_notification),
                      "allow_multiple_connections_per_ip": True,
                      "enable_incoming_tcp": True,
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
(assets / "filmr-test-peer.txt").write_text(peer_host)
tmp.write_text(lt.make_magnet_uri(info) + f"&x.pe={peer_host}%3A{peer_port}")
tmp.replace(marker)
print("Local fixture ready", flush=True)
while True:
    for alert in session.pop_alerts():
        print(type(alert).__name__, alert.message(), flush=True)
    time.sleep(2)
