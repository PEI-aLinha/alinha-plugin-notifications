import type { NotificationDto, UnreadCountDto } from '@alinha/api-client'
import { useApiMutation, useApiQuery } from '@alinha/plugin-sdk'

/** Every query of this plugin starts with it, so one invalidation refreshes the list and the badge. */
export const NOTICES_KEY = ['notifications'] as const

/** How often the bell asks again while the page stays open. */
const BADGE_REFRESH_MS = 60_000

/** Badge of the bell in an organization area: the caller's unread notices there. */
export function useUnreadCount(): number | undefined {
  return useApiQuery<UnreadCountDto>([...NOTICES_KEY, 'unread'], '/notifications/unread-count', {
    refetchInterval: BADGE_REFRESH_MS,
  }).data?.unread
}

/** Badge of the bell in the consultant's portfolio: their unread notices across clients. */
export function usePortfolioUnreadCount(): number | undefined {
  return useApiQuery<UnreadCountDto>([...NOTICES_KEY, 'portfolio-unread'], '/notifications/portfolio/unread-count', {
    refetchInterval: BADGE_REFRESH_MS,
  }).data?.unread
}

/** Marks one notice of the current organization as read; already read is fine. */
export function useMarkRead() {
  return useApiMutation<NotificationDto['id'], void>({
    path: (id) => `/notifications/${encodeURIComponent(id)}/read`,
    invalidates: [NOTICES_KEY],
  })
}

export function useMarkAllRead() {
  return useApiMutation<void, void>({ path: '/notifications/read-all', invalidates: [NOTICES_KEY] })
}
