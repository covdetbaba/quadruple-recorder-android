"""
Find a Wear OS watch's wireless-debugging ports on the local network, without connecting to them.

    python tools/watch_adb.py [PC address on the watch's network] [seconds]

Installing the watch app needs adb over Wi-Fi (Wear OS has no USB port for it). The watch opens a new random
pairing port every time "Pair new device" is shown, and a connect port for adb connect. Both are announced over
multicast DNS (mDNS). This tool asks for those announcements and prints one line per service:

    pairing 192.168.137.54 39525  (adb-..._adb-tls-pairing._tcp.local)
    connect 192.168.137.54 46149  (adb-..._adb-tls-connect._tcp.local)

It never opens a connection to the watch: a stray connection to the pairing port can end the pairing screen.
The default PC address 192.168.137.1 is the PC's own address on a Windows mobile hotspot. Python 3 only.
"""
import socket
import struct
import sys
import time

IFACE = sys.argv[1] if len(sys.argv) > 1 else "192.168.137.1"
SECONDS = float(sys.argv[2]) if len(sys.argv) > 2 else 4.0
SERVICES = ["_adb-tls-pairing._tcp.local", "_adb-tls-connect._tcp.local"]


def qname(name):
    out = b""
    for part in name.split("."):
        out += bytes([len(part)]) + part.encode()
    return out + b"\x00"


def query():
    hdr = struct.pack("!HHHHHH", 0, 0, len(SERVICES), 0, 0, 0)
    body = b""
    for s in SERVICES:
        body += qname(s) + struct.pack("!HH", 12, 0x8001)  # PTR record, class IN with the unicast-response bit
    return hdr + body


def read_name(data, off):
    labels = []
    jumped = False
    end = off
    for _ in range(64):
        n = data[off]
        if n == 0:
            off += 1
            break
        if n & 0xC0 == 0xC0:  # a compressed name: continue at the pointer
            ptr = ((n & 0x3F) << 8) | data[off + 1]
            if not jumped:
                end = off + 2
            jumped = True
            off = ptr
            continue
        labels.append(data[off + 1:off + 1 + n].decode(errors="replace"))
        off += 1 + n
    if not jumped:
        end = off
    return ".".join(labels), end


def parse(data):
    """The SRV records (service name, target, port) of one mDNS answer."""
    out = []
    qd, an, ns, ar = struct.unpack("!HHHH", data[4:12])
    off = 12
    for _ in range(qd):
        _, off = read_name(data, off)
        off += 4
    for _ in range(an + ns + ar):
        name, off = read_name(data, off)
        rtype, _, _, rdlen = struct.unpack("!HHIH", data[off:off + 10])
        off += 10
        if rtype == 33:
            _, _, port = struct.unpack("!HHH", data[off:off + 6])
            target, _ = read_name(data, off + 6)
            out.append((name, target, port))
        off += rdlen
    return out


def main():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(IFACE))
    s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
    s.bind((IFACE, 0))
    s.settimeout(0.3)
    q = query()
    seen = {}
    t_end = time.time() + SECONDS
    last_send = 0.0
    while time.time() < t_end:
        if time.time() - last_send > 1.0:
            s.sendto(q, ("224.0.0.251", 5353))
            last_send = time.time()
        try:
            data, addr = s.recvfrom(9000)
        except socket.timeout:
            continue
        try:
            for name, _, port in parse(data):
                kind = "pairing" if "_adb-tls-pairing" in name else ("connect" if "_adb-tls-connect" in name else None)
                if kind:
                    seen[(kind, addr[0], port)] = name
        except (IndexError, struct.error):  # a malformed answer: skip it
            pass
    if not seen:
        print("no ADB service announced (is Wireless debugging on, and is the watch on this network?)")
    for (kind, host, port), name in sorted(seen.items()):
        print(f"{kind} {host} {port}  ({name})")


if __name__ == "__main__":
    main()
