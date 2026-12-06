-- In-app notifications (notifications#4): one row per person and event, read by that person only.
-- `recipient` is the token `sub`; no e-mail address or other personal data is stored here.
create table notifications.notification (
    id         uuid        primary key,
    tenant_id  uuid        not null,
    recipient  text        not null check (char_length(recipient) <= 255),
    kind       text        not null check (char_length(kind) <= 40),
    title      text        not null check (char_length(title) <= 200),
    body       text        not null check (char_length(body) <= 500),
    -- Inside the app, from its root (e.g. /org/<tenant>/tasks); null when there is no page to open.
    link       text        check (char_length(link) <= 500),
    emailed    boolean     not null,
    event_key  text        not null check (char_length(event_key) <= 200),
    read_at    timestamptz,
    created_at timestamptz not null,
    constraint notification_uq unique (tenant_id, recipient, event_key)
);

create index notification_recipient_idx on notifications.notification (tenant_id, recipient, created_at desc);
