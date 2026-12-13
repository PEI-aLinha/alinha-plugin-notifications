import { Bell, CheckCheck } from 'lucide-react'
import { useNavigate } from 'react-router'
import type { NotificationDto, NotificationPageDto } from '@alinha/api-client'
import { errorMessage, useApiQuery, useHost } from '@alinha/plugin-sdk'
import { Button, EmptyState, ErrorState, PageHeader, SkeletonRows, useToast } from '@alinha/ui'
import { PageAi, type AiQuestion } from '../PageAi'
import { appPath } from '../notices/appPath'
import { NoticeList } from '../notices/NoticeList'
import { NOTICES_KEY, useMarkAllRead, useMarkRead, useNoticePages, useUnreadCount } from '../notices/queries'

/** Most notices the portfolio list returns (the API's window, newest first across clients). */
const PORTFOLIO_WINDOW = 100

const AI_QUESTIONS: readonly [AiQuestion, ...AiQuestion[]] = [
  { label: 'Resumir os avisos com IA', question: 'Resume-me, em poucas frases e em linguagem simples, os avisos que tenho por ler e o que me pedem.' },
  { label: 'O que é mais urgente?', question: 'Dos meus avisos recentes, qual é o mais urgente e o que devo fazer a seguir?' },
]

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
  const notices = useNoticePages()
  const markRead = useMarkRead()
  const markAllRead = useMarkAllRead()
  const items = notices.data?.pages.flatMap((p: NotificationPageDto) => p.items) ?? []
  // Unread ones may sit on a page not loaded yet (the bell's count covers them): the button clears them all.
  const unread = useUnreadCount()
  const hasUnread = items.some((n) => !n.read) || (unread.count ?? 0) > 0

  const open = (notice: NotificationDto) => {
    if (!notice.read) markRead.mutate(notice.id, { onError: (e) => toast.show(errorMessage(e), 'error') })
    const to = appPath(notice.link)
    if (to) navigate(to)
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
        <>
          {/* Only in an organization: the assistant answers about one organization's data, which the portfolio has none of. */}
          <PageAi questions={AI_QUESTIONS} />
          <NoticeList notices={items} onOpen={open} />
          {notices.hasNextPage && (
            <Button
              variant="secondary"
              className="self-center"
              onClick={() => notices.fetchNextPage()}
              loading={notices.isFetchingNextPage}
            >
              Carregar mais
            </Button>
          )}
          {notices.isFetchNextPageError && (
            <p role="alert" className="text-center text-[0.875rem] text-ink-soft">
              Não foi possível carregar mais notificações. Tente de novo.
            </p>
          )}
        </>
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
    const to = appPath(notice.link)
    if (client) navigate(`/portfolio/${encodeURIComponent(client.slug)}/notifications/${encodeURIComponent(notice.id)}`)
    else if (to) navigate(to)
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
        <>
          <NoticeList notices={items} onOpen={open} eyebrow={(n) => clientOf(n)?.name} />
          {items.length >= PORTFOLIO_WINDOW && (
            <p className="text-center text-[0.875rem] text-ink-soft">
              Mostram-se as {PORTFOLIO_WINDOW} notificações mais recentes. As mais antigas estão nas notificações de
              cada cliente.
            </p>
          )}
        </>
      )}
    </>
  )
}
