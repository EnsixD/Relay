"""Build the shared routing index from verified Loyalsoldier DAT snapshots.

Run python routing/compile_geo.py [directory containing both DAT files].
To refresh, review both upstream .sha256sum files and update SHA256 below.
"""
import hashlib
import ipaddress
import struct
import sys
import urllib.request
from pathlib import Path

BASE = "https://raw.githubusercontent.com/Loyalsoldier/v2ray-rules-dat/release/"
SHA256 = {
    "geoip.dat": "3886f20a9b8bc0f3e0eddac56b400f6d2a8ea1b31a2537d59e9872ae7826070d",
    "geosite.dat": "908330c5c5a0febb2049a21e38399638171241d2f8ddd8b8b71f42acad227243",
}
ASSETS = Path(__file__).parent


def snapshot(name):
    if len(sys.argv) > 1:
        data = (Path(sys.argv[1]) / name).read_bytes()
    else:
        with urllib.request.urlopen(BASE + name, timeout=90) as response:
            data = response.read()
    if hashlib.sha256(data).hexdigest() != SHA256[name]:
        raise ValueError(f"Unexpected digest for {name}. Check the upstream release.")
    return data


def fields(data):
    """V2Ray GeoIPList / GeoSiteList use length-delimited fields and varints."""
    pos = 0

    def varint():
        nonlocal pos
        value = 0
        for shift in range(0, 70, 7):
            byte = data[pos]
            pos += 1
            value |= (byte & 127) << shift
            if byte < 128:
                return value
        raise ValueError("Invalid varint")

    while pos < len(data):
        tag = varint()
        if tag & 7 == 0:
            value = varint()
        elif tag & 7 == 2:
            size = varint()
            if size > len(data) - pos:
                raise ValueError("Truncated field")
            value = data[pos:pos + size]
            pos += size
        else:
            raise ValueError(f"Unsupported field tag {tag}")
        yield tag >> 3, value


def entries(name, groups):
    missing = set(groups)
    for field, group in fields(snapshot(name)):
        if field != 1:
            continue
        key = next(value.decode("ascii") for tag, value in fields(group) if tag == 1)
        if key in missing:
            missing.remove(key)
            for tag, value in fields(group):
                if tag == 2:
                    yield dict(fields(value))
                elif tag == 3 and value and name == "geoip.dat":
                    raise ValueError("Reverse match is unsupported")
    if missing:
        raise ValueError(f"Missing groups {missing}")


def main():
    ranges = {4: [], 6: []}
    for item in entries("geoip.dat", ["RU", "PRIVATE"]):
        network = ipaddress.ip_network((item[1], item.get(2, 0)))
        ranges[network.version].append(network)

    domains = set()
    for item in entries("geosite.dat", ["CATEGORY-RU", "TLD-RU", "PRIVATE", "CATEGORY-GAMES"]):
        kind = item.get(1, 0)
        if kind not in (1, 2, 3) or not item[2].isascii():
            raise ValueError(f"Unsupported domain {item}")
        # Reserved example names exercise custom rules and proxy fallback in Relay.
        if item[2] not in (b"example", b"test", b"invalid"):
            domains.add((kind, item[2]))

    out = bytearray(b"RLY1")
    for version, networks in ranges.items():
        merged = list(ipaddress.collapse_addresses(networks))
        print(f"IPv{version}: {len(merged)} ranges")
        out.extend(struct.pack(">I", len(merged)))
        for net in merged:
            out.extend(net.network_address.packed + net.broadcast_address.packed)

    print(f"GeoSite: {len(domains)} rules")
    out.extend(struct.pack(">I", len(domains)))
    for kind, value in sorted(domains):
        out.extend(struct.pack(">BH", kind, len(value)) + value)
    (ASSETS / "routing.bin").write_bytes(out)
    (ASSETS / "routing-sources.txt").write_text(
        "Loyalsoldier/v2ray-rules-dat (GPL-3.0, see Loyalsoldier-LICENSE.txt)\n"
        "https://github.com/Loyalsoldier/v2ray-rules-dat\n"
        "Includes GeoLite2 data created by MaxMind, available from https://www.maxmind.com/\n"
        "Domain data includes https://github.com/v2fly/domain-list-community\n"
        "Converted by routing/compile_geo.py into an offline index of GeoIP RU, PRIVATE\n"
        "and GeoSite CATEGORY-RU, TLD-RU, PRIVATE, CATEGORY-GAMES, excluding example/test/invalid TLDs.\n" +
        "".join(f"{BASE}{name}\nSHA256 {digest}\n" for name, digest in SHA256.items()),
        encoding="utf-8", newline="\n")


if __name__ == "__main__":
    main()
