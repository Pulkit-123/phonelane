"""Fake DNS replies and sockets shared by the private DNS tests."""

from __future__ import annotations

import socket
import struct


def _encode_name(domain: str) -> bytes:
    out = bytearray()
    for lbl in domain.strip(".").split("."):
        b = lbl.encode("ascii")
        out.append(len(b))
        out.extend(b)
    out.append(0)
    return bytes(out)


def _make_dns_reply(
    txid: int,
    domain: str,
    qtype: int,
    answers: list[tuple[int, int, bytes]],
    *,
    flags: int = 0x8180,
    compress: bool = True,
) -> bytes:
    qname = _encode_name(domain)
    header = struct.pack("!HHHHHH", txid, flags, 1, len(answers), 0, 0)
    question = qname + struct.pack("!HH", qtype, 1)
    body = bytearray()
    for rtype, ttl, rdata in answers:
        name_wire = b"\xc0\x0c" if compress else qname
        body.extend(name_wire)
        body.extend(struct.pack("!HHIH", rtype, 1, ttl, len(rdata)))
        body.extend(rdata)
    return header + question + bytes(body)


def _ip4(addr: str) -> bytes:
    return socket.inet_pton(socket.AF_INET, addr)


def _ip6(addr: str) -> bytes:
    return socket.inet_pton(socket.AF_INET6, addr)


def _extract_txid_qtype(query: bytes) -> tuple[int, int]:
    txid = struct.unpack("!H", query[:2])[0]
    pos = 12
    while query[pos] != 0:
        pos += 1 + query[pos]
    qtype = struct.unpack("!H", query[pos + 1 : pos + 3])[0]
    return txid, qtype


class _EchoSocketWrapper:
    """Fake ssl.SSLContext returning the raw loopback socket for DoT framing tests."""

    def wrap_socket(self, sock: socket.socket, server_hostname: str = "") -> socket.socket:
        assert server_hostname
        return sock
