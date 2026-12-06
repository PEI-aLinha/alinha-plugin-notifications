-- The domain events this plugin already turned into e-mails (alinha#217), so a redelivered event sends nothing twice
-- (docs/events.md: listeners must be idempotent). One row per event, written with its e-mails in one transaction.
-- `event_key` is the event's type, ids and instant only (e.g. `AssessmentSubmitted:<assessmentId>:<occurredAt>`),
-- never an address.
create table notifications.event_email (
    id          uuid        primary key,
    tenant_id   uuid        not null,
    event_key   text        not null check (char_length(event_key) <= 200),
    created_at  timestamptz not null,
    constraint event_email_uq unique (tenant_id, event_key)
);
