"""Philips Hue bridge: discovery, pairing, CLIP v2 and Entertainment streaming (DTLS-PSK via OpenSSL 3 / ctypes)."""
import ctypes
import ctypes.util
import glob
import http.client
import json
import os
import socket
import ssl
import struct
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
HUE_CRED_FILE = os.path.join(HERE, "hue_credentials.json")

_ctx = ssl.create_default_context()
_ctx.check_hostname = False
_ctx.verify_mode = ssl.CERT_NONE  # bridge uses a self-signed certificate


# ---------------------------------------------------------------- discovery
def discover_bridge(timeout=4):
    """Return the IP of the first Hue bridge found via mDNS, or the meethue cloud fallback."""
    try:
        from zeroconf import Zeroconf, ServiceBrowser
        found = []

        class L:
            def add_service(self, zc, t, name):
                info = zc.get_service_info(t, name)
                if info and info.parsed_addresses():
                    found.append(info.parsed_addresses()[0])

            def update_service(self, *a):
                pass

            def remove_service(self, *a):
                pass

        zc = Zeroconf()
        ServiceBrowser(zc, "_hue._tcp.local.", L())
        t0 = time.time()
        while not found and time.time() - t0 < timeout:
            time.sleep(0.1)
        zc.close()
        if found:
            return found[0]
    except ImportError:
        pass
    try:
        with urllib.request.urlopen("https://discovery.meethue.com", timeout=5) as r:
            data = json.load(r)
            if data:
                return data[0]["internalipaddress"]
    except Exception:
        pass
    return None


