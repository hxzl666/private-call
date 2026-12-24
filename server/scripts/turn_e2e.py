#!/usr/bin/env python3
"""TURN relay e2e against a real coturn, stdlib only.

Usage: turn_e2e.py <host> <port> <username> <credential> <realm>
Two allocations with REST credentials, ChannelBind each other, then
ChannelData both ways. Proves credential interop + actual relaying.
"""
import hashlib, hmac, os, socket, struct, sys

MAGIC = 0x2112A442

def attr(t, v):
    pad = (4 - len(v) % 4) % 4
    return struct.pack(">HH", t, len(v)) + v + b"\x00" * pad

def parse(data):
    typ, length, magic, tid = struct.unpack(">HHI12s", data[:20])
    attrs, off = {}, 20
    while off + 4 <= 20 + length:
        t, l = struct.unpack(">HH", data[off:off + 4])
        attrs[t] = data[off + 4:off + 4 + l]
        off += 4 + l + ((4 - l % 4) % 4)
    return typ, tid, attrs

def xor_addr(v, tid):
    port = struct.unpack(">H", v[2:4])[0] ^ (MAGIC >> 16)
    ip = bytes(b ^ m for b, m in zip(v[4:8], struct.pack(">I", MAGIC)))
    return socket.inet_ntoa(ip), port

class Turn:
    def __init__(self, host, port, username, credential, realm):
        self.server = (host, port)
        self.username, self.realm = username, realm
        self.key = hashlib.md5(f"{username}:{realm}:{credential}".encode()).digest()
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.settimeout(5)
        self.nonce = None
        self.relayed = None

    def request(self, typ, extra=b"", auth=True):
        tid = os.urandom(12)
        body = extra
        if auth:
            body += attr(0x0006, self.username.encode())
            body += attr(0x0014, self.realm.encode())
            body += attr(0x0015, self.nonce)
            # MESSAGE-INTEGRITY over header (length incl. MI attr) + body
            header = struct.pack(">HHI12s", typ, len(body) + 24, MAGIC, tid)
            mi = hmac.new(self.key, header + body, hashlib.sha1).digest()
            body += attr(0x0008, mi)
        msg = struct.pack(">HHI12s", typ, len(body), MAGIC, tid) + body
        self.sock.sendto(msg, self.server)
        data, _ = self.sock.recvfrom(65535)
        return parse(data)

    def allocate(self):
        # Unauthenticated first to learn realm/nonce.
        typ, tid, attrs = self.request(0x0003, attr(0x0019, b"\x11\x00\x00\x00"), auth=False)
        assert typ == 0x0113, hex(typ)  # Allocate error
        self.nonce = attrs[0x0015]
        realm = attrs[0x0014].decode()
        assert realm == self.realm, (realm, self.realm)
        typ, tid, attrs = self.request(0x0003, attr(0x0019, b"\x11\x00\x00\x00"))
        assert typ == 0x0103, hex(typ)  # Allocate success
        self.relayed = xor_addr(attrs[0x0016], tid)
        return self.relayed

    def channel_bind(self, channel, peer):
        ip, port = peer
        xport = port ^ (MAGIC >> 16)
        xip = bytes(b ^ m for b, m in zip(socket.inet_aton(ip), struct.pack(">I", MAGIC)))
        peer_attr = attr(0x0012, struct.pack(">BBH", 0, 1, xport) + xip)
        chan_attr = attr(0x000C, struct.pack(">HH", channel, 0))
        typ, _, attrs = self.request(0x0009, chan_attr + peer_attr)
        if typ != 0x0109:
            err = attrs.get(0x0009, b"")
            code = (err[2] & 0x07) * 100 + err[3] if len(err) >= 4 else -1
            raise AssertionError(f"ChannelBind failed type={hex(typ)} code={code} reason={err[4:]!r}")

    def send_channel(self, channel, payload):
        self.sock.sendto(struct.pack(">HH", channel, len(payload)) + payload, self.server)

    def recv_channel(self):
        data, _ = self.sock.recvfrom(65535)
        channel, length = struct.unpack(">HH", data[:4])
        return channel, data[4:4 + length]

def main():
    host, port, username, credential, realm = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4], sys.argv[5]
    a = Turn(host, port, username, credential, realm)
    b = Turn(host, port, username, credential, realm)
    ra, rb = a.allocate(), b.allocate()
    print(f"allocated relay A={ra} B={rb}")
    a.channel_bind(0x4000, rb)
    b.channel_bind(0x4001, ra)
    a.send_channel(0x4000, b"ping-from-a")
    ch, payload = b.recv_channel()
    assert payload == b"ping-from-a", payload
    b.send_channel(0x4001, b"pong-from-b")
    ch, payload = a.recv_channel()
    assert payload == b"pong-from-b", payload
    print("TURN RELAY E2E PASS")

if __name__ == "__main__":
    main()
