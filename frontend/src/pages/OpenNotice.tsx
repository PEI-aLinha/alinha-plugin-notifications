import { useEffect, useRef } from 'react'
import { Navigate, useParams } from 'react-router'
import type { NotificationPageDto } from '@alinha/api-client'
import { useApiQuery } from '@alinha/plugin-sdk'
import { ErrorState, SkeletonRows } from '@alinha/ui'
import { appPath } from '../notices/appPath'
import { NOTICES_KEY, useMarkRead } from '../notices/queries'

/**
 * `/portfolio/:org/notifications/:notificationId`: a consultant opened a notice from the portfolio. Here the calls
 * carry the client, so the notice is marked read, then the page it points to opens.
 */
export function OpenNotice() {
  const { notificationId = '' } = useParams()
  const markRead = useMarkRead()
  const started = useRef(false)
  const notices = useApiQuery<NotificationPageDto>([...NOTICES_KEY, 'list'], '/notifications?pageSize=100')

  useEffect(() => {
    if (started.current || !notificationId) return
    started.current = true
    markRead.mutate(notificationId)
  }, [markRead, notificationId])

  if (markRead.isError) return <ErrorState error={markRead.error} onRetry={() => markRead.mutate(notificationId)} />
  if (notices.isError) return <ErrorState error={notices.error} onRetry={() => notices.refetch()} />
  if (!markRead.isSuccess || notices.isPending) return <SkeletonRows rows={2} label="A abrir a notificação…" />
  const link = appPath(notices.data.items.find((n) => n.id === notificationId)?.link)
  // Without a page of its own (or with one outside the app), back to the client's notices (one segment up).
  return <Navigate to={link ?? '..'} replace relative="path" />
}
