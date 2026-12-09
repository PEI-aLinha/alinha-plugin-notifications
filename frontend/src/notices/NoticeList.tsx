import type { ComponentType } from 'react'
import { BadgeCheck, Building2, ClipboardCheck, ClipboardList, Mail, Sparkles } from 'lucide-react'
import type { NotificationDto } from '@alinha/api-client'
import { formatDateTime, formatRelativeTime } from '@alinha/plugin-sdk'
import { cn } from '@alinha/ui'

const ICONS: Record<NotificationDto['kind'], ComponentType<{ className?: string }>> = {
  task: ClipboardList,
  assessment: ClipboardCheck,
  roadmap: BadgeCheck,
  organization: Building2,
  assistant: Sparkles,
}

interface NoticeListProps {
  notices: readonly NotificationDto[]
  onOpen: (notice: NotificationDto) => void
  /** Shown above the title (e.g. the client's name, in the consultant's portfolio). */
  eyebrow?: (notice: NotificationDto) => string | undefined
}

/** The caller's notices, newest first; unread ones stand out. Opening one is the caller's to handle. */
export function NoticeList({ notices, onOpen, eyebrow }: NoticeListProps) {
  return (
    <ul className="flex flex-col overflow-hidden rounded-[14px] border border-line-soft bg-paper" aria-label="Notificações">
      {notices.map((notice) => {
        const Icon = ICONS[notice.kind] ?? ClipboardList
        const above = eyebrow?.(notice)
        return (
          <li key={notice.id} className="border-b border-line-soft last:border-b-0">
            <button
              type="button"
              onClick={() => onOpen(notice)}
              className={cn(
                'flex w-full items-start gap-3.5 px-5 py-4 text-left transition-colors duration-150',
                'hover:bg-paper-deep/40 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-brand',
                !notice.read && 'bg-signal-soft/30',
              )}
            >
              <span className="mt-0.5 grid size-9 shrink-0 place-items-center rounded-full bg-brand-soft text-brand">
                <Icon className="size-[18px]" aria-hidden />
              </span>
              <span className="flex min-w-0 flex-1 flex-col gap-0.5">
                {above && <span className="eyebrow truncate text-[0.75rem] text-muted">{above}</span>}
                <span className={cn('text-[0.9375rem]', notice.read ? 'font-semibold' : 'font-extrabold')}>
                  {notice.title}
                </span>
                <span className="text-[0.875rem] text-ink-soft">{notice.body}</span>
                <span className="flex items-center gap-1.5 text-[0.8125rem] text-muted">
                  <time dateTime={notice.createdAt} title={formatDateTime(notice.createdAt)}>
                    {formatRelativeTime(notice.createdAt)}
                  </time>
                  {notice.emailed && (
                    <>
                      <span aria-hidden>·</span>
                      <Mail className="size-3.5" aria-hidden />
                      também por email
                    </>
                  )}
                </span>
              </span>
              {!notice.read && <span role="img" aria-label="Por ler" className="mt-2 size-2.5 shrink-0 rounded-full bg-brand" />}
            </button>
          </li>
        )
      })}
    </ul>
  )
}