# ---------------------------------------------------------------- REST
class Bridge:
    def __init__(self, ip, app_key=None, client_key=None):
        self.ip, self.app_key, self.client_key = ip, app_key, client_key
        self.conn = None

    def close(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except OSError:
                pass
            self.conn = None

    def _req(self, method, path, body=None):
        for attempt in (0, 1):
            try:
                if self.conn is None:
                    self.conn = http.client.HTTPSConnection(self.ip, 443, context=_ctx, timeout=5)
                h = {"Content-Type": "application/json"}
                if self.app_key:
                    h["hue-application-key"] = self.app_key
                self.conn.request(method, path, body=json.dumps(body) if body is not None else None, headers=h)
                r = self.conn.getresponse()
                return r.status, json.loads(r.read() or b"null")
            except (http.client.HTTPException, OSError):
                self.close()
                if attempt:
                    raise

    def get(self, res):
        return self._req("GET", "/clip/v2/resource/" + res)

    def put(self, res, body):
        return self._req("PUT", "/clip/v2/resource/" + res, body)

    def entertainment_configurations(self):
        s, r = self.get("entertainment_configuration")
        return r.get("data", []) if isinstance(r, dict) else []


def pair_bridge(ip, wait=60):
    """Poll POST /api until the link button is pressed. Saves hue_credentials.json."""
    b = Bridge(ip)
    t0 = time.time()
    while time.time() - t0 < wait:
        s, r = b._req("POST", "/api", {"devicetype": "ambihue#mac", "generateclientkey": True})
        if isinstance(r, list) and r and "success" in r[0]:
            cred = {"ip": ip, "app_key": r[0]["success"]["username"], "client_key": r[0]["success"]["clientkey"]}
            with open(HUE_CRED_FILE, "w") as f:
                json.dump(cred, f)
            os.chmod(HUE_CRED_FILE, 0o600)
            return cred
        time.sleep(2)
    return None


def load_bridge():
    with open(HUE_CRED_FILE) as f:
        c = json.load(f)
    return Bridge(c["ip"], c["app_key"], c["client_key"])


# ---------------------------------------------------------------- DTLS via OpenSSL 3
def _find_libssl():
    cands = []
    for pat in ("/opt/homebrew/opt/openssl@3/lib/libssl.3.dylib", "/usr/local/opt/openssl@3/lib/libssl.3.dylib",
                "/usr/lib/x86_64-linux-gnu/libssl.so.3", "/usr/lib/aarch64-linux-gnu/libssl.so.3"):
        cands += glob.glob(pat)
    if sys.platform == "win32":
        for d in (os.path.join(sys.base_prefix, "DLLs"), sys.base_prefix,
                  os.path.join(sys.prefix, "Library", "bin"), os.path.dirname(sys.executable)):
            for pat in ("libssl-3*.dll", "libssl-1_1*.dll"):
                cands += sorted(glob.glob(os.path.join(d, pat)), reverse=True)
        for name in ("libssl-3-x64", "libssl-3", "libssl-1_1-x64", "libssl-1_1"):
            p = ctypes.util.find_library(name)
            if p:
                cands.append(p)
    p = ctypes.util.find_library("ssl")
    if p:
        cands.append(p)
    for c in cands:
        try:
            crypto = None
            cp = os.path.join(os.path.dirname(c), os.path.basename(c).replace("libssl", "libcrypto"))
            if cp != c and os.path.exists(cp):
                crypto = ctypes.CDLL(cp)
            lib = ctypes.CDLL(c)
            lib.DTLS_client_method  # OpenSSL >= 1.1
            if not hasattr(lib, "BIO_new_dgram"):
                if crypto is None:
                    p_cr = ctypes.util.find_library("crypto")
                    if p_cr:
                        crypto = ctypes.CDLL(p_cr)
                crypto.BIO_new_dgram
                return lib, crypto
            return lib, lib
        except (OSError, AttributeError):
            continue
    raise RuntimeError("OpenSSL 3 (libssl) not found. macOS: brew install openssl@3")


PSK_CB = ctypes.CFUNCTYPE(ctypes.c_uint, ctypes.c_void_p, ctypes.c_char_p, ctypes.c_void_p, ctypes.c_uint,
                          ctypes.c_void_p, ctypes.c_uint)


class DTLSClient:
    def __init__(self, ip, identity, psk_hex, port=2100):
        L, C = _find_libssl()
        self.L, self.C = L, C
        vp = ctypes.c_void_p
        L.DTLS_client_method.restype = vp
        L.SSL_CTX_new.restype = vp; L.SSL_CTX_new.argtypes = [vp]
        L.SSL_CTX_ctrl.restype = ctypes.c_long; L.SSL_CTX_ctrl.argtypes = [vp, ctypes.c_int, ctypes.c_long, vp]
        L.SSL_CTX_set_cipher_list.argtypes = [vp, ctypes.c_char_p]
        L.SSL_CTX_set_psk_client_callback.argtypes = [vp, PSK_CB]
        L.SSL_new.restype = vp; L.SSL_new.argtypes = [vp]
        C.BIO_new_dgram.restype = vp; C.BIO_new_dgram.argtypes = [ctypes.c_int, ctypes.c_int]
        C.BIO_ctrl.restype = ctypes.c_long; C.BIO_ctrl.argtypes = [vp, ctypes.c_int, ctypes.c_long, vp]
        L.SSL_set_bio.argtypes = [vp, vp, vp]
        L.SSL_connect.argtypes = [vp]
        L.SSL_get_error.argtypes = [vp, ctypes.c_int]
        L.SSL_write.argtypes = [vp, ctypes.c_char_p, ctypes.c_int]
        L.SSL_shutdown.argtypes = [vp]
        L.SSL_free.argtypes = [vp]
        L.SSL_CTX_free.argtypes = [vp]

        self.identity = identity.encode()
        self.psk = bytes.fromhex(psk_hex)

        def cb(ssl_, hint, ident, max_ident, psk, max_psk):
            ctypes.memmove(ident, self.identity + b"\0", len(self.identity) + 1)
            ctypes.memmove(psk, self.psk, len(self.psk))
            return len(self.psk)

        self._cb = PSK_CB(cb)
        self.ctx = L.SSL_CTX_new(L.DTLS_client_method())
        L.SSL_CTX_ctrl(self.ctx, 123, 0xFEFD, None)  # SSL_CTRL_SET_MIN_PROTO_VERSION = DTLS1_2
        L.SSL_CTX_ctrl(self.ctx, 124, 0xFEFD, None)  # SSL_CTRL_SET_MAX_PROTO_VERSION
        if L.SSL_CTX_set_cipher_list(self.ctx, b"PSK-AES128-GCM-SHA256:@SECLEVEL=0") != 1:
            raise RuntimeError("cipher not available")
        L.SSL_CTX_set_psk_client_callback(self.ctx, self._cb)

        addr = socket.gethostbyname(ip)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        # keep the socket blocking: Python's settimeout() makes the fd non-blocking, which breaks SSL_connect
        self.sock.connect((addr, port))
        self.ssl = L.SSL_new(self.ctx)
        bio = C.BIO_new_dgram(self.sock.fileno(), 0)  # BIO_NOCLOSE
        # BIO_ctrl_dgram_set_connected is not needed for a connect()ed socket on POSIX, but Winsock requires it
        if sys.platform == "win32":
            peer = struct.pack("=H", socket.AF_INET) + struct.pack("!H4s8x", port, socket.inet_aton(addr))
            C.BIO_ctrl(bio, 32, 0, ctypes.create_string_buffer(peer))  # BIO_CTRL_DGRAM_SET_CONNECTED
        L.SSL_set_bio(self.ssl, bio, bio)
        rc = L.SSL_connect(self.ssl)
        if rc != 1:
            raise RuntimeError(f"DTLS handshake failed (SSL_get_error={L.SSL_get_error(self.ssl, rc)})")

    def send(self, data):
        n = self.L.SSL_write(self.ssl, data, len(data))
        if n <= 0:
            raise OSError("DTLS write failed")

    def close(self):
        try:
            self.L.SSL_shutdown(self.ssl)
            self.L.SSL_free(self.ssl)
            self.L.SSL_CTX_free(self.ctx)
        finally:
            self.sock.close()


# ---------------------------------------------------------------- HueStream v2
class EntertainmentStream:
    def __init__(self, bridge, config_id):
        self.bridge, self.config_id = bridge, config_id
        self.seq = 0
        self.dtls = None

    def start(self):
        s, r = self.bridge.put("entertainment_configuration/" + self.config_id, {"action": "start"})
        self.bridge.close()  # free the bridge's HTTPS slot while streaming via UDP/DTLS
        if s != 200:
            raise RuntimeError(f"start streaming failed: {s} {r}")
        time.sleep(0.2)
        try:
            self.dtls = DTLSClient(self.bridge.ip, self.bridge.app_key, self.bridge.client_key)
        except Exception:
            try:
                self.bridge.put("entertainment_configuration/" + self.config_id, {"action": "stop"})
            finally:
                self.bridge.close()
            raise

    def send(self, channels):
        """channels: {channel_id: (r, g, b)} with floats 0..1"""
        msg = bytearray(b"HueStream")
        msg += bytes([2, 0, self.seq & 0xFF, 0, 0, 0, 0])  # version 2.0, seq, reserved, RGB, reserved
        msg += self.config_id.encode()
        for cid, (r, g, b) in channels.items():
            msg += struct.pack(">BHHH", cid, int(max(0, min(1, r)) * 65535), int(max(0, min(1, g)) * 65535),
                               int(max(0, min(1, b)) * 65535))
        self.seq += 1
        self.dtls.send(bytes(msg))

    def stop(self):
        try:
            if self.dtls:
                self.dtls.close()
        finally:
            try:
                self.bridge.put("entertainment_configuration/" + self.config_id, {"action": "stop"})
            finally:
                self.bridge.close()


if __name__ == "__main__":
    if len(sys.argv) >= 2 and sys.argv[1] == "discover":
        print(discover_bridge())
    elif len(sys.argv) >= 2 and sys.argv[1] == "pair":
        ip = sys.argv[2] if len(sys.argv) > 2 else discover_bridge()
        print("Press the link button on the Hue bridge", ip)
        c = pair_bridge(ip)
        print("paired" if c else "timeout - button not pressed")
    else:
        print("usage: hue.py discover | pair [ip]")
