import { Bell } from 'lucide-react'
import { definePlugin } from '@alinha/plugin-sdk'
import { NotificationsPage } from './pages/NotificationsPage'

/**
 * The plugin's frontend entry point. The shell reads this object and mounts
 * the routes and the menu — nothing to register by hand in the shell.
 *   area 'client'     → /org/:org/<path>
 *   area 'consultant' → /portfolio/:org/<path>
 * User-visible text (title, label) is in European Portuguese, plain language
 * (UI requirement in the technical report). Paths are in English.
 *
 * A bell in the header, not a side-menu entry: in the prototype notifications open from the header, for every role
 * (alinha#209). Clients reach their own in the organization area, a consultant across clients in the portfolio area.
 * Neither entry nor page has a `resource`: each person reads their own notifications, and this plugin declares no
 * permission (plugin.yaml). The shell's menu test allow-lists them.
 */
const page = { path: 'notifications', handle: { title: 'Notificações' }, Component: NotificationsPage }

export default definePlugin({
  id: 'notifications',
  name: 'Notifications',
  routes: {
    client: [page],
    portfolio: [page],
  },
  nav: [
    { area: 'client', path: 'notifications', label: 'Notificações', icon: Bell, placement: 'header' },
    { area: 'portfolio', path: 'notifications', label: 'Notificações', icon: Bell, placement: 'header' },
  ],
})
