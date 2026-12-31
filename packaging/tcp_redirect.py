#!/usr/bin/python3 -I
"""Polkit helper. Only the invoking user's outbound TCP + Meta QUIC->TCP fallback, for the lifetime of stdin."""
import os
import sys

# Verified RIR-allocated Meta Platforms IP blocks (AS32934, AS54115, AS63293).
META_IPV4 = (
    '31.13.24.0/21',
    '31.13.64.0/18',
    '45.64.40.0/22',
    '57.141.0.0/16',
    '57.142.0.0/15',
    '57.144.0.0/14',
    '57.148.0.0/15',
    '66.220.144.0/20',
    '69.63.176.0/20',
    '69.171.224.0/19',
    '74.119.76.0/22',
    '102.132.96.0/19',
    '102.221.188.0/22',
    '103.4.96.0/22',
    '129.134.0.0/16',
    '157.240.0.0/16',
    '163.70.128.0/17',
    '163.77.128.0/17',
    '163.114.128.0/20',
    '173.252.64.0/18',
    '179.60.192.0/22',
    '185.60.216.0/22',
    '185.89.216.0/22',
    '199.201.64.0/22',
    '204.15.20.0/22',
)

META_IPV6 = (
    '2620:0:1c00::/40',
    '2620:10d:c090::/44',
    '2a03:2880::/29',
    '2c0f:ef78::/32',
)


def rules(uid, port, scope):
    v4 = ', '.join(META_IPV4)
    v6 = ', '.join(META_IPV6)
    return f'''create table inet relay_ai_{uid} {{
    flags owner;
    set meta_v4 {{
        type ipv4_addr;
        flags interval;
        auto-merge;
        elements = {{ {v4} }}
    }}
    set meta_v6 {{
        type ipv6_addr;
        flags interval;
        auto-merge;
        elements = {{ {v6} }}
    }}
    chain proxy {{
        type nat hook output priority dstnat; policy accept;
        meta skuid != {uid} return
        meta l4proto tcp socket cgroupv2 level 4 "{scope}" return
        fib daddr type local return
        ip daddr {{ 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/3 }} return
        ip6 daddr {{ ::/128, ::1/128, fc00::/7, fe80::/10, ff00::/8 }} return
        meta skuid {uid} tcp dport != 53 redirect to :{port}
    }}
    chain meta_quic {{
        type filter hook output priority filter; policy accept;
        meta l4proto != udp return
        udp dport != 443 return
        meta skuid != {uid} return
        socket cgroupv2 level 4 "{scope}" return
        ip daddr @meta_v4 reject with icmpx type port-unreachable
        ip6 daddr @meta_v6 reject with icmpx type port-unreachable
    }}
}}
'''


def serve(uid, port, scope):
    from nftables import Nftables
    # The kernel deletes an owner table when this netlink socket goes away,
    # even on SIGKILL. Never flush or edit another program's firewall rules.
    nft = Nftables()
    status, _, error = nft.cmd(rules(uid, port, scope))
    if status:
        sys.exit(error)
    print('READY', flush=True)
    os.read(0, 1)


if __name__ == '__main__':
    uid = int(os.environ['PKEXEC_UID'])
    port = int(sys.argv[1])
    if os.geteuid() != 0 or uid <= 0 or not 1024 <= port <= 65535:
        sys.exit(1)
    serve(uid, port, f'user.slice/user-{uid}.slice/user@{uid}.service/relayai.slice')
