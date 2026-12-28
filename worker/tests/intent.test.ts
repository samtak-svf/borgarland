// #183: whether a report was meant for real is recorded, and decides nothing.
// The stored meaning is binary: absent/pre-migration reads as `test`
// ("not marked real"); `real` only from an explicit `intent=real` part
// (decision 0017). Nothing gates, filters, orders or promotes on it.

import { readdirSync, readFileSync } from 'node:fs'
import { DatabaseSync } from 'node:sqlite'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createTestApp, json, postReport, promoteReport, reportForm } from './helpers/fixtures'

const SUCCESS_200 =
  '<html><body><a href="/abendingar/senda-abendingu/ruslafotur/done/110999">done</a></body></html>'

function rowCount(sqlite: ReturnType<typeof createTestApp>['sqlite']): number {
  const rows = sqlite.prepare('SELECT COUNT(*) AS n FROM reports').all()
  return Number((rows[0] as { n: number }).n)
}

async function getReport(app: ReturnType<typeof createTestApp>['app'], id: string) {
  return app(new Request(`https://relay.local/api/reports/${id}`))
}

beforeEach(() => {
  vi.stubGlobal('fetch', () => {
    throw new Error('tests must never hit the real network')
  })
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('intent on the wire (#183)', () => {
  it('case 1: a part-less report is stored as test and read back as test', async () => {
    const { app } = createTestApp()
    const fd = reportForm({ intent: '__remove__' })
    fd.delete('intent')
    const response = await postReport(app, fd)
    expect(response.status).toBe(201)
    const body = await json(response)
    expect(body.report).toMatchObject({ intent: 'test' })

    const got = await getReport(app, (body.report as { id: string }).id)
    expect(got.status).toBe(200)
    expect((await json(got)).report).toMatchObject({ intent: 'test' })
  })

  it('case 2: intent=real is stored and read back as real', async () => {
    const { app } = createTestApp()
    const response = await postReport(app, reportForm({ intent: 'real' }))
    expect(response.status).toBe(201)
    const body = await json(response)
    expect(body.report).toMatchObject({ intent: 'real' })
    const got = await getReport(app, (body.report as { id: string }).id)
    expect((await json(got)).report).toMatchObject({ intent: 'real' })
  })

  it('case 3: an explicit intent=test is stored as test', async () => {
    const { app } = createTestApp()
    const response = await postReport(app, reportForm({ intent: 'test' }))
    expect(response.status).toBe(201)
    expect((await json(response)).report).toMatchObject({ intent: 'test' })
  })

  it('case 4: tokens outside the fixed enum are refused with invalid-intent and no row', async () => {
    for (const token of ['REAL', 'yes', 'true', '1', 'test-walk', 'realx']) {
      const { app, sqlite } = createTestApp()
      const response = await postReport(app, reportForm({ intent: token }))
      expect(response.status, token).toBe(400)
      expect((await json(response)).error, token).toBe('invalid-intent')
      expect(rowCount(sqlite), token).toBe(0)
    }
  })

  it('case 4b: an empty intent part reads as test, like an absent one', async () => {
    const { app } = createTestApp()
    const response = await postReport(app, reportForm({ intent: '' }))
    expect(response.status).toBe(201)
    expect((await json(response)).report).toMatchObject({ intent: 'test' })
  })

  it('case 4c: surrounding whitespace is trimmed before the enum check', async () => {
    const { app } = createTestApp()
    const response = await postReport(app, reportForm({ intent: '  real  ' }))
    expect(response.status).toBe(201)
    expect((await json(response)).report).toMatchObject({ intent: 'real' })
  })

  it('case 6: a duplicate re-post returns the original row and intent unchanged, even with a different or invalid intent', async () => {
    const { app } = createTestApp()
    const id = 'a'.repeat(32)
    const first = await postReport(app, reportForm({ intent: 'test', reportId: id }))
    expect(first.status).toBe(201)
    expect((await json(first)).report).toMatchObject({ intent: 'test' })

    const second = await postReport(app, reportForm({ intent: 'real', reportId: id }))
    expect(second.status).toBe(200)
    const body = await json(second)
    expect(body.duplicate).toBe(true)
    expect(body.report).toMatchObject({ intent: 'test' })

    const third = await postReport(app, reportForm({ intent: 'bogus', reportId: id }))
    expect(third.status).toBe(200)
    expect((await json(third)).report).toMatchObject({ intent: 'test' })
  })

  it('case 8: GET surfaces intent and the category under ReportRecord.category', async () => {
    const { app } = createTestApp()
    const response = await postReport(app, reportForm({ intent: 'real' }))
    expect(response.status).toBe(201)
    const id = ((await json(response)).report as { id: string }).id
    const got = await getReport(app, id)
    const report = (await json(got)).report as Record<string, unknown>
    expect(report.intent).toBe('real')
    expect(report.category).toBe('ruslafotur')
    expect(report).not.toHaveProperty('categorySlug')
  })
})

describe('intent decides nothing (0017)', () => {
  it('case 7: real and test rows build an identical city payload with no intent in it, and promote identically', async () => {
    async function promoteAndCapture(intent: string) {
      const captured: { form: FormData | null } = { form: null }
      const { app } = createTestApp({
        live: true,
        cityFetch: async (input, init) => {
          captured.form = await new Request(String(input), init).formData()
          return new Response(SUCCESS_200, { status: 200 })
        },
      })
      const filed = await postReport(app, reportForm({ intent }))
      expect(filed.status).toBe(201)
      const filedBody = await json(filed)
      const id = (filedBody.report as { id: string }).id
      // The would-be city payload echoed on arrival carries no intent either.
      expect(JSON.stringify(filedBody.cityPayload)).not.toContain('intent')
      const promoted = await promoteReport(app, id)
      expect(promoted.status).toBe(200)
      return captured.form
    }

    const testForm = await promoteAndCapture('test')
    const realForm = await promoteAndCapture('real')
    expect(testForm).not.toBeNull()
    expect(realForm).not.toBeNull()
    const entries = (f: FormData) =>
      [...f.entries()].map(([k, v]) => [k, v instanceof File ? `file:${v.name}:${v.size}` : String(v)]).sort()
    expect(entries(realForm!)).toEqual(entries(testForm!))
    expect(realForm!.has('intent')).toBe(false)
    expect(testForm!.has('intent')).toBe(false)
  })

  it('case 7b: the operator gate answers a real row exactly as a test row', async () => {
    for (const intent of ['test', 'real']) {
      const { app } = createTestApp({ live: true })
      const filed = await postReport(app, reportForm({ intent }))
      const id = ((await json(filed)).report as { id: string }).id
      const refused = await promoteReport(app, id, { key: null })
      expect(refused.status, intent).toBe(401)
    }
  })
})

describe('migration 0008 (#183)', () => {
  it('case 5: a row written before 0008 reads as test afterwards', () => {
    const files = readdirSync('migrations').filter((n) => n.endsWith('.sql')).sort()
    const sqlite = new DatabaseSync(':memory:')
    for (const file of files.filter((n) => !n.startsWith('0008'))) {
      sqlite.exec(readFileSync(`migrations/${file}`, 'utf8'))
    }
    sqlite
      .prepare(
        `INSERT INTO reports (id, category_slug, latitude, longitude, description, created_at)
         VALUES (?, ?, ?, ?, ?, ?)`,
      )
      .run('a'.repeat(32), 'ruslafotur', 64.14658919, -21.93279823, 'old row', '2026-01-01T00:00:00.000Z')
    const mig8 = files.find((n) => n.startsWith('0008'))
    expect(mig8, 'migration 0008 exists').toBeDefined()
    sqlite.exec(readFileSync(`migrations/${mig8}`, 'utf8'))
    const rows = sqlite.prepare('SELECT intent FROM reports WHERE id = ?').all('a'.repeat(32)) as {
      intent: string
    }[]
    expect(rows[0].intent).toBe('test')
  })
})
