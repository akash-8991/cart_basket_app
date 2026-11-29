# Service health

## Server down

**Alert:** `SmartCartDown` (page). An instance hasn't answered scrapes for 2 minutes.

1. Check `/healthz` on each instance and the load balancer's view. If all are down, the app can't sign in, chat or compare; it shows its offline states.
2. Look at the instance's last logs: start-up failures name the setting (e.g. a missing `SMARTCART_SECRET_KEY` in production, or `SMARTCART_AI_LIVE=true` without `ANTHROPIC_API_KEY`).
3. Database unreachable? Check the managed PostgreSQL's status and connection limits. Redis down only affects rate limits and idempotency; the server keeps serving.
4. Roll back the last deploy if it started with it. If the database is damaged: [disaster-recovery.md](disaster-recovery.md).

## Server errors

**Alert:** `SmartCartHighErrorRate` (page). More than 2% of requests answer 5xx for 10 minutes.

1. Dashboard: "Requests per second by status" and the routes involved (`ktor_http_server_requests_seconds_count` by `route`).
2. Logs by correlation ID (every error response carries one). A single route failing points at its dependency: chat → Claude gateway (it should fall back, not fail); comparison → engine; data requests → database.
3. If a deploy caused it, roll back. If one feature is failing, turn its flag off (see the README) while you fix it.

## Slow responses

**Alert:** `SmartCartSlowResponses` (warn). 95th percentile over 1.5 s for 15 minutes.

1. Dashboard: "Slowest routes". Chat is slowest when Claude is slow; the gateway's 20 s limit and circuit breaker bound it ([claude.md](claude.md)).
2. Database: connection pool waits and slow queries (the managed database's insights).
3. Scale out if it is load; otherwise find the route's cause.

## Redis down

**Alert:** `SmartCartRedisFallback` (warn). Redis calls are failing; each instance holds rate limits and idempotency keys in its own memory meanwhile (D-043).

1. Nothing is down for people: sign-in, chat and the rest keep working. What's weaker: limits count per instance, not across all of them, and a client retry that lands on another instance may be treated as new.
2. Check the managed Redis's status and the server logs (`Redis rate limiter unavailable (…)`). The server tries Redis again every 10 seconds and goes back to it by itself.
3. If it lasts and an attack is under way at the same time, block at the edge ([account-takeover.md](account-takeover.md)).

## Mail failing

**Alert:** `SmartCartMailFailing` (warn). Recovery or verification emails couldn't be sent.

1. Recovery still answers the same for every request (so nothing reveals which accounts exist), and registration still succeeds; people just don't get their code. Check the mail provider's status and the logs (`recovery mail not sent`, `verification mail not sent`).
2. Once mail works again, people ask for a new code from the app (verify screen, or "Forgot password" again). Nothing needs resending by hand.

