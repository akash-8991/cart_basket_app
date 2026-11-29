# CR-008 — No email: account recovery by name and email, exports in the app

```text
CR ID:        CR-008
Title:        Remove every email the system sends; recover an account with the name and email given at sign-up;
              deliver data exports in the app
Owner:        Akash (project owner) — drafted by Claude      Date raised: 2026-11-29
Reason:       Product decision (29 Nov 2026): SmartCart is an agent that works on the phone or tablet as an app and
              needs no email facility. Today registration, password and user-ID recovery, email verification
              (CR-003 §2), data export and account deletion all send email, and the server has no mail-provider
              integration (only a development outbox that production refuses to start with).
```

## Change description

No email is ever sent. The email address is still collected, with the person's full name, and the pair is what recovers the account.

1. **Registration (S-AUTH-02)** asks for **full name** (1–80 characters, required) as well as user ID, email and password. The email field says it is used only to recover the account and that SmartCart never sends email. Nothing is verified.

2. **Account recovery replaces "Forgot password" and "Forgot user ID" (S-AUTH-06, S-AUTH-07; S-AUTH-08 removed).** Sign-in (S-AUTH-03) has one link, *Recover account*.
   - The person enters the **full name and email** they gave at sign-up.
   - If both match, the app shows the matching **user ID(s)**. For each one there is *Set a new password*.
   - New password → the person is signed in on this device, and **every other device is signed out**. Those devices show *Your password was changed on another device*; the change also appears in Activity.
   - If nothing matches, one message is shown whatever the reason: *We couldn't find an account with that name and email.*
   - **Matching:** the name is compared after trimming and collapsing spaces, ignoring case; the email ignoring case. Several accounts may share an email; all whose name also matches are listed.
   - **Behind it:** a recovery token for each listed account, random, single use, valid 10 minutes, stored only as a hash. A newer one replaces the older.
   - **Limits:** 5 attempts an hour per email, then that email is locked for an hour; 5 an hour per device; 20 an hour per IP (looser, as in D-043). Every attempt is audited and counted.

3. **Email verification is removed (CR-003 §2 reverted).** The *Verify your email* screen (S-AUTH-09) and the home banner go; `email_verified` leaves the profile and `email_verification_required` the sign-in response.

4. **Data export is delivered in the app (S-SET-03).**
   - *Prepare my data* (with the password, as today) queues the export.
   - When it is ready, the privacy screen offers *Save to this phone*, which opens Android's own save dialog (no storage permission needed). The person chooses where the JSON file goes.
   - Ready exports can be downloaded for 7 days, then they are deleted.
   - Activity shows *Your data is ready to save*.

5. **Account deletion** is confirmed in the app only.

6. **The profile shows the full name**; the email stays masked.

### Accepted risk

The product owner chose recovery by **name and email only** (29 Nov 2026), knowing that both are often known to others and that anyone who knows them can take the account over from their own phone. The alternatives were declined:
- also asking for a recovery PIN chosen at sign-up;
- allowing recovery only on a device already used with the account.

The mitigations above (limits and lockout, all other devices signed out, the in-app notice, audit and an alert) reduce the damage, not the risk. It is recorded as threat **A-18** and should be revisited before public beta.

### OpenAPI patch

