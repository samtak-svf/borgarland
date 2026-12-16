// The live-send gate. This is the one place the relay decides whether the final
// POST to the city may happen, and its default is the safe path: deploying with
// no extra configuration leaves the relay in dry run, where it does everything
// except the POST, records the row and returns what it would have sent.
//
// It is TWO things, and they answer different questions (#168).
//
//   - LIVE_SEND is the SWITCH: whether reports are meant to go to the city. It
//     is a plain var in wrangler.jsonc, committed as "off", because a switch's
//     whole job is to be readable — `grep LIVE_SEND wrangler.jsonc` answers
//     "is this live?" without listing anyone's secrets, and flipping it is the
//     same gesture in both directions rather than `secret put` one way and
//     `secret delete` the other. It also means going live is a commit and a
//     review, which is what decision 0006 wants it to cost.
//
//   - CITY_SEND_KEY is the CAPABILITY: a strong token (≥32 characters of
//     [A-Za-z0-9_-]) held as a secret binding, which the switch alone cannot
//     conjure. A casual value — "true", "1", a copy of some other variable, a
//     typo — fails the shape check and the relay stays in dry run. The only way
//     to pass is to deliberately generate a strong random token and put it with
//     `wrangler secret put CITY_SEND_KEY` against a specific account.
//
// Both are required. That is why a committed var is safe here in a way an
// earlier version of this file argued it would not be: a stray "on" reaching an
// environment with no key arms nothing, and — the part that matters — it says
// so, as `key-missing`, instead of looking like off.
//
// Read that as narrowly as it is written. It is a statement about a KEYLESS
// environment, and production is not one: the secret put for the 2026-08-30
// submission is still there, so in production the switch is the ONLY thing
// standing between a deploy and an armed relay. What limits the damage there is
// the other gate entirely — reserveLiveReport's row is spent, so an armed
// production relay files nothing and answers 409 to everyone. An earlier version
// of this comment stated the keyless protection without the qualifier, which
// read as a guarantee about the one environment it does not cover (found by
// review, 2026-08-30).
//
// Which is the whole point of resolving to a NAMED STATE rather than a boolean.
// The old gate had three states and could only report two: a CITY_SEND_KEY that
// was set but refused by the pattern was indistinguishable from no key at all,
// so the one configuration most likely to be a mistake was the one nothing
// could see. Every state below is reported by /api/health.
//
// There is deliberately no per-request way to opt out: a buggy or malicious app
// cannot force a live send. Only the operator's own configuration can, and the
// operator cannot get there by accident.

import type { Env } from './env'

const LIVE_SEND_KEY_PATTERN = /^[A-Za-z0-9_-]{32,}$/

type GateEnv = Pick<Env, 'CITY_SEND_KEY' | 'LIVE_SEND'>

/** Where the switch is set. Absent reads as `off`; that is the enforced default. */
export type SwitchPosition = 'on' | 'off' | 'unrecognised'

/** What the capability secret is in. */
export type KeyCondition = 'valid' | 'refused' | 'absent'

/**
 * The resolved gate. Only `armed` sends.
 *
 * `key-refused` and `key-missing` exist so that "the switch is on but nothing
 * will happen" is a state somebody can read, rather than a silence they have to
 * infer by checking a regex against a secret they cannot see.
 */
export type LiveSendState = 'off' | 'armed' | 'key-refused' | 'key-missing'

export interface LiveSendReadout {
  state: LiveSendState
  switch: SwitchPosition
  key: KeyCondition
}

function readSwitch(value: unknown): SwitchPosition {
  if (typeof value !== 'string') return 'off'
  const normalised = value.trim().toLowerCase()
  if (normalised === '') return 'off'
  if (normalised === 'on') return 'on'
  if (normalised === 'off') return 'off'
  // Not "true", not "1", not "yes". A switch that honoured near-misses would be
  // guessing at intent on the one decision this project refuses to guess at —
  // and an unrecognised value is reported as itself rather than quietly as off,
  // because a typo that reads as "off" is how somebody concludes the switch is
  // broken when it is their spelling.
  return 'unrecognised'
}

