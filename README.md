# Notifications

**feature** plugin of [aLinha](https://github.com/PEI-aLinha/alinha). It lives in the main repo as a
submodule at `plugins/feature/notifications` and is built together with the core into a single deployable.

```
backend/    Kotlin — Spring Modulith module pt.alinha.notifications
  api/        «api» contract (the only synchronous access for other plugins)
  events/     published events
  internal/   everything else — private
  resources/db/migration/notifications/   Flyway migrations (schema notifications)
frontend/   React — @alinha/plugin-notifications (routes + menu, read by the shell)
worker/     Python — collector (providers only)
plugin.yaml manifest
```

## Development

This repo **does not build on its own**. Work inside a checkout of the main repo:

```bash
git clone --recurse-submodules git@github.com:PEI-aLinha/alinha.git
cd alinha/plugins/feature/notifications
git switch -c feat/<topic>
# ... code ...
git push -u origin feat/<topic>      # PR in this repo
```

Run the tests (from the main repo root):

```bash
./gradlew :notifications:test :app:test              # plugin tests + module verification
pnpm --filter @alinha/plugin-notifications typecheck
```

## Analyst invitation e-mail (FR05)

Implements organization's `InvitationMailer`: a new analyst invitation is e-mailed with the template
`analyst-invitation` (Portuguese). The link is `<ALINHA_PUBLIC_URL>/onboarding/invitation#<token>` and is a secret
e-mail param (`OutboxEmailService.sendWithSecrets`): held in memory until sent, never in the outbox row, the audit
trail, events or logs.

## Deadline reminders (notifications#5)

The assignee of an open task gets an e-mail and a notice in the bell when its deadline approaches, once per deadline
(a new deadline or a new assignee gets a reminder of its own). Every reminder gives the consultant's emergency phone
(FR34), the Keycloak account attribute `emergency_phone` (see the main repo's `deploy/DEPLOYMENT.md`).

| Property | Default | |
|---|---|---|
| `alinha.notifications.reminders.lead-days` | `3` | days before the deadline from which it is reminded, its day included (0 to 31) |
| `alinha.notifications.reminders.zone` | `Europe/Lisbon` | where "today" is |
| `alinha.notifications.reminders.cron` | `0 0 8-20 * * *` | when it runs (Lisbon time); `-` turns the reminders off |

Task deadlines come from organization's `TaskAssigned` and `TaskCompleted` (table `task_deadline`); each task is
checked again through `TaskApi` before its reminder goes.

## Failed controls (assessment's live state)

`ComplianceStateChanged` with newly failing controls gives the Designated Officer one notice in the bell per
evaluation, linking to `/org/<org>/assessment/results`, with no e-mail and no control ids in the text. A recovery alone
tells nobody. The tasks that fix those controls (`assessment-control-fix`) send no notice of their own on
`TaskAssigned`.

## Assistant notices (alinha#379, ADR 0018)

Notices of kind `assistant` (e-mail and bell, `EventNotifications`), with ids in the link and never a message:

| Event | Who is told | Link |
|---|---|---|
| `ConversationSubmittedForReview` | the organization's consultants (not the owner) | `/portfolio/<org>?chat=<id>` |
| `ConversationReviewed` | the conversation's owner | `/org/<org>?chat=<id>` |
| `ConversationHandedOff` | the organization's consultants (not the owner) | `/portfolio/<org>?chat=<id>` |
| `ConversationConsultantReplied` | the conversation's owner | `/org/<org>?chat=<id>` |

`ConversationHandedBack` sends no notice: the owner already sees it in the chat.
A consultant's further replies send nothing while the owner has an unread reply notice of that conversation, less
than one hour old.

## Rules

- Code, comments and commits in English; user-visible UI text in Portuguese.
- Backend: only use `pt.alinha.pluginapi`, the core's named interfaces (`core.tenant`, `core.access`,
  `core.audit`, `core.jobs`, `core.compliance`, `core.aigateway`) and other plugins' `api`/`events`.
- Frontend: only import `@alinha/plugin-sdk`, `@alinha/ui`, `@alinha/api-client`.
- Migrations: `V<yyyyMMddHHmmss>__<description>.sql` (the timestamp avoids collisions between plugins).
- Keep `plugin.yaml` and `*Plugin.kt` in sync (published/consumed events, permissions).

## Definition of Done

- [ ] Endpoints have `@RequiresPermission`
- [ ] Writes go to the Audit Trail in the same transaction
- [ ] Queries are filtered by `TenantContext`
- [ ] Tests pass and CI is green (including the main repo's `ModularityTest`)
