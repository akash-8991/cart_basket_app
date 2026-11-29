# Provider adapter malfunction

**Alert:** `SmartCartCartTaskFailures` (warn). More than 20% of cart tasks ended failed or blocked in an hour (with at least 10 tasks).

Partner apps change their screens. The phone's automation halts safely on anything it doesn't recognise (unknown screen, another app in front, a payment or OTP screen), so a redesign shows up as failures, never as wrong carts.

1. Dashboard: "How cart tasks end" by status and by who ran them. Find the provider: task failures name it in the logs and the task's `failure.code` (e.g. `unknown_screen`, `package_mismatch`).
2. **Stop that provider's automation** while you look: `PUT /admin/flags/provider.<key>.kill` with `{"enabled": true, "reason": "INC-… adapter failing"}`. Running tasks stop at once; people get the manual path.
3. Reproduce on the device-spike phone with the team's test account, update the adapter from what you measure (never guess a screen), test it against the Test Store suites and the real app, then release it and lift the kill switch.
4. If the failures are `package_mismatch` across providers, check that a SmartCart release didn't break the package/signature allowlist.
