# Trading console access containment, 2026-11-15

Public access to `47.236.51.5:8787` and `:8789` was anonymous. An external
unauthenticated GET reached the control API (200) and the start/stop method
checks (405). Inspection of the deployed Grid bytecode confirmed that a blank
HTTP username bypassed authentication. Historical logs do not identify the
caller of the 2026-11-13 SOL start/stop operations.

## Effective deployment

- Trading host: IPv4 and IPv6 INPUT now enter `BTC_GRID_GUARD`, which permits
  loopback and rejects all other traffic to TCP 8787/8789, including existing
  connections. Other ports are unaffected.
- `/usr/local/sbin/btc-grid-network-guard` is managed by the enabled
  `btc-grid-network-guard.service`. Both trading services require this guard.
- Both runtime start scripts support `RUNTIME_HTTP_HOST`; systemd drop-ins set
  it to `127.0.0.1` for their next start. The current JVMs were not restarted;
  the firewall is their effective access boundary now. No reboot was tested.
- On LAN108, `quant-home-grid-tunnel.service` provides loopback-only local
  forwards 18787/18789 to the trading host over SSH 8122. Its dedicated key
  permits only those two forward destinations and cannot execute commands.
  The server host key is pinned.
- LAN108 `/opt/quant-home/gateway.py` now authenticates and proxies Grid and
  Rebalance requests through those forwards, instead of redirecting browsers
  to the unauthenticated public backend. Existing Quant Home SSO is retained.
- Anonymous API requests receive 401. Cross-origin authenticated writes are
  rejected. Valid public gateway handoffs establish a gateway session and
  remove the handoff token from the URL before loading the console.
- Write attempts are audited before forwarding, then logged with the upstream
  response status. The audit records user, peer IP, method and path, but no
  request body, query string, Cookie or credentials. Forwarded IP is retained
  separately as an untrusted header. Access logs also omit query strings.

## Operator entry points and evidence

- Grid: `http://q.lan:8787/grid`
- Rebalance: `http://q.lan:8789/rebalance`
- Persistent audit on LAN108:
  `/var/log/quant-home-grid-audit/operations.jsonl`; daily/10 MiB rotation,
  30 retained files. Gateway journal also receives structured audit entries.
- Trading-host backup and acceptance:
  `/root/grid-security-20261115T090223Z/`
- Gateway source backup:
  `/opt/quant-home/backups/grid-security-20261115T090624Z/gateway.py`
- Local candidates, isolated tests and acceptance:
  `/home/xieke/diagnostics/grid-security-20261115/`

Verification: both public ports reject direct access; anonymous GET control
and POST start/stop receive 401 at both gateways; the existing logged-in
browser renders both consoles and reads their APIs. Sixteen isolated security
checks passed; authenticated write tests used only a fake upstream.

Trading PIDs remained 1024 and 1613551. Control configuration, Grid ledgers and
order lists matched the before snapshots. Rebalance differences were limited
to live price/equity/ratio samples and timestamps. Grid remained stopped;
Rebalance remained running in IDLE with no orders. No trading request was
issued during the repair.

Do not remove the network guard or restore the old public redirects as a
gateway rollback. Application authentication is still absent on the local
backend; the effective boundary is authenticated gateway plus SSH/loopback
and the host firewall. A future app release should fail closed when binding
externally without credentials. This containment does not establish the
identity of the historical caller or prove whether credentials were exposed.
