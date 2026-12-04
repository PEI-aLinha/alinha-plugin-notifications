import { describe, expect, it } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import { ACME, BETA, fakeApi, notice, renderWithHost } from '../test/renderWithHost'
import { NotificationsPage } from './NotificationsPage'

const LIST = '/notifications?pageSize=50'
const page = (items: unknown[]) => ({ items, page: 0, pageSize: 50, total: items.length })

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

  it('shows the empty state with no notices', async () => {
    renderWithHost(<NotificationsPage />, { url: '/portfolio/notifications', host: { ...portfolio, api: fakeApi({ '/notifications/portfolio': [] }) } })

    expect(await screen.findByRole('heading', { name: 'Sem notificações' })).toBeInTheDocument()
  })
})
