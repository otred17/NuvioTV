"""Local-only BitTorrent fixture. No public tracker, external peers or protected media."""
import sys
import time
import threading
import struct
import hashlib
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
# A private torrent disables libtorrent's ut_metadata plugin. A magnet-only
# client cannot bootstrap it, even if TCP and the tracker work. The fixture
# is still local-only: the seed disables DHT and discovery, and the tracker
# advertises only the runner peer.
torrent.set_priv(False)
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
# Verify the actual BEP 9 metadata exchange before spending time building
# or booting Android. A TCP connection alone cannot detect a private seed.
def verify_metadata_exchange():
    expected_hash = bytes.fromhex(str(info.info_hash()))
    protocol = b"\x13BitTorrent protocol"
    reserved = b"\x00" * 5 + b"\x10" + b"\x00" * 2
    with socket.create_connection((peer_host, peer_port), timeout=10) as sock:
        sock.settimeout(10)
        def read_exact(size):
            data = bytearray()
            while len(data) < size:
                part = sock.recv(size - len(data))
                if not part:
                    raise RuntimeError("Seed closed metadata preflight connection")
                data.extend(part)
            return bytes(data)
        def send_message(payload):
            sock.sendall(struct.pack("!I", len(payload)) + payload)
        def next_message():
            size = struct.unpack("!I", read_exact(4))[0]
            if size > 65536:
                raise RuntimeError("Unexpected metadata preflight message size")
            return read_exact(size)
        sock.sendall(protocol + reserved + expected_hash + b"-FM0001-PREFLIGHT001")
        handshake = read_exact(68)
        assert handshake[:20] == protocol and handshake[28:48] == expected_hash
        assert handshake[25] & 0x10, "Seed does not support extension protocol"
        send_message(b"\x14\x00" + lt.bencode({b"m": {b"ut_metadata": 1}}))
        deadline = time.monotonic() + 15
        metadata_size = None
        unchoked = False
        while time.monotonic() < deadline:
            message = next_message()
            if message == b"\x01":
                unchoked = True
            elif message == b"\x00":
                unchoked = False
            elif message[:2] == b"\x14\x00":
                extensions = lt.bdecode(message[2:])
                remote_id = extensions.get(b"m", {}).get(b"ut_metadata", 0)
                metadata_size = extensions.get(b"metadata_size", 0)
                assert 0 < remote_id < 256, "Seed does not advertise ut_metadata"
                assert 0 < metadata_size <= 16384, "Unexpected fixture metadata size"
                send_message(bytes([20, remote_id]) + lt.bencode({b"msg_type": 0, b"piece": 0}))
            elif message[:2] == b"\x14\x01" and metadata_size:
                metadata = message[-metadata_size:]
                header = lt.bdecode(message[2:-metadata_size])
                assert header[b"msg_type"] == 1 and header[b"piece"] == 0
                assert hashlib.sha1(metadata).digest() == expected_hash, "Metadata hash mismatch"
                print("BEP9 metadata preflight passed (SHA1 verified)", flush=True)
                # Verify the same seed transfers actual bytes, not merely metadata.
                send_message(b"\x02")  # interested
                deadline = time.monotonic() + 15
                if unchoked:
                    send_message(b"\x06" + struct.pack("!III", 0, 0, fixture.stat().st_size))
                while time.monotonic() < deadline:
                    reply = next_message()
                    if reply == b"\x01":  # unchoke
                        send_message(b"\x06" + struct.pack("!III", 0, 0, fixture.stat().st_size))
                    elif reply[:1] == b"\x07":
                        assert struct.unpack("!II", reply[1:9]) == (0, 0)
                        assert reply[9:] == fixture.read_bytes(), "Fixture piece mismatch"
                        print("BEP3 piece preflight passed (all bytes verified)", flush=True)
                        return
                raise RuntimeError("No verified piece response from seed")
        raise RuntimeError("No verified metadata response from seed")

verify_metadata_exchange()
# Marker is atomically created only after seed and metadata are ready.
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