```yaml openapi-patch
paths:
  /v1/auth/recover:
    post:
      tags: [auth]
      operationId: recoverAccount
      summary: Find an account by the full name and email given at sign-up.
      description: >
        No email is sent (CR-008). If the name and email match, returns each matching account's user ID and a
        single-use recovery token valid for 10 minutes. No match answers invalid_credentials, whatever the reason.
        Limited to 5 attempts an hour per email (then an hour's lock), 5 per device and 20 per IP.
      security: []
      parameters:
        - $ref: '#/components/parameters/CorrelationId'
      requestBody:
        required: true
        content:
          application/json:
            schema: { $ref: '#/components/schemas/RecoverAccountRequest' }
      responses:
        '200':
          description: The matching accounts.
          content:
            application/json:
              schema: { $ref: '#/components/schemas/RecoveryResult' }
        '400': { $ref: '#/components/responses/Error' }
        '401': { $ref: '#/components/responses/Error' }
        '429': { $ref: '#/components/responses/RateLimited' }
        default: { $ref: '#/components/responses/Error' }
  /v1/auth/recover/password:
    post:
      tags: [auth]
      operationId: setPasswordWithRecovery
      summary: Set a new password with a recovery token; signs in on this device and signs out every other.
      security: []
      parameters:
        - $ref: '#/components/parameters/CorrelationId'
        - $ref: '#/components/parameters/IdempotencyKey'
      requestBody:
        required: true
        content:
          application/json:
            schema: { $ref: '#/components/schemas/RecoveryPasswordRequest' }
      responses:
        '200':
          description: Signed in with the new password.
          content:
            application/json:
              schema: { $ref: '#/components/schemas/AuthSession' }
        '400': { $ref: '#/components/responses/Error' }
        '401': { $ref: '#/components/responses/Error' }
        '429': { $ref: '#/components/responses/RateLimited' }
        default: { $ref: '#/components/responses/Error' }
  /v1/me/data/export:
    post:
      responses:
        '202':
          description: Export queued; download it in the app when it is ready (GET /v1/me/data/export/{requestId}).
  /v1/me/data/export/{requestId}:
    get:
      tags: [me]
      operationId: getExport
      summary: An export's status and, once ready, the data itself.
      parameters:
        - $ref: '#/components/parameters/CorrelationId'
        - { name: requestId, in: path, required: true, schema: { type: string } }
      responses:
        '200':
          description: The export as it stands.
          content:
            application/json:
              schema: { $ref: '#/components/schemas/DataExport' }
        '401': { $ref: '#/components/responses/Error' }
        '404': { $ref: '#/components/responses/Error' }
        default: { $ref: '#/components/responses/Error' }
components:
  schemas:
    RegisterRequest:
      required: [full_name]
      properties:
        full_name: { type: string, minLength: 1, maxLength: 80, description: Asked again with the email to recover the account (CR-008). }
        email: { type: string, format: email, description: Used only to recover the account; SmartCart never sends email (CR-008). }
    Profile:
      required: [full_name]
      properties:
        full_name: { type: string }
    RecoverAccountRequest:
      type: object
      additionalProperties: false
      required: [full_name, email, device]
      properties:
        full_name: { type: string, minLength: 1, maxLength: 80 }
        email: { type: string, format: email }
        device: { $ref: '#/components/schemas/DeviceInfo' }
    RecoveryResult:
      type: object
      additionalProperties: false
      required: [accounts]
      properties:
        accounts:
          type: array
          minItems: 1
          items:
            type: object
            additionalProperties: false
            required: [user_id, recovery_token, expires_at]
            properties:
              user_id: { type: string }
              recovery_token: { type: string, pattern: '^[A-Za-z0-9_-]{43}$', description: Single use; 10 minutes. }
              expires_at: { type: string, format: date-time }
    RecoveryPasswordRequest:
      type: object
      additionalProperties: false
      required: [recovery_token, new_password, device]
      properties:
        recovery_token: { type: string, pattern: '^[A-Za-z0-9_-]{43}$' }
        new_password: { type: string, minLength: 10, maxLength: 128, writeOnly: true }
        device: { $ref: '#/components/schemas/DeviceInfo' }
        remember_device: { type: boolean, default: true }
    DataExport:
      type: object
      additionalProperties: false
      required: [request_id, status]
      properties:
        request_id: { type: string }
        status: { type: string, enum: [queued, in_progress, ready, failed, expired] }
        ready_at: { type: [string, 'null'], format: date-time }
        expires_at: { type: [string, 'null'], format: date-time, description: Ready exports can be downloaded for 7 days. }
        export:
          type: [object, 'null']
          description: The person's data (profile, consents, activity, chats, order history, cart tasks); present only when ready.
```

### OpenAPI removals

```yaml openapi-remove
- paths//v1/auth/forgot-password
- paths//v1/auth/reset-password
- paths//v1/auth/forgot-user-id
- paths//v1/auth/verify-email
- paths//v1/auth/verify-email/resend
- components/schemas/ForgotPasswordRequest
- components/schemas/ForgotUserIdRequest
- components/schemas/ResetPasswordRequest
- components/schemas/ResetPasswordResponse
- components/schemas/RecoveryAccepted
- components/schemas/VerifyEmailRequest
- components/schemas/Profile/properties/email_verified
- components/schemas/Profile/required/email_verified
- components/schemas/AuthSession/properties/email_verification_required
- components/schemas/AuthSession/required/email_verification_required
```

