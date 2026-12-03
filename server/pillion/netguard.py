"""Keeps riders' own addresses (Home Assistant, Ollama, calendar links ...) off
the server's home network.

The rider page is public, so a rider could otherwise point "their Home
Assistant" at the router or another machine on the server's LAN and use
Pillion to poke at it. Unless the admin lets a rider use home-network
addresses, every request to a rider-supplied address is checked: http(s) only,
and the host must resolve to public addresses. Redirects are checked too,
because each hop goes through the same hook.
"""
from __future__ import annotations

import asyncio
import ipaddress
import socket
from urllib.parse import urlsplit

import httpx


class BlockedAddress(Exception):
    pass


def _bad_ip(ip: ipaddress._BaseAddress) -> bool:
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped:
        ip = ip.ipv4_mapped
    return (ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_reserved or ip.is_multicast
            or ip.is_unspecified or (isinstance(ip, ipaddress.IPv4Address) and ip in ipaddress.ip_network("100.64.0.0/10")))


async def check(url: str) -> None:
    """Raise BlockedAddress unless url is http(s) to a public address."""
    parts = urlsplit(url)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise BlockedAddress("only http:// and https:// addresses can be used")
    host = parts.hostname
    try:
        infos = await asyncio.to_thread(socket.getaddrinfo, host, parts.port or (443 if parts.scheme == "https" else 80),
                                        type=socket.SOCK_STREAM)
    except OSError:
        raise BlockedAddress(f"can't find {host}")
    for info in infos:
        if _bad_ip(ipaddress.ip_address(info[4][0])):
            raise BlockedAddress(f"{host} is a home-network address; use a public address "
                                 "(e.g. a Cloudflare Tunnel or Nabu Casa link)")


async def _hook(request: httpx.Request) -> None:
    await check(str(request.url))


def client(allow_lan: bool, **kw) -> httpx.AsyncClient:
    """An httpx client; for riders without LAN rights every request is checked."""
    if not allow_lan:
        kw.setdefault("event_hooks", {}).setdefault("request", []).append(_hook)
    return httpx.AsyncClient(**kw)
