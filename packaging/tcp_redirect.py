#!/usr/bin/python3 -I
"""Polkit helper. Only the invoking user's outbound TCP, for the lifetime of stdin."""
import os
import sys


def rules(uid, port, scope):
    return f'''create table inet relay_ai_{uid} {{
    flags owner;
    chain proxy {{
        type nat hook output priority dstnat; policy accept;
        meta skuid != {uid} return
        meta l4proto tcp socket cgroupv2 level 4 "{scope}" return
        fib daddr type local return
        ip daddr {{ 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/3 }} return
        ip6 daddr {{ ::/128, ::1/128, fc00::/7, fe80::/10, ff00::/8 }} return
        meta skuid {uid} tcp dport != 53 redirect to :{port}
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
