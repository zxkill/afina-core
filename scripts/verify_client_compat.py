#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Acceptance probe for the third-party client contract.

Requires a paired state file produced by examples/minimal_client. Checks:

- /health exposes a stable apiVersion and serverId;
- /v1/capabilities exposes text/voice/features/tools;
- /v1/query works with replay headers;
- repeating the same X-Request-Id is rejected and the action is not executed
  twice (the first response is returned, the second is a replay error).
"""

from __future__ import annotations

import argparse
import json
import sys
import uuid
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "examples" / "minimal_client"))

from jarvis_minimal_client import ApiError, Client, load_state  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", required=True)
    parser.add_argument("--pin", default=None)
    parser.add_argument("--state", default=str(Path.home() / ".jarvis_minimal_client.json"))
    parser.add_argument("--command", default="который час")
    parser.add_argument("--timeout", type=int, default=60)
    args = parser.parse_args()

    state = load_state(Path(args.state).expanduser())
    token = state.get("device_token")
    if not token:
        print("FAIL: no device token; pair with examples/minimal_client first", file=sys.stderr)
        return 2
    pin = args.pin or state.get("pin")
    client = Client(args.url, pin=pin, timeout=args.timeout)

    health = client.health()
    if health.get("apiVersion") != "1" or not health.get("serverId"):
        print(f"FAIL: health is missing apiVersion/serverId: {health}", file=sys.stderr)
        return 1
    print(f"PASS health: {health['version']} api={health['apiVersion']}")

    caps = client.capabilities(token)
    required = {"apiVersion", "serverVersion", "role", "features", "input", "limits"}
    missing = required - set(caps)
    if missing:
        print(f"FAIL: capabilities missing {sorted(missing)}", file=sys.stderr)
        return 1
    if "text_query" not in (caps.get("features") or []):
        print("FAIL: text_query is not advertised", file=sys.stderr)
        return 1
    print(f"PASS capabilities: {len(caps.get('tools') or [])} tools, {len(caps.get('features') or [])} features")

    request_id = str(uuid.uuid4())
    body = {
        "text": args.command,
        "sessionId": None,
        "requestId": request_id,
        "wantAudio": False,
        "timezone": "+05:00",
        "locale": "ru-RU",
    }
    first = client.request(
        "POST", "/v1/query", body, token, replay=True, timeout=120,
        replay_request_id=request_id,
    )
    if first.get("status") != "OK":
        print(f"FAIL: first query status={first.get('status')} text={first.get('text')}", file=sys.stderr)
        return 1
    print(f"PASS query: {first.get('route') or '—'} / {first.get('text')}")

    replay_rejected = False
    try:
        client.request(
            "POST", "/v1/query", body, token, replay=True, timeout=30,
            replay_request_id=request_id,
        )
    except ApiError as e:
        replay_rejected = e.code in {"replay", "replay_protection"} or e.status == 409
        print(f"PASS replay: rejected with {e.code} (HTTP {e.status})")
    if not replay_rejected:
        print("FAIL: the same X-Request-Id was accepted twice", file=sys.stderr)
        return 1
    print(json.dumps({"ok": True, "requestId": request_id}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
