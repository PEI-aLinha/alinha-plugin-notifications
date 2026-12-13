import { describe, expect, it } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import { ACME, BETA, fakeApi, notice, renderWithHost } from '../test/renderWithHost'
import { NotificationsPage } from './NotificationsPage'

const LIST = '/notifications?page=0&pageSize=50'
const page = (items: unknown[], number = 0, total = items.length) => ({ items, page: number, pageSize: 50, total })

describe('NotificationsPage in an organization', () => {
  it('lists the notices, unread ones marked', async () => {
    // Arrange
    const api = fakeApi({
      [LIST]: page([notice(), notice({ id: 'n2', title: 'Plano de ação e riscos validados', read: true, emailed: false })]),
    })

    // Act
    renderWithHost(<NotificationsPage />, { host: { api } })

    // Assert
    const list = await screen.findByRole('list', { name: 'Notificações' })
    const rows = within(list).getAllByRole('listitem')
    expect(rows).toHaveLength(2)
    expect(within(rows[0]).getByRole('img', { name: 'Por ler' })).toBeInTheDocument()
    expect(within(rows[0]).getByText('também por email')).toBeInTheDocument()
    expect(within(rows[1]).queryByRole('img', { name: 'Por ler' })).not.toBeInTheDocument()
  })

  it('says so when there are none', async () => {
    renderWithHost(<NotificationsPage />, { host: { api: fakeApi({ [LIST]: page([]) }) } })

    expect(await screen.findByRole('heading', { name: 'Sem notificações' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Marcar todas/ })).not.toBeInTheDocument()
  })

  it('explains a failure and retries', async () => {
    renderWithHost(<NotificationsPage />, { host: { api: fakeApi({ [LIST]: new ApiError(500, LIST) }) } })

    expect(await screen.findByRole('button', { name: /Tentar de novo/ })).toBeInTheDocument()
  })

  it('opening an unread notice marks it read and goes to its page', async () => {
    const api = fakeApi({ [LIST]: page([notice()]), 'POST /notifications/n1/read': undefined })
    const { router } = renderWithHost(<NotificationsPage />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: /Pedido a si: Registar os ativos/ }))

    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assets'))
    expect(api).toHaveBeenCalledWith('/notifications/n1/read', expect.objectContaining({ method: 'POST' }))
  })

  it('opening a read notice does not mark it again', async () => {
    const api = fakeApi({ [LIST]: page([notice({ read: true })]) })
    const { router } = renderWithHost(<NotificationsPage />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: /Pedido a si/ }))

    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assets'))
    expect(api).not.toHaveBeenCalledWith('/notifications/n1/read', expect.anything())
  })

  it('loads older notices with "Carregar mais"', async () => {
    // Arrange
    const first = Array.from({ length: 50 }, (_, i) => notice({ id: `a${i}`, title: `Pedido ${i}`, read: true }))
    const api = fakeApi({
      [LIST]: page(first, 0, 51),
      '/notifications?page=1&pageSize=50': page([notice({ id: 'old', title: 'O mais antigo', read: true })], 1, 51),
    })
    renderWithHost(<NotificationsPage />, { host: { api } })

    // Act
    fireEvent.click(await screen.findByRole('button', { name: 'Carregar mais' }))

    // Assert
    expect(await screen.findByRole('button', { name: /O mais antigo/ })).toBeInTheDocument()
    expect(within(screen.getByRole('list', { name: 'Notificações' })).getAllByRole('listitem')).toHaveLength(51)
    expect(screen.queryByRole('button', { name: 'Carregar mais' })).not.toBeInTheDocument()
  })

  it('offers to mark all as read when the unread ones are on a page not loaded yet', async () => {
    const api = fakeApi({ [LIST]: page([notice({ read: true })], 0, 60), '/notifications/unread-count': { unread: 3 } })
    renderWithHost(<NotificationsPage />, { host: { api } })

    expect(await screen.findByRole('button', { name: /Marcar todas como lidas/ })).toBeInTheDocument()
  })

  it('never opens a link that leaves the app', async () => {
    const api = fakeApi({ [LIST]: page([notice({ read: true, link: '//evil.example/x' })]) })
    const { router } = renderWithHost(<NotificationsPage />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: /Pedido a si/ }))

    expect(router.state.location.pathname).toBe('/org/acme/notifications')
  })

  it('marks all as read and reads the list again', async () => {
    let read = false
    const api = fakeApi({
      [LIST]: () => page([notice({ read })]),
      'POST /notifications/read-all': () => { read = true },
    })
    renderWithHost(<NotificationsPage />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: /Marcar todas como lidas/ }))

    await waitFor(() => expect(screen.queryByRole('img', { name: 'Por ler' })).not.toBeInTheDocument())
    expect(screen.queryByRole('button', { name: /Marcar todas/ })).not.toBeInTheDocument()
  })
})