function readKey(value: unknown): KeyCondition {
  if (typeof value !== 'string' || value === '') return 'absent'
  return LIVE_SEND_KEY_PATTERN.test(value) ? 'valid' : 'refused'
}

/**
 * The gate, resolved. Safe to serialise: it names conditions, never values.
 */
export function resolveLiveSend(env: GateEnv): LiveSendReadout {
  const position = readSwitch(env.LIVE_SEND)
  const key = readKey(env.CITY_SEND_KEY)

  // The switch is asked first, so that an off relay is `off` whatever the key
  // is in — but `key` still reports the key's own condition, so a refused
  // secret is legible before the switch is ever flipped rather than at the
  // moment somebody is depending on it.
  const state: LiveSendState =
    position !== 'on'
      ? 'off'
      : key === 'valid'
        ? 'armed'
        : key === 'refused'
          ? 'key-refused'
          : 'key-missing'

  return { state, switch: position, key }
}

export function isLiveSendEnabled(env: GateEnv): boolean {
  return resolveLiveSend(env).state === 'armed'
}

export function isDryRun(env: GateEnv): boolean {
  return !isLiveSendEnabled(env)
}

// ---------------------------------------------------------------------------
// Which environment is answering, and the test-only content capture (#184).
//
// The test environment has its own D1, so the one-submission gate is per
// database and its safety rests on the committed-off LIVE_SEND switch and a
// CITY_SEND_KEY that is never put there. GET /api/health names the environment
// so an operator reading a response always knows which relay answered.
//
// Production deliberately keeps neither the reporter's address nor the
// description as typed (#163, decision 0015). Those two fields live only in the
// test environment's schema (migrations-test/), behind a second committed-off
// switch, TEST_CAPTURE, that only enables when RELAY_ENV is `test`. A value
// that is not exactly `on` is reported as `unrecognised` rather than guessed at,
// mirroring LIVE_SEND, because a typo must not read as a deliberate decision.
// ---------------------------------------------------------------------------

type EnvironmentEnv = Pick<Env, 'RELAY_ENV'>
type CaptureEnv = Pick<Env, 'RELAY_ENV' | 'TEST_CAPTURE'>

/** `unknown` for an absent or unrecognised binding, never a guessed production. */
export type RelayEnvironment = 'production' | 'test' | 'unknown'

export function resolveEnvironment(env: EnvironmentEnv): RelayEnvironment {
  if (typeof env.RELAY_ENV !== 'string') return 'unknown'
  const normalised = env.RELAY_ENV.trim().toLowerCase()
  if (normalised === 'production') return 'production'
  if (normalised === 'test') return 'test'
  return 'unknown'
}

export type CaptureSwitchPosition = 'on' | 'off' | 'unrecognised'
export type TypedContentCaptureState = 'enabled' | 'off'

export interface TypedContentCaptureReadout {
  state: TypedContentCaptureState
  environment: RelayEnvironment
  switch: CaptureSwitchPosition
}

function readCaptureSwitch(value: unknown): CaptureSwitchPosition {
  if (typeof value !== 'string') return 'off'
  const normalised = value.trim().toLowerCase()
  if (normalised === '') return 'off'
  if (normalised === 'on') return 'on'
  if (normalised === 'off') return 'off'
  return 'unrecognised'
}

/**
 * The capture gate, resolved. Conditions only, safe to serialise. `enabled`
 * requires BOTH the test environment and the switch on; production is off
 * whatever the switch says.
 */
export function resolveTypedContentCapture(env: CaptureEnv): TypedContentCaptureReadout {
  const environment = resolveEnvironment(env)
  const position = readCaptureSwitch(env.TEST_CAPTURE)
  const state: TypedContentCaptureState = environment === 'test' && position === 'on' ? 'enabled' : 'off'
  return { state, environment, switch: position }
}

export function isTypedContentCaptureEnabled(env: CaptureEnv): boolean {
  return resolveTypedContentCapture(env).state === 'enabled'
}
