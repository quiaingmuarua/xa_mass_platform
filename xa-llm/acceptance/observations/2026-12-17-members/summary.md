# Independent XA LLM site and member access · 2026-12-17

The standard Runtime ZIP, matching SDK and independent Host were built from
`ee78ea25066796ded4786519f9f23d64cc29c434`. Local WSL, isolated Redis,
controlled HTTPS Messages origins and real WSS. No paid calls or deployment.

| Check | Observed |
| --- | --- |
| [Member proof](../../member_proof.py) | One manager created two users. The official SDK verified one JSON turn and two overlapping streams, including history. Model A saw two calls, B one, the restricted model zero. All three matched unique Worker receipts and personal usage. |
| Authorization | Manager and member were denied platform directory, management and global usage reads. Attempts to set roles, grants or keys were rejected. Duplicate and preauthorized IDs were unavailable. Neither caller could search another user's history. Private markers had zero Redis witness hits. |
| Browser | Chromium inside WSL used the same ZIP on the Runtime loopback port. Console assigned a manager. The site issued a member key once and preserved the manager login. Direct member login read only me and catalog. A Playground turn matched Message ID, Worker and terminal evidence in Usage. Console login handed the member back to the site without directory reads. |
| Navigation | Cancelling the switch kept the held stream alive. Confirming it interrupted the stream and removed conversation history. The browser fixture recorded two completions including an earlier run whose automation stalled after HTTP success, plus one intentional interruption. The successful rerun used visible completion and verified receipt evidence. |
| Site preview | Windows Chromium checked login, one-time delivery, old links, account isolation, cancelled navigation and 390 px dark layout. The Preview accounts are synthetic. |

The browser did not rely on Windows reaching the WSL loopback port. The SDK
separately exercised the packaged TLS ingress. Local bundle review then extracted
the shared self-identity read and removed demo account code from production.
A production Vite module graph check found no Console views, full directory
source or preview module in the XA LLM login or workspace imports.
The app still shares framework code. Creation retains the directory's existing
serialized write and full snapshot rebuild. No request-time directory database
read was added. See [activation and downgrade limits](../../../deployment/README.md#member-creation).
