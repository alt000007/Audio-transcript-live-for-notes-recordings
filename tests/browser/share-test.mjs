// Multi-select and the linked Google Drive file, with a fake Android side.
// Run from the repository root after `node standalone/build.mjs`.
import { chromium } from 'playwright'
import { readFileSync } from 'node:fs'

const html = readFileSync(new URL('../../android/app/src/main/assets/index.html', import.meta.url), 'utf8')
const b = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {})
const ctx = await b.newContext({ viewport: { width: 393, height: 830 }, isMobile: true, hasTouch: true })
const errs = []
const calls = []
await ctx.exposeFunction('__log', (c) => calls.push(c))
await ctx.addInitScript(() => {
  const doc = { linked: false, name: '', written: 0, bytes: 0, error: null }
  window.__doc = doc
  window.ScribeNative = {
    isNative: () => true, isRecording: () => false, startRecording() {}, stopRecording() {},
    getKey: () => 'gsk_x', setKey: () => true, diagnostics: () => '{"events":[]}', isBatteryUnrestricted: () => true,
    queueSnapshot: () => JSON.stringify({ jobs: [], organise: { name: true } }), namedJobs: () => '[]',
    shareText: (title, md) => { window.__log(JSON.stringify({ share: title, md })) },
    saveToDownloads: (name, md) => { window.__log('save:' + name); return 'Download/Scribe/' + name + '.md' },
    linkDocument: () => { doc.linked = true; doc.name = 'Scribe transcripts.md'; setTimeout(() => window.__scribeDocLinked(doc.name), 30) },
    linkedDocument: () => JSON.stringify(doc),
    writeLinkedDocument: (md) => { doc.written = Date.now(); doc.bytes = md.length; window.__log(JSON.stringify({ doc: md })); return true },
    unlinkDocument: () => { doc.linked = false },
  }
})
const page = await ctx.newPage()
page.on('pageerror', (e) => errs.push('pageerror: ' + e.message))
page.on('console', (m) => { if (m.type() === 'error' && !/favicon/.test(m.text())) errs.push('console: ' + m.text()) })
await page.route('https://appassets.androidplatform.net/**', (r) => r.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html }))
await page.goto('https://appassets.androidplatform.net/assets/index.html', { waitUntil: 'domcontentloaded' })
const assert = (c, m) => { if (!c) errs.push('ASSERT: ' + m) }

// A library: three Filosofia lectures (stored out of order), two Storia, one not named yet.
await page.evaluate(async () => {
  const row = (id, subject, number, theme, day) => ({
    id, subject, number, theme, title: subject ? `${subject} ${String(number).padStart(2, '0')} - ${theme}` : theme,
    startedAt: Date.UTC(2026, 9, day, 9), durationMs: 3600000, notes: null, incomplete: false,
    segments: [{ startMs: 0, text: `Testo della lezione ${theme}.` }],
  })
  for (const r of [row('f3', 'Filosofia', 3, 'Hegel', 20), row('f1', 'Filosofia', 1, 'Kant', 2), row('s1', 'Storia', 1, 'Napoleone', 3),
                   row('f2', 'Filosofia', 2, 'Fichte', 9), row('s2', 'Storia', 2, 'Vienna', 10), row('u1', '', 0, 'Registrazione 5', 11)]) await STORE.put(r)
})
await page.reload({ waitUntil: 'domcontentloaded' })
await page.waitForTimeout(500)
await page.tap('#tab-notes')

// 1. Select a whole subject and share it
await page.tap('#saved-select')
assert(!(await page.locator('#saved-bar').isHidden()), 'selection bar not shown')
await page.locator('#saved-subjects [data-subject="Filosofia"]').tap()
await page.tap('#sel-all')
console.log('1.', await page.textContent('#saved-bar-n'))
await page.tap('#sel-share')
const shared = JSON.parse(calls.find((c) => c.startsWith('{"share"')))
console.log('   shared as:', shared.share)
const order = [...shared.md.matchAll(/^## (Filosofia \d+ - \w+)/gm)].map((m) => m[1])
console.log('   order:', order.join(' | '))
assert(shared.share === 'Filosofia — 3 recordings', 'title wrong: ' + shared.share)
assert(order.join() === 'Filosofia 01 - Kant,Filosofia 02 - Fichte,Filosofia 03 - Hegel', 'not in course order')
assert(!/Storia/.test(shared.md) && /## Contents/.test(shared.md) && /Testo della lezione Kant/.test(shared.md), 'export content wrong')

// 2. Save goes through the app, not a dead download link
await page.tap('#sel-dl')
assert(calls.some((c) => c === 'save:Filosofia — 3 recordings'), 'save not routed to the app')
console.log('2. saved:', (await page.locator('#alerts .banner').last().innerText()).replace(/\s+/g, ' ').slice(0, 60))

// 3. Mixed selection, then Done clears it
await page.locator('#saved-subjects [data-subject=""]').tap()
await page.tap('#sel-all')   // adds the other three: all six
assert((await page.textContent('#saved-bar-n')) === '6 selected', 'All should select every shown recording')
await page.tap('#sel-share')
const mixed = JSON.parse(calls.filter((c) => c.startsWith('{"share"')).pop())
console.log('3. mixed:', mixed.share)
assert(mixed.share === '6 recordings' && mixed.md.indexOf('Filosofia 01') < mixed.md.indexOf('Storia 01') && /Not named yet/.test(mixed.md), 'mixed export wrong')
await page.tap('#saved-select')
assert(await page.locator('#saved-bar').isHidden(), 'Done did not leave selection mode')

// 4. Editing a named recording keeps its subject and number
await page.evaluate(() => { openSaved(savedRows.find((r) => r.id === 'f2')); session.segments[0].text = 'Testo corretto.'; saveSession() })
await page.waitForTimeout(200)
const f2 = await page.evaluate(async () => (await STORE.all()).find((r) => r.id === 'f2'))
console.log('4. after edit:', f2.subject, f2.number, f2.segments[0].text)
assert(f2.subject === 'Filosofia' && f2.number === 2, 'edit lost the subject')

// 5. Google Drive file: linked, written at once, rewritten after changes
await page.tap('#tab-set')
await page.tap('#doc-link')
await page.waitForTimeout(300)
const docMd = JSON.parse(calls.filter((c) => c.startsWith('{"doc"')).pop()).doc
console.log('5. drive file:', docMd.split('\n')[0], '|', (await page.textContent('#doc-status')).slice(0, 60))
assert(/All my transcripts/.test(docMd) && (docMd.match(/^## /gm) || []).length >= 7 && /Testo corretto/.test(docMd), 'drive file content wrong')
const before = calls.filter((c) => c.startsWith('{"doc"')).length
await page.evaluate(() => { deleteSaved('u1'); writeDoc() })   // the timer would do this after 15 s
const after = JSON.parse(calls.filter((c) => c.startsWith('{"doc"')).pop()).doc
assert(calls.filter((c) => c.startsWith('{"doc"')).length === before + 1 && !/Registrazione 5/.test(after), 'deletion not reflected')
assert(await page.evaluate(() => typeof docTimer === 'number'), 'no rewrite scheduled after a change')

console.log(errs.length ? '\nERRORS:\n  ✗ ' + errs.join('\n  ✗ ') : '\nALL PASSED')
await b.close()
process.exit(errs.length ? 1 : 0)