## Impact analysis

| Area | Impact |
|---|---|
| UX / screens / states | **S-AUTH-02** gains *Full name*; the email field's helper text changes. **S-AUTH-03**: two recovery links become *Recover account*. **S-AUTH-06** becomes *Recover account* (name + email → user IDs). **S-AUTH-07** becomes *Set a new password* with the recovery token. **S-AUTH-08** and **S-AUTH-09** are removed, and the home *Verify your email* banner goes. **S-SET-03**: *Prepare my data* → *Save to this phone*; deletion copy without email. Other devices show *Your password was changed on another device* when signed out by a reset. Copy for all of it is in strings resources (D-014). |
| API contract | 2 new auth operations, 1 new me operation, 4 new schemas, `full_name` on registration and profile; 5 operations, 6 schemas and 2 fields removed. Error codes unchanged (`invalid_credentials`, `weak_password`, `rate_limited`, `not_found`, `validation_failed` cover every case); `challenge_expired` and `invalid_code` become unused and are marked retired in `contracts/error-codes.yaml`. Analytics: `email_verification_result` is removed; `auth_recovery_requested` now means a name-and-email recovery (counts only, never the name or email). Removing operations is breaking: contract version → **2.0.0**. |
| Compatibility & migration | Nothing is released, so no client depends on the removed operations; app and server ship together. Database: `users.full_name` (existing development accounts get an empty name and can't recover until they set one); new `recovery_tokens` and `data_exports` tables; the email-verification, password-reset-challenge and mail-outbox tables are dropped. The server no longer needs a mail provider to start in production. |
| Analytics events | As above. |
| Tests to add/update | **Server:** recovery matches name and email (case, spaces), returns every matching account, the same answer for unknown email and wrong name, the email lock after 5 attempts, device and IP limits, single-use 10-minute tokens, a newer token replacing the older, reset signing out every other session, audit and metrics; export ready → downloadable → expired after 7 days, only by its owner; the removed operations answer 404. **App:** registration with name; recovery and set-password journeys; the verify screen and banner gone; export saved through the system dialog; the other-device notice. Contract and fixture checks for the new and removed operations. |
| Security / privacy | **A-02** is revised: recovery tells someone who knows a name and email which user IDs match, by design. **New A-18, account takeover with a known name and email:** accepted by the product owner; mitigations as above; revisit before public beta. **Data classification:** full name added (personal); email is kept only to match recovery requests and is never contacted; exports leave the server only to the person's own device, in a place they choose. Fewer outside processors: no mail provider. |
| Accessibility | New fields and screens follow the existing form patterns (labels, error text, 48 dp targets); the save dialog is the system's own. Covered by the accessibility audit at 2× font. |
| Delivery | Backend ~2 days, app ~2–3 days, tests and device matrix ~1 day. |

## Revised acceptance criteria

- No code path sends email; the server starts in production with no mail provider configured.
- Registration requires a full name; recovery with that name and the email lists the account's user ID and lets the person set a new password, which signs them in and signs out every other device.
- A wrong name, an unknown email, or both give the same answer; after 5 attempts in an hour that email is locked for an hour.
- A recovery token works once, for 10 minutes.
- An export becomes downloadable in the app and can be saved to the phone; it is gone after 7 days.
- The removed operations are absent from the contract and answer 404.

```text
Approvals:  Product [x]  Design [x]  Engineering [x]  Security [x]  QA [x]
            (all five confirmed by Akash, project owner, 29 Nov 2026; Security notes the accepted risk A-18)
Decision: approved     Decision date: 2026-11-29
Linked commits / tag: a3b16e7 (draft), 71b7d62 (implementation)
```

## Not in this CR

- **A second recovery factor** (a PIN, or recovery only on a known device). Declined for now; see *Accepted risk*.
- **Changing the email or name after sign-up.** Neither can be edited today; if the person mistyped either, recovery won't match. A later CR could add editing in settings, behind the password.
