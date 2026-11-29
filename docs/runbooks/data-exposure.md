# Data exposure

Personal data may have reached someone it shouldn't: an authorization bug, a misdirected export email, a leaked log, a lost backup or a compromised secret.

1. **Contain.** Stop the leak first: turn off the feature (flags in the README), revoke the exposed credential ([credential-leak.md](credential-leak.md)), or take the server off the network.
2. **Preserve evidence.** Don't delete logs or audit entries; the audit trail is append-only by design. Note times and correlation IDs.
3. **Assess.** Whose data, which fields (data-classification.md lists what is stored where), for how long, and whether it was actually accessed. The audit trail answers "who did what" for accounts and operators.
4. **Tell the privacy owner and legal at once.** Under India's DPDP Act a personal data breach must be reported to the Data Protection Board and to the people affected; legal decides the content and timing under the DPDP Rules.
5. **Fix and verify.** Fix the cause, add a test that would have caught it, and confirm no further access.
6. **Report.** Timeline, impact, notifications made, and what changed.
