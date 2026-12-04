import type { ReactNode } from 'react'
import { render } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { createMemoryRouter, RouterProvider, type RouteObject } from 'react-router'
import { vi } from 'vitest'
import type { NotificationDto } from '@alinha/api-client'
import { ApiError, PluginHostContext, type PluginHost } from '@alinha/plugin-sdk'
import { ToastProvider } from '@alinha/ui'

type Route = (path: string, init?: RequestInit) => unknown

/**
 * A fake `host.api` answering by `METHOD path` or path (query string included). A function answer gets the request;
 * an Error is thrown. Unknown paths fail the test.
 */
export function fakeApi(routes: Record<string, unknown>) {
  return vi.fn(async (path: string, init?: RequestInit) => {
    const key = Object.keys(routes).find((k) => (init?.method ?? 'GET') + ' ' + path === k || path === k)
    if (!key) throw new ApiError(404, path, undefined, { code: 'TEST_UNKNOWN', detail: `Unexpected ${path}` })
    const answer = routes[key]
    const value = typeof answer === 'function' ? (answer as Route)(path, init) : answer
    if (value instanceof Error) throw value
    return value === undefined ? undefined : structuredClone(value)
  }) as unknown as PluginHost['api'] & ReturnType<typeof vi.fn>
}

export const ACME = { id: 't1', slug: 'acme', name: 'Componentes Águeda' }
export const BETA = { id: 't2', slug: 'beta', name: 'Metalúrgica Exemplo' }

export function notice(overrides: Partial<NotificationDto> = {}): NotificationDto {
  return {
    id: 'n1', organizationId: ACME.id, kind: 'task', title: 'Pedido a si: Registar os ativos', body: 'Registo de ativos.',
    link: '/org/acme/assets', emailed: true, read: false, createdAt: new Date().toISOString(),
    ...overrides,
  }
}

/** Renders `ui` at `url` with a fake shell host (an analyst of ACME unless `host` says otherwise). */
export function renderWithHost(
  ui: ReactNode,
  { url = '/org/acme/notifications', host = {}, routes = [] }: { url?: string; host?: Partial<PluginHost>; routes?: RouteObject[] } = {},
) {
  const fullHost: PluginHost = {
    tenantId: ACME.id,
    organization: ACME,
    user: { id: 'u1', name: 'Rui Santos', roles: ['analyst'] },
    can: () => true,
    api: vi.fn(async () => { throw new Error('unexpected API call') }) as PluginHost['api'],
    reauthenticate: vi.fn(),
    ...host,
  }
  const router = createMemoryRouter(
    [...routes, { path: '*', element: ui }],
    { initialEntries: [url] },
  )
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false }, mutations: { retry: false } } })
  const view = render(
    <QueryClientProvider client={queryClient}>
      <PluginHostContext.Provider value={fullHost}>
        <ToastProvider>
          <RouterProvider router={router} />
        </ToastProvider>
      </PluginHostContext.Provider>
    </QueryClientProvider>,
  )
  return { ...view, router, host: fullHost, queryClient }
}
