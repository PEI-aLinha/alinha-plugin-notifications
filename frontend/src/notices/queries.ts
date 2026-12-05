import { useInfiniteQuery } from '@tanstack/react-query'
import type { NotificationDto, NotificationPageDto, UnreadCountDto } from '@alinha/api-client'
import { useApiMutation, useApiQuery, useHost, type HeaderBadge } from '@alinha/plugin-sdk'

/** Every query of this plugin starts with it, so one invalidation refreshes the list and the badge. */
export const NOTICES_KEY = ['notifications'] as const

/** How often the bell asks again while the page stays open. */
const BADGE_REFRESH_MS = 60_000

/** Notices one "Carregar mais" adds to an organization's list. */
export const PAGE_SIZE = 50

function useBadgeOf(key: string, path: string): HeaderBadge {
  const query = useApiQuery<UnreadCountDto>([...NOTICES_KEY, key], path, { refetchInterval: BADGE_REFRESH_MS })
  // A failed read shows no number rather than a stale or made-up one; the shell says the count is unavailable.
  return query.isError ? { isError: true } : { count: query.data?.unread }
}

/**
 * Badge of the bell in an organization area: the caller's unread notices there. The shell calls it once per page;
 * it polls every minute, and marking read invalidates [NOTICES_KEY], so the badge follows at once.
 */
export function useUnreadCount(): HeaderBadge {
  return useBadgeOf('unread', '/notifications/unread-count')
}

/** Badge of the bell in the consultant's portfolio: their unread notices across clients. Same refresh as above. */
export function usePortfolioUnreadCount(): HeaderBadge {
  return useBadgeOf('portfolio-unread', '/notifications/portfolio/unread-count')
}

/** The caller's notices in the current organization, newest first, [PAGE_SIZE] at a time ("Carregar mais"). */
export function useNoticePages() {
  const { api } = useHost()
  return useInfiniteQuery({
    queryKey: [...NOTICES_KEY, 'pages'],
    initialPageParam: 0,
    queryFn: ({ pageParam, signal }) =>
      api<NotificationPageDto>(`/notifications?page=${pageParam}&pageSize=${PAGE_SIZE}`, { signal }),
    getNextPageParam: (last) => ((last.page + 1) * last.pageSize < last.total ? last.page + 1 : undefined),
  })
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
