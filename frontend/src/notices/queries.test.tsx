import { describe, expect, it } from 'vitest'
import { screen } from '@testing-library/react'
import { ApiError, type HeaderBadge } from '@alinha/plugin-sdk'
import { fakeApi, renderWithHost } from '../test/renderWithHost'
import { usePortfolioUnreadCount, useUnreadCount } from './queries'

function Count({ useCount }: { useCount: () => HeaderBadge }) {
  const badge = useCount()
  return <output>{badge.isError ? 'erro' : badge.count ?? 'nada'}</output>
}

describe('bell badge counts', () => {
  it('reads the unread notices of the organization', async () => {
    renderWithHost(<Count useCount={useUnreadCount} />, { host: { api: fakeApi({ '/notifications/unread-count': { unread: 4 } }) } })

    expect(await screen.findByText('4')).toBeInTheDocument()
  })

  it('reads the unread notices across the portfolio', async () => {
    renderWithHost(<Count useCount={usePortfolioUnreadCount} />, {
      host: { tenantId: null, api: fakeApi({ '/notifications/portfolio/unread-count': { unread: 7 } }) },
    })

    expect(await screen.findByText('7')).toBeInTheDocument()
  })

  it('reports a failed read as an error, not as zero', async () => {
    renderWithHost(<Count useCount={useUnreadCount} />, {
      host: { api: fakeApi({ '/notifications/unread-count': new ApiError(500, '/notifications/unread-count') }) },
    })

    expect(await screen.findByText('erro')).toBeInTheDocument()
  })
})
