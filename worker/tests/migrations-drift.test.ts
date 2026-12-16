// The test environment has its own migration tree (#184), and that tree must
// not silently drift from the production schema the relay code expects.
//
// The test tree carries byte-identical copies of every production migration
// plus an explicit allowlist of test-only migrations that add the two captured
// content columns. Applying both trees to real SQLite must produce the same
// schema except for those exact nullable test-only columns.

import { readFileSync, readdirSync } from 'node:fs'
import { DatabaseSync } from 'node:sqlite'
import { describe, expect, it } from 'vitest'

const PRODUCTION_DIR = 'migrations'
const TEST_DIR = 'migrations-test'
const TEST_ONLY_MIGRATIONS = ['9000_test_capture_typed_content.sql']
const TEST_ONLY_COLUMNS: Record<string, string[]> = {
  reports: ['description_typed', 'reporter_address'],
}

function sqlFiles(dir: string): string[] {
  return readdirSync(dir)
    .filter((name) => name.endsWith('.sql'))
    .sort()
}

interface Column {
  name: string
  type: string
  notnull: number
  dflt_value: unknown
  pk: number
}

function schemaOf(dir: string): Record<string, Column[]> {
  const sqlite = new DatabaseSync(':memory:')
  for (const file of sqlFiles(dir)) {
    sqlite.exec(readFileSync(`${dir}/${file}`, 'utf8'))
  }
  const tables = sqlite
    .prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
    .all() as unknown as { name: string }[]
  const schema: Record<string, Column[]> = {}
  for (const { name } of tables) {
    schema[name] = sqlite.prepare(`PRAGMA table_info(${name})`).all() as unknown as Column[]
  }
  return schema
}

describe('the test migration tree tracks production migrations', () => {
  it('carries every production migration byte-for-byte and only allowlisted test-only files', () => {
    const production = sqlFiles(PRODUCTION_DIR)
    const test = sqlFiles(TEST_DIR)

    expect(production.length).toBeGreaterThan(0)
    expect(test.filter((name) => !production.includes(name))).toEqual(TEST_ONLY_MIGRATIONS)
    for (const name of production) {
      expect(test).toContain(name)
      expect(readFileSync(`${TEST_DIR}/${name}`, 'utf8')).toBe(
        readFileSync(`${PRODUCTION_DIR}/${name}`, 'utf8'),
      )
    }
  })

  it('differs from production schema only by the allowlisted nullable test-only columns', () => {
    const production = schemaOf(PRODUCTION_DIR)
    const test = schemaOf(TEST_DIR)

    expect(Object.keys(test)).toEqual(Object.keys(production))
    for (const table of Object.keys(production)) {
      const prodColumns = production[table]
      const testColumns = test[table]
      const prodNames = new Set(prodColumns.map((column) => column.name))

      for (const column of prodColumns) {
        expect(testColumns.find((candidate) => candidate.name === column.name)).toEqual(column)
      }

      const extras = testColumns.filter((column) => !prodNames.has(column.name))
      expect(extras.map((column) => column.name)).toEqual(TEST_ONLY_COLUMNS[table] ?? [])
      for (const extra of extras) {
        expect(extra).toMatchObject({ type: 'TEXT', notnull: 0, dflt_value: null, pk: 0 })
      }
    }
  })

  it('production schema has no place to keep either captured content field', () => {
    const production = schemaOf(PRODUCTION_DIR)
    const names = production.reports.map((column) => column.name)
    expect(names).not.toContain('description_typed')
    expect(names).not.toContain('reporter_address')
    expect(names).not.toContain('email')
  })
})
