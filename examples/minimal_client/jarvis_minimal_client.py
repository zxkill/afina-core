#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Minimal third-party client for the Jarvis Core public API.

The script intentionally uses only the Python standard library: it is a
reference for the same HTTPS contract used by the Windows and Android clients.

Examples:
  # 1. Show the certificate fingerprint of a fresh installation
  python jarvis_minimal_client.py --url https://192.0.2.10:8443 --print-fingerprint

  # 2. Pair with the one-time code shown in the server panel
  python jarvis_minimal_client.py --url https://192.0.2.10:8443 \
      --pin "AB:CD:..." --code 123456 --user admin

  # 3. Send a text command with the saved device token
  python jarvis_minimal_client.py --url https://192.0.2.10:8443 \
      --pin "AB:CD:..." --user admin --command "который час"

Account PIN is asked interactively and is never stored. The device token is
saved to the state file with mode 0600; delete the file to unpair.
"""

from __future__ import annotations

import argparse
import datetime as dt
import getpass
import hashlib
import http.client
import json
import os
import ssl
import sys
import time
import uuid
from pathlib import Path
from urllib.parse import urlsplit

STATE_VERSION = 1
DEFAULT_STATE = Path.home() / ".jarvis_minimal_client.json"
DEFAULT_COMMAND = "который час"


class ApiError(RuntimeError):
    def __init__(self, code: str, message: str, status: int = 0):
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message
        self.status = status


def normalize_pin(value: str | None) -> str:
    return (value or "").replace(":", "").replace(" ", "").strip().upper()


def fingerprint(der: bytes) -> str:
    return ":".join(f"{b:02X}" for b in hashlib.sha256(der).digest())


def local_zone() -> str:
    """Return the current UTC offset in the form the server's ZoneId accepts."""
    offset = dt.datetime.now().astimezone().utcoffset()
    if offset is None:
        return "UTC"
    total = int(offset.total_seconds())
    sign = "+" if total >= 0 else "-"
    hours, minutes = divmod(abs(total) // 60, 60)
    return f"{sign}{hours:02d}:{minutes:02d}"


def load_state(path: Path) -> dict:
    if not path.is_file():
        return {"version": STATE_VERSION}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {"version": STATE_VERSION}
    except (OSError, ValueError):
        return {"version": STATE_VERSION}


def save_state(path: Path, state: dict) -> None:
    path.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


class Client:
    def __init__(self, url: str, pin: str | None = None, ca: str | None = None, timeout: int = 60):
        parts = urlsplit(url)
        if parts.scheme != "https" or not parts.hostname:
            raise ApiError("bad_url", "URL must be https://host:port")
        self.host = parts.hostname
        self.port = parts.port or 443
        self.base_path = parts.path.rstrip("/")
        self.pin = normalize_pin(pin)
        self.ca = ca
        self.timeout = timeout

    def _context(self) -> ssl.SSLContext:
        if self.pin:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            return ctx
        if self.ca:
            return ssl.create_default_context(cafile=self.ca)
        return ssl.create_default_context()

    def _connect(self) -> http.client.HTTPSConnection:
        conn = http.client.HTTPSConnection(self.host, self.port, context=self._context(), timeout=self.timeout)
        conn.connect()
        if self.pin and conn.sock is not None:
            der = conn.sock.getpeercert(binary_form=True)
            if not der:
                conn.close()
                raise ApiError("empty_server_certificate", "server did not present a certificate")
            actual = fingerprint(der)
            if normalize_pin(actual) != self.pin:
                conn.close()
                raise ApiError(
                    "certificate_pin_mismatch",
                    f"expected {self.pin}, server presented {actual}. "
                    "If the server was reinstalled, confirm the new fingerprint first.",
                )
        return conn

    def request(
        self,
        method: str,
        path: str,
        body: dict | None = None,
        token: str | None = None,
        replay: bool = False,
        timeout: int | None = None,
        replay_request_id: str | None = None,
    ) -> dict:
        conn = self._connect()
        headers = {"Accept": "application/json", "User-Agent": "JarvisMinimalClient/1.0"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        if token:
            headers["Authorization"] = "Bearer " + token
        if replay:
            headers["X-Request-Id"] = replay_request_id or str(uuid.uuid4())
            headers["X-Nonce"] = str(uuid.uuid4())
            headers["X-Timestamp"] = str(int(time.time() * 1000))
        if timeout is not None:
            conn.timeout = timeout
        try:
            conn.request(method, self.base_path + path, body=data, headers=headers)
            response = conn.getresponse()
            payload = response.read()
            if 200 <= response.status < 300:
                try:
                    return json.loads(payload.decode("utf-8"))
                except ValueError:
                    return {"raw": payload.decode("utf-8", "replace")}
            try:
                err = json.loads(payload.decode("utf-8"))
                inner = err.get("error", {})
                raise ApiError(
                    inner.get("code", f"http_{response.status}"),
                    inner.get("message", payload.decode("utf-8", "replace")),
                    response.status,
                )
            except (ValueError, AttributeError):
                raise ApiError(f"http_{response.status}", payload.decode("utf-8", "replace"), response.status)
        finally:
            conn.close()

    def health(self) -> dict:
        return self.request("GET", "/health")

    def register(self, name: str, code: str) -> dict:
        return self.request("POST", "/v1/devices/register", {"name": name, "bootstrapCode": code})

    def login(self, user: str, pin: str, device_token: str) -> dict:
        return self.request("POST", "/v1/auth/login", {"userId": user, "pin": pin}, device_token)

    def capabilities(self, token: str) -> dict:
        return self.request("GET", "/v1/capabilities", token=token)

    def query(self, text: str, token: str) -> dict:
        request_id = str(uuid.uuid4())
        return self.request(
            "POST",
            "/v1/query",
            {
                "text": text,
                "sessionId": None,
                "requestId": request_id,
                "wantAudio": False,
                "timezone": local_zone(),
                "locale": "ru-RU",
            },
            token,
            replay=True,
            timeout=120,
            replay_request_id=request_id,
        )


def capture_fingerprint(url: str, timeout: int = 15) -> str:
    parts = urlsplit(url)
    if parts.scheme != "https" or not parts.hostname:
        raise ApiError("bad_url", "URL must be https://host:port")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    conn = http.client.HTTPSConnection(parts.hostname, parts.port or 443, context=ctx, timeout=timeout)
    conn.connect()
    try:
        if conn.sock is None:
            raise ApiError("no_socket", "cannot inspect the server certificate")
        return fingerprint(conn.sock.getpeercert(binary_form=True) or b"")
    finally:
        conn.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Minimal Jarvis Core client")
    parser.add_argument("--url", required=True, help="server HTTPS URL")
    parser.add_argument("--pin", help="SHA-256 certificate fingerprint (colon-separated or plain hex)")
    parser.add_argument("--ca", help="PEM file for public CA verification instead of pinning")
    parser.add_argument("--state", default=str(DEFAULT_STATE), help="device-token state file")
    parser.add_argument("--device-name", default=os.environ.get("COMPUTERNAME", "third-party-client"))
    parser.add_argument("--code", help="one-time pairing code from the server panel")
    parser.add_argument("--user", default="admin", help="account login")
    parser.add_argument("--account-pin", help="account PIN; asked interactively when omitted")
    parser.add_argument("--command", nargs="?", const=DEFAULT_COMMAND, help="text command to send")
    parser.add_argument("--no-login", action="store_true", help="only show capabilities with the device token")
    parser.add_argument("--print-fingerprint", action="store_true", help="print the server certificate fingerprint and exit")
    parser.add_argument("--timeout", type=int, default=60)
    args = parser.parse_args(argv)

    state_path = Path(args.state).expanduser()
    state = load_state(state_path)

    if args.print_fingerprint:
        try:
            print(capture_fingerprint(args.url, args.timeout))
            return 0
        except ApiError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2

    pin = args.pin or state.get("pin")
    try:
        client = Client(args.url, pin=pin, ca=args.ca, timeout=args.timeout)
        health = client.health()
        print(f"server: {health.get('version', '?')} | api {health.get('apiVersion', '?')}")
        print(f"serverId: {health.get('serverId', '-')}")
        print(f"speechReady: {health.get('speechReady')}")

        if not client.pin and not args.ca:
            print(
                "warning: no --pin/--ca. Use --print-fingerprint and --pin for a self-signed server.",
                file=sys.stderr,
            )

        if args.code:
            if not client.pin and not args.ca:
                raise ApiError("pin_required", "pairing a self-signed server requires --pin")
            reg = client.register(args.device_name, args.code)
            state.update(
                {
                    "version": STATE_VERSION,
                    "server_url": args.url,
                    "pin": client.pin or state.get("pin"),
                    "device_id": reg["deviceId"],
                    "device_token": reg["deviceToken"],
                }
            )
            save_state(state_path, state)
            print(f"paired: {reg['deviceId']} (state: {state_path})")

        device_token = state.get("device_token")
        if not device_token:
            raise ApiError("not_paired", "run once with --code to pair this client")

        if args.no_login:
            caps = client.capabilities(device_token)
            print_capabilities(caps)
            if args.command:
                result = client.query(args.command, device_token)
                print()
                print(f"status: {result.get('status')} | route: {result.get('route') or '-'}")
                print(result.get("text") or result.get("error", {}).get("message") or "(no text)")
            return 0

        account_pin = args.account_pin or getpass.getpass(f"PIN for {args.user}: ")
        login = client.login(args.user, account_pin, device_token)
        user_token = login["userToken"]
        print(f"logged in: {login['userId']} | {login['role']} | {login['authLevel']}")

        caps = client.capabilities(user_token)
        print_capabilities(caps)

        if args.command:
            result = client.query(args.command, user_token)
            print()
            print(f"status: {result.get('status')} | route: {result.get('route') or '-'}")
            print(result.get("text") or result.get("error", {}).get("message") or "(no text)")
            if result.get("requiresConfirmation"):
                print(f"confirmationId: {result.get('confirmationId')}")
        return 0
    except ApiError as e:
        print(f"error: {e.code} (HTTP {e.status}): {e.message}", file=sys.stderr)
        return 2
    except (OSError, ValueError, json.JSONDecodeError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2


def print_capabilities(caps: dict) -> None:
    print()
    print(f"apiVersion: {caps.get('apiVersion')} | server: {caps.get('serverVersion')}")
    print(f"role: {caps.get('role')} | auth: {caps.get('authLevel')} | user: {caps.get('userId') or '-'}")
    print(f"input: {caps.get('input')}")
    print(f"features: {', '.join(caps.get('features') or []) or '-'}")
    print(f"tools: {len(caps.get('tools') or [])}")


if __name__ == "__main__":
    raise SystemExit(main())
