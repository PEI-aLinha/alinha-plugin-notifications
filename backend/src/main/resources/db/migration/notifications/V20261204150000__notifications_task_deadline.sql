-- Deadlines of the organization's open tasks (notifications#5), from TaskAssigned and TaskCompleted: where the
-- reminder scheduler looks for deadlines that approach. A read model only: the reminder checks the task again through
-- organization's TaskApi before it is sent. `assignee` is the token `sub`; no address is stored here.
create table notifications.task_deadline (
    task_id    uuid        primary key,
    tenant_id  uuid        not null,
    task_type  text        not null check (char_length(task_type) <= 100),
    assignee   text        not null check (char_length(assignee) <= 255),
    -- null: the task has no deadline
    due_date   date,
    open       boolean     not null,
    -- When the latest event applied here happened, so an older one delivered late changes nothing.
    changed_at timestamptz not null
);

create index task_deadline_due_idx on notifications.task_deadline (tenant_id, due_date) where open;