describe('NotificationsPage in the consultant portfolio', () => {
  const portfolio = { tenantId: null, organization: null, organizations: [ACME, BETA] }

  it('names each notice\'s client and opens it in that client\'s area', async () => {
    const api = fakeApi({
      '/notifications/portfolio': [notice({ id: 'n9', organizationId: BETA.id, kind: 'assessment', title: 'Metalúrgica Exemplo submeteu a avaliação' })],
    })
    const { router } = renderWithHost(<NotificationsPage />, { url: '/portfolio/notifications', host: { ...portfolio, api } })

    const open = await screen.findByRole('button', { name: /submeteu a avaliação/ })
    expect(open).toHaveTextContent('Metalúrgica Exemplo')
    fireEvent.click(open)

    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/beta/notifications/n9'))
  })

  it('says the list stops at the newest 100', async () => {
    const many = Array.from({ length: 100 }, (_, i) => notice({ id: `p${i}`, title: `Aviso ${i}` }))
    renderWithHost(<NotificationsPage />, { url: '/portfolio/notifications', host: { ...portfolio, api: fakeApi({ '/notifications/portfolio': many }) } })

    expect(await screen.findByText(/Mostram-se as 100 notificações mais recentes/)).toBeInTheDocument()
  })

  it('shows the empty state with no notices', async () => {
    renderWithHost(<NotificationsPage />, { url: '/portfolio/notifications', host: { ...portfolio, api: fakeApi({ '/notifications/portfolio': [] }) } })

    expect(await screen.findByRole('heading', { name: 'Sem notificações' })).toBeInTheDocument()
  })
})

describe('NotificationsPage AI questions', () => {
  const reply = { id: 'c1', messages: [{ role: 'assistant', text: 'O aviso mais urgente é o dos ativos.', sources: [], organizationSources: [], notAnswered: false, heldForReview: false, createdAt: '2026-12-14T10:00:00Z' }] }
  const routes = () => ({ [LIST]: page([notice()]), 'POST /assistant/conversations': { id: 'c1', messages: [] }, '/assistant/conversations/c1/messages': reply })

  it('sends the question clicked to the assistant', async () => {
    const api = fakeApi(routes())
    renderWithHost(<NotificationsPage />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: 'O que é mais urgente?' }))

    expect(await screen.findByText('O aviso mais urgente é o dos ativos.')).toBeInTheDocument()
    const [, init] = api.mock.calls.find(([path]) => path === '/assistant/conversations/c1/messages')!
    expect(JSON.parse((init as RequestInit).body as string).text).toMatch(/qual é o mais urgente/)
  })

  it('does not offer it to someone who may not use the assistant', async () => {
    renderWithHost(<NotificationsPage />, { host: { api: fakeApi(routes()), can: (resource) => resource !== 'conversation' } })

    await screen.findByRole('list', { name: 'Notificações' })
    expect(screen.queryByRole('button', { name: 'O que é mais urgente?' })).not.toBeInTheDocument()
  })

  it('does not offer it when there are no notices', async () => {
    renderWithHost(<NotificationsPage />, { host: { api: fakeApi({ [LIST]: page([]) }) } })

    await screen.findByRole('heading', { name: 'Sem notificações' })
    expect(screen.queryByRole('button', { name: 'O que é mais urgente?' })).not.toBeInTheDocument()
  })
})
