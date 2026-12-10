# Minimal third-party client

A reference client for the public Jarvis Core API. It uses only the Python
standard library and follows the same HTTPS contract as the Windows and
Android clients:

1. show the server certificate fingerprint;
2. pair with the one-time code from the server panel;
3. log in with the owner PIN;
4. read the capability handshake;
5. send a text command and print the result.

The account PIN is asked interactively and is never stored. The device token
is saved to `~/.jarvis_minimal_client.json` with mode `0600`; delete that file
to unpair.

## 1. Get the certificate fingerprint

The server shows it in **Панель → Устройства → TLS**, or print it without
trusting the server first:

```powershell
python jarvis_minimal_client.py --url https://192.0.2.10:8443 --print-fingerprint
```

Compare it with the server screen before trusting it.

## 2. Pair

Create a one-time 6-digit code in **Панель → Устройства → Создать код
сопряжения**. Then:

```powershell
python jarvis_minimal_client.py --url https://192.0.2.10:8443 `
  --pin "AB:CD:EF:..." --code 123456 --user admin
```

The script prints the new `deviceId` and saves the device token. A device token
is a transport identity; it still needs the account PIN for personal data.

## 3. Send a command

```powershell
python jarvis_minimal_client.py --url https://192.0.2.10:8443 `
  --pin "AB:CD:EF:..." --user admin --command "который час"
```

The PIN prompt appears once. The output includes the capability handshake and
the `CoreResult` with `status`, `route` and `text`.

Use `--no-login` to inspect the capability handshake with the saved device
token, or to send a non-personal command without an account PIN:

```powershell
python jarvis_minimal_client.py --url https://192.0.2.10:8443 --no-login
python jarvis_minimal_client.py --url https://192.0.2.10:8443 --no-login --command "который час"
```

A device token cannot read personal mail, memory or other user-scoped data; the
server still enforces permissions per request.

## What it demonstrates

- `GET /health` is public; `GET /v1/capabilities` requires a token.
- Pairing uses `POST /v1/devices/register` with `bootstrapCode`.
- `POST /v1/auth/login` upgrades a device token to a user token.
- `POST /v1/query` sends replay headers (`X-Request-Id`, `X-Nonce`,
  `X-Timestamp`) and returns the same `CoreResult` shape as Android and Windows.
- A changed certificate fails the pin check before any token is sent.

## Errors

The client prints the server error code and message, for example:

- `bad_bootstrap_code` — code is wrong or expired;
- `certificate_pin_mismatch` — the server identity changed; confirm the new
  fingerprint on the server screen before updating the pin;
- `bad_credentials` — wrong account PIN;
- `replay_protection` — the request headers were reused; use a new request id.

See [`docs/API_SPEC.md`](../../docs/API_SPEC.md), [`docs/SERVER_PANEL.md`](../../docs/SERVER_PANEL.md)
and [`docs/openapi.yaml`](../../docs/openapi.yaml).
