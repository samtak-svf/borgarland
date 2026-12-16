// Test-only capture of the typed description and the reporter's address (#184),
// and the health readout that names which environment is answering.
//
// Production deliberately keeps neither (#163, decision 0015). The test
// environment has its own D1 and migration tree, and captures only when BOTH
// its committed-off TEST_CAPTURE switch is on AND RELAY_ENV says test. The
// switch is committed off in wrangler.jsonc; enabling it is a deliberate act
// against the test worker, never something a request can ask for.

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createTestApp, json, postReport, reportForm } from './helpers/fixtures'

beforeEach(() => {
  vi.stubGlobal(
    'fetch',
    () => {
      throw new Error('tests must never hit the real network')
    },
  )
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('production keeps neither captured content field', () => {
  it('stores no typed description and no address, and has no schema column for either', async () => {
    const { app, sqlite } = createTestApp()
    const typed = 'Full ruslafata við stíginn'
    const response = await postReport(app, reportForm({ description: typed, email: 'nafn@example.is' }))
    expect(response.status).toBe(201)

    const columns = sqlite
      .prepare('PRAGMA table_info(reports)')
      .all()
      .map((column) => (column as { name: string }).name)
    expect(columns).not.toContain('description_typed')
    expect(columns).not.toContain('reporter_address')

    const row = sqlite.prepare('SELECT * FROM reports').all()[0] as Record<string, unknown>
    expect(String(row.description)).toContain('Næsta skráða heimilisfang')
    expect(JSON.stringify(row)).not.toContain('nafn@example.is')

    const body = await json(response)
    const report = body.report as Record<string, unknown>
    expect(report.descriptionTyped).toBeNull()
    expect(report.reporterAddress).toBeNull()
  })

  it('cannot capture even if the switch is stray-on when the environment is production', async () => {
    const { app, sqlite } = createTestApp({
      schema: 'test',
      environment: 'production',
      testCapture: 'on',
    })
    const response = await postReport(
      app,
      reportForm({ description: 'Lýsing eins og slegin inn', email: 'nafn@example.is' }),
    )
    expect(response.status).toBe(201)

    const row = sqlite
      .prepare('SELECT description_typed, reporter_address FROM reports')
      .all()[0] as Record<string, unknown>
    expect(row.description_typed).toBeNull()
    expect(row.reporter_address).toBeNull()
  })
})

describe('the test environment captures only with its switch on', () => {
  it('keeps both fields null when the committed-off switch is off', async () => {
    const { app, sqlite } = createTestApp({
      schema: 'test',
      environment: 'test',
      testCapture: 'off',
    })
    const response = await postReport(
      app,
      reportForm({ description: 'Lýsing eins og slegin inn', email: 'nafn@example.is' }),
    )
    expect(response.status).toBe(201)

    const row = sqlite
      .prepare('SELECT description_typed, reporter_address FROM reports')
      .all()[0] as Record<string, unknown>
    expect(row.description_typed).toBeNull()
    expect(row.reporter_address).toBeNull()
  })

  it.each(['true', '1', 'yes', 'enabled'])('does not capture on near-miss switch %j', async (value) => {
    const { app, sqlite } = createTestApp({
      schema: 'test',
      environment: 'test',
      testCapture: value,
    })
    await postReport(app, reportForm({ email: 'nafn@example.is' }))
    const row = sqlite
      .prepare('SELECT description_typed, reporter_address FROM reports')
      .all()[0] as Record<string, unknown>
    expect(row.description_typed).toBeNull()
    expect(row.reporter_address).toBeNull()
  })

  it('in test with the switch on, keeps the description as typed and the address as sent', async () => {
    const { app, sqlite } = createTestApp({
      schema: 'test',
      environment: 'test',
      testCapture: 'on',
    })
    const typed = 'Full ruslafata við stíginn  '
    const response = await postReport(app, reportForm({ description: typed, email: 'nafn@example.is' }))
    expect(response.status).toBe(201)

    const row = sqlite
      .prepare('SELECT description, description_typed, reporter_address, city_payload FROM reports')
      .all()[0] as Record<string, unknown>
    expect(row.description_typed).toBe(typed)
    expect(row.reporter_address).toBe('nafn@example.is')
    // The composed description still carries the crew's block, and the stored
    // city payload still drops the address (migration 0004 / #186).
    expect(String(row.description).startsWith(typed)).toBe(true)
    expect(String(row.description)).toContain('Næsta skráða heimilisfang')
    const stored = JSON.parse(String(row.city_payload)) as { fields: Record<string, unknown> }
    expect(stored.fields.description).toContain('Næsta skráða heimilisfang í Staðfangaskrá: Laugavegur 1')
    expect(stored.fields.email).toBeUndefined()

    const report = (await json(response)).report as Record<string, unknown>
    expect(report.descriptionTyped).toBe(typed)
    expect(report.reporterAddress).toBe('nafn@example.is')
  })

  it('the captured fields read back through GET in the test environment', async () => {
    const { app } = createTestApp({
      schema: 'test',
      environment: 'test',
      testCapture: 'on',
    })
    const typed = 'Lýsing eins og slegin inn'
    await postReport(app, reportForm({ description: typed, email: 'nafn@example.is' }))
    const response = await app(new Request('https://relay.local/api/reports/a1b2c3d4e5f60718'))
    expect(response.status).toBe(200)
    const report = (await json(response)).report as Record<string, unknown>
    expect(report.descriptionTyped).toBe(typed)
    expect(report.reporterAddress).toBe('nafn@example.is')
  })
})

describe('health names the environment and the capture state', () => {
  it('reports production from its committed binding', async () => {
    const { app, sqlite } = createTestApp({ environment: 'production' })
    sqlite
      .prepare(
        'INSERT INTO addresses (svfnr, street_nf, house_number, house_letter, postal_code, lat, lng)' +
          " VALUES (0, 'Laugavegur', 1, NULL, '101', 64.1465, -21.9327)",
      )
      .run()
    const body = await json(await app(new Request('https://relay.local/api/health')))
    expect(body.environment).toBe('production')
    expect(body.typedContentCapture).toEqual({
      state: 'off',
      environment: 'production',
      switch: 'off',
    })
  })

  it('reports test and the committed-off capture switch', async () => {
    const { app, sqlite } = createTestApp({
      schema: 'test',
      environment: 'test',
      testCapture: 'off',
    })
    sqlite
      .prepare(
        'INSERT INTO addresses (svfnr, street_nf, house_number, house_letter, postal_code, lat, lng)' +
          " VALUES (0, 'Laugavegur', 1, NULL, '101', 64.1465, -21.9327)",
      )
      .run()
    const body = await json(await app(new Request('https://relay.local/api/health')))
    expect(body.environment).toBe('test')
    expect(body.typedContentCapture).toEqual({
      state: 'off',
      environment: 'test',
      switch: 'off',
    })
  })

  it('reports capture enabled only when the environment is test and the switch is on', async () => {
    const { app, sqlite } = createTestApp({
      schema: 'test',
      environment: 'test',
      testCapture: 'on',
    })
    sqlite
      .prepare(
        'INSERT INTO addresses (svfnr, street_nf, house_number, house_letter, postal_code, lat, lng)' +
          " VALUES (0, 'Laugavegur', 1, NULL, '101', 64.1465, -21.9327)",
      )
      .run()
    const body = await json(await app(new Request('https://relay.local/api/health')))
    expect(body.environment).toBe('test')
    expect(body.typedContentCapture).toEqual({
      state: 'enabled',
      environment: 'test',
      switch: 'on',
    })
  })

  it('reports unknown when no environment binding is present', async () => {
    const { app, sqlite } = createTestApp()
    sqlite
      .prepare(
        'INSERT INTO addresses (svfnr, street_nf, house_number, house_letter, postal_code, lat, lng)' +
          " VALUES (0, 'Laugavegur', 1, NULL, '101', 64.1465, -21.9327)",
      )
      .run()
    const body = await json(await app(new Request('https://relay.local/api/health')))
    expect(body.environment).toBe('unknown')
    expect((body.typedContentCapture as Record<string, unknown>).state).toBe('off')
  })
})
