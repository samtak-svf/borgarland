#!/usr/bin/env node
//
// Fails when the iPad configuration in ios/project.yml is not the decided one.
//
//   node scripts/check-ipad-config.mjs
//
// There was no seam that read project.yml's device family or orientations:
// `TARGETED_DEVICE_FAMILY: "1"` kept the app an iPhone app in iPad
// compatibility mode, and nothing said so. The decision this pins:
//
//   - The app target is family "1,2" — iPhone and iPad, native on both.
//   - iPhone orientations stay portrait only, unchanged.
//   - iPad orientations are portrait only, deliberately: the app opens on
//     the camera, and CameraPreview has no rotation path (`updateUIView`
//     sets only the video gravity; nothing in ios/Sources sets a video
//     orientation), so a landscape iPad would frame the shot sideways even
//     though the uploaded bytes are EXIF-uprighted by PhotoUpload.prepare.
//     Landscape is a follow-up that adds preview rotation first and proves
//     it on a real iPad, not a default toggle here.
//   - An iPad-family app with fewer than all four orientations must opt out
//     of iPad multitasking instead: App Store validation rejects the bundle
//     otherwise (ITMS-90474, which rejected both build-11 uploads). The
//     opt-out is `UIRequiresFullScreen: true`. Apple deprecated that key
//     from iPadOS 26 (TN3192), and under the iOS 27 SDK it no longer opts
//     out at all; on the iOS 26 SDK this repo builds with, it still does,
//     which is why the opt-out is used knowingly and temporarily (#284
//     carries the SDK-27 replacement).
//   - The UITests target stays family "1": ios-ci.yml resolves an iPhone
//     simulator for the UI tests, so its family is not the app's to widen.
//
// ios/project.yml is the one place these facts live (the Xcode project is
// generated from it and never committed), so this reads it directly instead
// of unpacking a build.

import { readFileSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..')
const text = readFileSync(join(ROOT, 'ios/project.yml'), 'utf8')
  .split('\n')
  .filter((line) => !line.trimStart().startsWith('#'))
  .join('\n')

// The app target's section: from its `Borgarland:` under `targets:` to the
// UITests target. The scheme reuses the same name further down, so both
// ends are anchored on the two-space target indentation.
const start = text.indexOf('\n  Borgarland:\n')
const end = text.indexOf('\n  BorgarlandUITests:')
const app = start >= 0 && end > start ? text.slice(start, end) : ''

const family = app.match(/TARGETED_DEVICE_FAMILY:\s*"([^"]+)"/)?.[1]
const orientations = (key) => {
  const block = app.match(new RegExp(`${key}:\\s*\\n((?:\\s*-\\s*\\w+\\n?)+)`))?.[1]
  return block ? [...block.matchAll(/-\s*(\w+)/g)].map((m) => m[1]) : undefined
}
const iphone = orientations('UISupportedInterfaceOrientations')
const ipad = orientations('UISupportedInterfaceOrientations~ipad')
const fullScreen = app.match(/UIRequiresFullScreen:\s*(\w+)/)?.[1]
const ALL_IPAD_ORIENTATIONS = [
  'UIInterfaceOrientationPortrait',
  'UIInterfaceOrientationPortraitUpsideDown',
  'UIInterfaceOrientationLandscapeLeft',
  'UIInterfaceOrientationLandscapeRight',
]

const failures = []
if (!app) failures.push('ios/project.yml: no Borgarland app target section found')
if (family === undefined) failures.push('ios/project.yml: app target names no TARGETED_DEVICE_FAMILY')
else if (family !== '1,2') failures.push(`ios/project.yml: app TARGETED_DEVICE_FAMILY is "${family}", the decision is "1,2" (iPhone and iPad)`)
if (!iphone) failures.push('ios/project.yml: app declares no UISupportedInterfaceOrientations')
else if (JSON.stringify(iphone) !== JSON.stringify(['UIInterfaceOrientationPortrait'])) {
  failures.push(`ios/project.yml: iPhone orientations are [${iphone.join(', ')}], unchanged means portrait only`)
}
if (!ipad) failures.push('ios/project.yml: app declares no UISupportedInterfaceOrientations~ipad — the iPad orientation decision is unwritten')
else if (JSON.stringify(ipad) !== JSON.stringify(['UIInterfaceOrientationPortrait'])) {
  failures.push(`ios/project.yml: iPad orientations are [${ipad.join(', ')}], the decision is portrait only (see the header of this script)`)
}
// ITMS-90474: an iPad-family app must either declare all four orientations
// or opt out of multitasking with UIRequiresFullScreen. Fewer than four
// orientations without the opt-out is a rejected upload, not a style choice.
const isIpadFamily = family?.split(',').map((s) => s.trim()).includes('2')
const allFourIpad = ipad && [...ipad].sort().join(',') === [...ALL_IPAD_ORIENTATIONS].sort().join(',')
if (isIpadFamily && !allFourIpad && fullScreen !== 'true') {
  failures.push(`ios/project.yml: iPad family with orientations [${(ipad ?? []).join(', ')}] and UIRequiresFullScreen ${fullScreen ?? 'unset'} — App Store validation requires all four iPad orientations or the multitasking opt-out (ITMS-90474)`)
}

if (failures.length) {
  console.error(failures.map((f) => `check-ipad-config: ${f}`).join('\n'))
  process.exit(1)
}
console.log(`check-ipad-config: app family "1,2"; iPhone portrait only (unchanged); iPad portrait only (decided); multitasking opted out via UIRequiresFullScreen (ITMS-90474, temporary per TN3192/#284)`)
