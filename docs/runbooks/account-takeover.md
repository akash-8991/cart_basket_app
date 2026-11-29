# Account takeover and abuse

Signs that someone is trying to get into accounts that aren't theirs. Passwords are Argon2id hashes, sign-in and recovery are rate-limited and answer the same whether an account exists (threat model A-01–A-03), and a reused refresh token revokes its whole session family. These alerts say an attack is happening, not that it worked.

## Failed sign-ins

**Alerts:** `SmartCartLoginFailureSpike`, `SmartCartLockoutSpike` (warn).

1. Dashboard: "Sign-ins per minute" by outcome, and lockouts. A wide spread of user IDs with few tries each is credential stuffing; many tries on few IDs is guessing.
2. The audit trail holds hashed IPs (`ip_hash`), never raw ones: `select ip_hash, count(*) from audit_log where action = 'auth.login' and outcome = 'invalid_credentials' and occurred_at > now() - interval '30 minutes' group by 1 order by 2 desc limit 20;`
3. Block the worst sources at the edge (WAF / load balancer) for a few hours. Per-account lockouts already protect the accounts themselves.
4. If successful sign-ins rise from the same sources, treat those accounts as taken over: revoke their sessions and tell the people (they reset their password through recovery).

## Stolen tokens

**Alert:** `SmartCartRefreshTokenReuse` (warn). A used refresh token, or one from another device, was presented; the server has already revoked that session family.

1. Find the account: `select actor_user_id, occurred_at, outcome from audit_log where action = 'auth.refresh' and outcome in ('reuse_detected', 'device_mismatch') order by occurred_at desc limit 20;`
2. One account now and then is usually a flaky network replaying a refresh. Several accounts at once suggests tokens leaking (a compromised device, a logging mistake): check that no log or analytics event carries tokens (`LogRedactionTest` guards the server's own logs).
3. The person signs in again; nothing else is needed for them.

## Recovery abuse

**Alert:** `SmartCartRecoverySpike` (warn).

1. Recovery answers the same for every request and is throttled per account and source, so this mostly costs email sending. Check the mail provider's volume and bounce rate.
2. Block abusive sources at the edge. If codes are being guessed, the per-account lockout stops it (`auth.lockout`).

## Handoff link abuse

**Alert:** `SmartCartHandoffLinkAbuse` (warn). A forged handoff link, or one belonging to someone else, was presented (threat model A-08).

1. Every refusal looks the same to the caller, so nothing leaked. Find who presented it: the `/v1/deep-links/redeem` requests in the logs by correlation ID around the alert.
2. Forged links mean someone is probing; someone else's link means a link was shared or intercepted (a notification or screenshot). Links expire in 10 minutes and work once; no action is needed for the owner.
3. Many of them: block the source at the edge.

## Rate-limiting spike

**Alert:** `SmartCartRateLimitingSpike` (warn). Over 120 rate-limited requests a minute.

1. Dashboard: which routes are limited. Limits on sign-in, recovery and registration under attack: see above. Limits on chat or comparisons: one account or app version may be looping; check by route and user in the logs.
2. A bug in an app release that retries too eagerly shows as many accounts at once on one route; fix the app, and consider raising that route's limit briefly.
