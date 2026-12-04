import { Bell, CheckCheck } from 'lucide-react'
import { useNavigate } from 'react-router'
import type { NotificationDto, NotificationPageDto } from '@alinha/api-client'
import { errorMessage, useApiQuery, useHost } from '@alinha/plugin-sdk'
import { Button, EmptyState, ErrorState, PageHeader, SkeletonRows, useToast } from '@alinha/ui'
import { NoticeList } from '../notices/NoticeList'
import { NOTICES_KEY, useMarkAllRead, useMarkRead } from '../notices/queries'

/** Newest notices one page shows; older ones are rarely worth reading in the bell. */
const PAGE_SIZE = 50

const SUBTITLE = 'Avisos sobre o seu trabalho na plataforma.'

/**
 * The caller's notices (notifications#4). In an organization (client area, or one client in the consultant area) they
 * are that organization's; in the consultant's portfolio, every client's ([PortfolioNotices]).
 */
export function NotificationsPage() {
  const { tenantId } = useHost()
  return tenantId ? <OrganizationNotices /> : <PortfolioNotices />
}

function Empty() {
  return (
    <EmptyState icon={<Bell className="size-5" aria-hidden />} title="Sem notificações">
      Aqui vai ver, por exemplo, as tarefas que lhe pedirem e quando o plano de ação for validado.
    </EmptyState>
  )
}

function OrganizationNotices() {
  const navigate = useNavigate()
  const toast = useToast()
  const notices = useApiQuery<NotificationPageDto>([...NOTICES_KEY, 'list'], `/notifications?pageSize=${PAGE_SIZE}`)
  const markRead = useMarkRead()
  const markAllRead = useMarkAllRead()
  const items = notices.data?.items ?? []
  const hasUnread = items.some((n) => !n.read)

  const open = (notice: NotificationDto) => {
    if (!notice.read) markRead.mutate(notice.id, { onError: (e) => toast.show(errorMessage(e), 'error') })
    if (notice.link) navigate(notice.link)
  }

  return (
    <>
      <PageHeader
        title="Notificações"
        subtitle={SUBTITLE}
        actions={hasUnread && (
          <Button
            variant="secondary"
            size="sm"
            onClick={() => markAllRead.mutate(undefined, { onError: (e) => toast.show(errorMessage(e), 'error') })}
            disabled={markAllRead.isPending}
          >
            <CheckCheck className="size-4" aria-hidden /> Marcar todas como lidas
          </Button>
        )}
      />
      {notices.isPending ? (
        <SkeletonRows rows={4} label="A carregar as notificações…" />
      ) : notices.isError ? (
        <ErrorState error={notices.error} onRetry={() => notices.refetch()} />
      ) : items.length === 0 ? (
        <Empty />
      ) : (
        <NoticeList notices={items} onOpen={open} />
      )}
    </>
  )
}

/**
 * A consultant's notices across clients (ADR 0006). The portfolio calls carry no organization, so a notice is read
 * and marked from its client's area: opening one goes to `/portfolio/<client>/notifications/<id>` ([OpenNotice]).
 */
function PortfolioNotices() {
  const navigate = useNavigate()
  const { organizations = [] } = useHost()
  const notices = useApiQuery<NotificationDto[]>([...NOTICES_KEY, 'portfolio'], '/notifications/portfolio')
  const items = notices.data ?? []
  const clientOf = (notice: NotificationDto) => organizations.find((o) => o.id === notice.organizationId)

  const open = (notice: NotificationDto) => {
    const client = clientOf(notice)
    if (client) navigate(`/portfolio/${encodeURIComponent(client.slug)}/notifications/${encodeURIComponent(notice.id)}`)
    else if (notice.link) navigate(notice.link)
  }

  return (
    <>
      <PageHeader title="Notificações" subtitle={SUBTITLE} />
      {notices.isPending ? (
        <SkeletonRows rows={4} label="A carregar as notificações…" />
      ) : notices.isError ? (
        <ErrorState error={notices.error} onRetry={() => notices.refetch()} />
      ) : items.length === 0 ? (
        <Empty />
      ) : (
        <NoticeList notices={items} onOpen={open} eyebrow={(n) => clientOf(n)?.name} />
      )}
    </>
  )
}
