import { describe, expect, it } from 'vitest'
import { screen, waitFor } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import { fakeApi, notice, renderWithHost } from '../test/renderWithHost'
import { OpenNotice } from './OpenNotice'

const LIST = '/notifications?pageSize=100'
const routes = [{ path: '/portfolio/:org/notifications/:notificationId', element: <OpenNotice /> }]

describe('OpenNotice', () => {
  it('marks the notice read in its client, then opens its page', async () => {
    const api = fakeApi({
      'POST /notifications/n9/read': undefined,
      [LIST]: { items: [notice({ id: 'n9', link: '/portfolio/acme' })], page: 0, pageSize: 100, total: 1 },
    })
    const { router } = renderWithHost(null, { url: '/portfolio/acme/notifications/n9', routes, host: { api } })

    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/acme'))
    expect(api).toHaveBeenCalledWith('/notifications/n9/read', expect.objectContaining({ method: 'POST' }))
  })

  it('goes back to the client\'s notices when the notice has no page', async () => {
    const api = fakeApi({
      'POST /notifications/n9/read': undefined,
      [LIST]: { items: [], page: 0, pageSize: 100, total: 0 },
    })
    const { router } = renderWithHost(null, { url: '/portfolio/acme/notifications/n9', routes, host: { api } })

    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/acme/notifications'))
  })

  it('explains when the notice cannot be marked', async () => {
    const api = fakeApi({
      'POST /notifications/n9/read': new ApiError(404, '/notifications/n9/read'),
      [LIST]: { items: [], page: 0, pageSize: 100, total: 0 },
    })
    renderWithHost(null, { url: '/portfolio/acme/notifications/n9', routes, host: { api } })

    expect(await screen.findByRole('button', { name: /Tentar de novo/ })).toBeInTheDocument()
  })
})
