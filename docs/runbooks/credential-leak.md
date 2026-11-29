# Credential leak

A server secret, key or password may have been exposed (committed, logged, pasted, on a lost laptop). Rotate first, investigate second. The CI secret scan (`tools/secret-scan.py`) and GitHub's secret scanning catch many leaks; they don't catch everything.

| Secret | Rotate by | Effect of rotating |
|---|---|---|
| `ANTHROPIC_API_KEY` | Revoke it in the Anthropic console, create a new one, update the server's secret, restart | Chat answers without Claude until the restart |
| Database password | Change it in the managed database; update `SMARTCART_DB_PASSWORD`; restart | None once restarted |
| `SMARTCART_SECRET_KEY` | Generate a new 32-byte key; update; restart | Handoff links and hashed references made before stop matching (links expire in 10 minutes anyway); IP hashes in the audit trail change from then on |
| JWT keys (`SMARTCART_JWT_PRIVATE_KEY`/`PUBLIC_KEY`) | New key pair; update; restart | Every access token is rejected; apps refresh with their refresh tokens (no sign-in needed) |
| `SMARTCART_ADMIN_TOKEN` | New ≥ 32-character token; update; restart | Operators use the new token |
| A refresh token (one person's) | Revoke that person's sessions | They sign in again |

1. Rotate the secret (table above). Prefer the secret manager's rotation; never send secrets by chat or email.
2. Check its use while it was exposed: the provider's access logs (Anthropic console usage, database connection logs), and the audit trail for operator actions you didn't make (`action like 'admin.%'`).
3. If it was committed: rotating is what matters (rewriting git history doesn't un-publish it). Then remove it from the repository.
4. If personal data may have been read: [data-exposure.md](data-exposure.md).
