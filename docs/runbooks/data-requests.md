# Export and deletion requests

**Alerts:** `SmartCartDataRequestsWaiting` (warn, oldest over a day), `SmartCartDataRequestsOverdue` (page, over 5 days), `SmartCartDataRequestFailed` (warn).

People are told exports are ready within 7 days (then downloadable in the app for 7 days) and deletions are done within 30. The processor (`DataRequestProcessor`) works through the queue in the background.

1. Is the processor running? Its log lines and the "Privacy requests" panels. Requests stuck `in_progress` after a crash: `select request_id, kind, scope, status, created_at from data_requests where status in ('queued', 'in_progress') order by created_at;`
2. A failed request (`data.*_completed` with `failed` in the audit trail): the log line `data request <id> failed` has the exception. Fix the cause and set it back to `queued` (`update data_requests set status = 'queued' where request_id = …`) so the processor retries it.
3. Exports are downloaded in the app (CR-008), for 7 days after they're ready; a person who missed that window asks for a new one.
4. If a deletion can't be completed in time, tell the person and the privacy owner before the deadline.
