// The test environment's configuration hazards (#184).
//
// Wrangler environments INHERIT the top-level routes block. A test environment
// deployed without `"routes": []` therefore takes borgarland.samtak.is away from
// production and every installed app stops working, silently. The config pins
// that key, and the test environment's own D1 id and migration tree, so a later
// edit cannot quietly reintroduce the inheritance hazard.

import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

interface WranglerConfig {
  name: string
  main?: string
  compatibility_date?: string
  routes?: unknown[]
  route?: unknown
  vars?: Record<string, string>
  d1_databases?: { binding: string; database_name: string; database_id: string; migrations_dir?: string }[]
  r2_buckets?: { binding: string; bucket_name: string; jurisdiction?: string }[]
  env?: Record<string, Partial<WranglerConfig>>
}

/** Parse the small JSON-with-comments subset wrangler.jsonc uses. */
function parseJsonc(text: string): WranglerConfig {
  let out = ''
  let inString = false
  let escaped = false
  for (let i = 0; i < text.length; i++) {
    const ch = text[i]
    const next = text[i + 1]
    if (inString) {
      out += ch
      if (escaped) escaped = false
      else if (ch === '\\') escaped = true
      else if (ch === '"') inString = false
      continue
    }
    if (ch === '"') {
      inString = true
      out += ch
      continue
    }
    if (ch === '/' && next === '/') {
      while (i < text.length && text[i] !== '\n') i++
      if (i < text.length) out += '\n'
      continue
    }
    if (ch === '/' && next === '*') {
      i += 2
      while (i < text.length && !(text[i] === '*' && text[i + 1] === '/')) i++
      i++
      continue
    }
    out += ch
  }
  return JSON.parse(out) as WranglerConfig
}

const config = parseJsonc(readFileSync('wrangler.jsonc', 'utf8'))

describe('the test environment cannot take production routes', () => {
  it('pins "routes": [] on env.test while production keeps its custom domain', () => {
    expect(config.routes).toEqual([{ pattern: 'borgarland.samtak.is', custom_domain: true }])
    expect(config.env?.test).toBeDefined()
    expect(config.env?.test?.routes).toEqual([])
    expect(config.env?.test?.route).toBeUndefined()
  })
})

describe('the test environment is a separate deployment of the same codebase', () => {
  it('has its own Worker name and leaves main and compatibility_date to the top level', () => {
    const test = config.env?.test
    expect(test?.name).toBe('borgarland-relay-test')
    expect(test?.name).not.toBe(config.name)
    expect(test?.main).toBeUndefined()
    expect(test?.compatibility_date).toBeUndefined()
  })

  it('has its own D1 binding, database id and migration tree', () => {
    const prod = config.d1_databases?.find((db) => db.binding === 'DB')
    const test = config.env?.test?.d1_databases?.find((db) => db.binding === 'DB')
    expect(prod?.database_name).toBe('borgarland-relay')
    expect(prod?.migrations_dir).toBe('migrations')
    expect(test).toBeDefined()
    expect(test?.database_name).toBe('borgarland-relay-test')
    expect(test?.database_id).not.toBe(prod?.database_id)
    expect(test?.migrations_dir).toBe('migrations-test')
  })

  it('binds its own photo bucket rather than production data', () => {
    const prod = config.r2_buckets?.find((bucket) => bucket.binding === 'PHOTOS')
    const test = config.env?.test?.r2_buckets?.find((bucket) => bucket.binding === 'PHOTOS')
    expect(test).toBeDefined()
    expect(test?.bucket_name).toBe('borgarland-photos-test')
    expect(test?.bucket_name).not.toBe(prod?.bucket_name)
    expect(test?.jurisdiction).toBe('eu')
  })

  it('commits the safety and capture switches off and names the environment', () => {
    expect(config.vars?.RELAY_ENV).toBe('production')
    expect(config.vars?.LIVE_SEND).toBe('off')
    expect(config.vars?.TEST_CAPTURE).toBe('off')
    expect(config.env?.test?.vars?.RELAY_ENV).toBe('test')
    expect(config.env?.test?.vars?.LIVE_SEND).toBe('off')
    expect(config.env?.test?.vars?.TEST_CAPTURE).toBe('off')
  })
})
