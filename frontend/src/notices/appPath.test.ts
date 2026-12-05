import { describe, expect, it } from 'vitest'
import { appPath } from './appPath'

describe('appPath', () => {
  it('keeps a path of the app', () => {
    expect(appPath('/org/acme/tasks')).toBe('/org/acme/tasks')
    expect(appPath('/portfolio/acme')).toBe('/portfolio/acme')
  })

  it.each([
    'https://evil.example',
    '//evil.example',
    '/\\evil.example',
    'javascript:alert(1)',
    'org/acme',
    '/org/acme tasks',
    '/' + 'a'.repeat(500),
    '',
    null,
    undefined,
  ])('drops %s', (link) => {
    expect(appPath(link)).toBeUndefined()
  })
})
