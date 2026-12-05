import { Bell } from 'lucide-react'
import { definePlugin } from '@alinha/plugin-sdk'
import { usePortfolioUnreadCount, useUnreadCount } from './notices/queries'
import { NotificationsPage } from './pages/NotificationsPage'
import { OpenNotice } from './pages/OpenNotice'

/**
 * The plugin's frontend entry point. The shell reads this object and mounts
 * the routes and the menu — nothing to register by hand in the shell.
 *   area 'client'     → /org/:org/<path>
 *   area 'consultant' → /portfolio/:org/<path>
 *   area 'portfolio'  → /portfolio/<path> (no organization; ADR 0006)
 * User-visible text (title, label) is in European Portuguese, plain language
 * (UI requirement in the technical report). Paths are in English.
 *
 * A bell in the header, not a side-menu entry: in the prototype notifications open from the header, for every role
 * (alinha#209). Clients reach their own in the organization area, a consultant across clients in the portfolio area;
 * its count is the bell's badge. Every role with an organization has `notification:read` and reads only their own
 * notices (notifications#4). A consultant opens a notice from the portfolio in its client's area, where it is marked
 * read ([OpenNotice]).
 */
const handle = { title: 'Notificações', resource: 'notification' }
const page = { path: 'notifications', handle, Component: NotificationsPage }

export default definePlugin({
  id: 'notifications',
  name: 'Notifications',
  routes: {
    client: [page],
    consultant: [page, { path: 'notifications/:notificationId', handle, Component: OpenNotice }],
    portfolio: [page],
  },
  nav: [
    {
      area: 'client', path: 'notifications', label: 'Notificações', icon: Bell, resource: 'notification',
      placement: 'header', useBadge: useUnreadCount,
    },
    {
      area: 'portfolio', path: 'notifications', label: 'Notificações', icon: Bell, resource: 'notification',
      placement: 'header', useBadge: usePortfolioUnreadCount,
    },
  ],
})
