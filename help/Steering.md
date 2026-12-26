---
page: htroot/Steering.html
help: help/Steering.md
title: Steering
package: monitoring-performance
access: admin
kind: ui-page
backend_java: source/net/yacy/htroot/Steering.java
---

# Steering

## Purpose

Use this page to restart or shut down the peer. Both actions interrupt service and require administrator access.

## Access And Safety

Open `/Steering.html` to see the controls. Restart waits for the current peer to stop before starting YaCy again. The page checks when the peer is online and returns to the status page. Shutdown leaves the peer stopped.

## Automation And API

1. Request `GET /Steering.html` as administrator and read the `X-YaCy-Transaction-Token` response header.
2. Send a form-encoded `POST /Steering.html` with that value in `transactionToken` and exactly one action.

| Parameter | Effect |
| --- | --- |
| `restart` | Stop and relaunch the peer. |
| `shutdown` | Stop the peer. |

YaCy selects the action by the presence of the parameter. Local scripts can also use `restartYACY.sh` or `stopYACY.sh`.

## Related Pages

- `Settings_p.html`
- `ConfigAccounts_p.html`
- `ViewLog_p.html`
