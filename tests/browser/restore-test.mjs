// Restoring transcripts from a Scribe export, with a fake Android side.
// Uses a made-up export in the earlier layout (one paragraph per recording,
// no hidden details); set EXPORT_FILE to try a real one as well.
// Run from the repository root after `node standalone/build.mjs`.
import { chromium } from 'playwright'
import { readFileSync, writeFileSync, mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const html = readFileSync(new URL('../../android/app/src/main/assets/index.html', import.meta.url), 'utf8')
const dir = mkdtempSync(join(tmpdir(), 'scribe-restore-'))
const oldExport = join(dir, 'Scribe transcripts.md')
writeFileSync(oldExport, `# Scribe — All my transcripts

_Transcripts of recorded lessons, from Scribe, 05/12/2026, 23:02:20._

## Contents

**Not named yet**

- 12-11-2026 09.27 (15 Nov 2026, 26:25)
- Lat 6 (17 Oct 2026, 1:47:40)

---

## 12-11-2026 09.27

*15/11/2026, 10:01:02 · 26:25*

---

### Full transcript

${"Oggi parliamo di Marx. La religione è l'oppio dei popoli. Feuerbach aveva già parlato di alienazione! E poi la critica dell'economia politica? ".repeat(8).trim()}

---

## Lat 6

*17/10/2026, 18:20:00 · 1:47:40*

---

### Full transcript

Cicerone scrive le Catilinarie. Quo usque tandem abutere, Catilina, patientia nostra.

---

## Storia 03 - La rivoluzione francese

*01/10/2026, 09:00:00 · 50:00*

### Summary

La presa della Bastiglia.

### Le cause

*0:00*

- Crisi finanziaria

---

### Full transcript

La Francia era in crisi.
`)

const b = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {})
const ctx = await b.newContext({ viewport: { width: 393, height: 830 }, isMobile: true, hasTouch: true })
const errs = []
const adopted = []
await ctx.exposeFunction('__adopt', (a) => adopted.push(a))
await ctx.addInitScript(() => {
  const known = []
  window.ScribeNative = {
    isNative: () => true, isRecording: () => false, startRecording() {}, stopRecording() {},
    getKey: () => 'gsk_x', setKey: () => true, diagnostics: () => '{"events":[]}', isBatteryUnrestricted: () => true,
    queueSnapshot: () => JSON.stringify({ jobs: [], organise: { name: true } }), namedJobs: () => '[]',
    linkedDocument: () => '{"linked":false}',
    knownIds: () => JSON.stringify(known),
    adoptTranscript: (id, title, startedAt, dur, segs, meta) => { known.push(id); window.__adopt({ id, title, startedAt, dur, n: JSON.parse(segs).length, meta: JSON.parse(meta) }); return true },
  }
})
const page = await ctx.newPage()
page.on('pageerror', (e) => errs.push('pageerror: ' + e.message))
page.on('console', (m) => { if (m.type() === 'error' && !/favicon/.test(m.text())) errs.push('console: ' + m.text()) })
await page.route('https://appassets.androidplatform.net/**', (r) => r.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html }))
await page.goto('https://appassets.androidplatform.net/assets/index.html', { waitUntil: 'domcontentloaded' })
await page.waitForTimeout(400)
const assert = (c, m) => { if (!c) errs.push('ASSERT: ' + m) }

// 1. Restore the earlier layout
await page.tap('#tab-set')
await page.setInputFiles('#restore-file', oldExport)
await page.waitForFunction(() => /restored/.test(document.getElementById('alerts').innerText), null, { timeout: 5000 })
const rows = await page.evaluate(async () => (await STORE.all()).map((r) => ({ title: r.title, file: r.sourceName, at: new Date(r.startedAt).toISOString(), dur: r.durationMs, n: r.segments.length, first: r.segments[0], last: r.segments[r.segments.length - 1].startMs, subject: r.subject, number: r.number, theme: r.theme, notes: r.notes })))
const marx = rows.find((r) => r.title === '12-11-2026 09.27')
console.log('1. restored:', rows.map((r) => r.title).join(' | '))
console.log('   12-11-2026 09.27 →', marx.n, 'lines, file', JSON.stringify(marx.file), 'recorded', marx.at, 'last line at', marx.last, 'ms')
assert(rows.length === 3, 'expected 3 restored')
assert(marx.file === '12-11-2026 09.27' && marx.dur === 1585000 && marx.n >= 3 && marx.last > 0 && marx.last < marx.dur, 'paragraph not split with spread times')
assert(new Date(marx.at).getUTCDate() === 15 || new Date(marx.at).getDate() === 15, 'day-first date misread')
const storia = rows.find((r) => r.title.startsWith('Storia'))
assert(storia.subject === 'Storia' && storia.number === 3 && storia.theme === 'La rivoluzione francese' && storia.file === '', 'named title not understood')
assert(storia.notes && storia.notes.summary === 'La presa della Bastiglia.' && storia.notes.topics[0].bullets[0] === 'Crisi finanziaria', 'notes not restored')
const a = adopted.find((x) => x.title === '12-11-2026 09.27')
console.log('   handed to the app:', adopted.length, '| meta', JSON.stringify(a.meta))
assert(adopted.length === 3 && a.meta.file === '12-11-2026 09.27' && adopted.find((x) => x.title.startsWith('Storia')).meta.subject === 'Storia', 'not handed to the app with file names')

// 2. The same file again adds nothing
await page.setInputFiles('#restore-file', oldExport)
await page.waitForTimeout(400)
const msg = (await page.locator('#alerts .banner').last().innerText()).replace(/\s+/g, ' ')
console.log('2. again:', msg.slice(0, 70))
assert(/0 transcripts restored, 3 already here/.test(msg), 'second restore not recognised')

// 3. Today's export round-trips: hidden details, timestamps, subject
const round = await page.evaluate(() => {
  const r = savedRows.find((x) => x.title === '12-11-2026 09.27')
  Object.assign(r, { subject: 'Filosofia', number: 7, theme: 'Marx e la religione', title: 'Filosofia 07 - Marx e la religione', sourceName: '12-11-2026 09.27.m4a' })
  const { md } = exportMarkdown(savedRows, true)
  const back = parseScribeExport(md)
  return { md: md.slice(0, 2000), back: back.map((x) => ({ id: x.id, title: x.title, file: x.sourceName, subject: x.subject, number: x.number, starts: x.segments.map((s) => s.startMs) })) }
})
const f = round.back.find((x) => x.subject === 'Filosofia')
console.log('3. round trip:', JSON.stringify(f).slice(0, 160))
assert(round.back.length === 3 && f.file === '12-11-2026 09.27.m4a' && f.number === 7 && f.starts.length >= 3 && f.starts.every((t, i, arr) => i === 0 || t >= arr[i - 1]), 'round trip lost details')
assert(/\[\d+:\d\d\] /.test(round.md) && /<!-- scribe /.test(round.md), 'export lacks timestamps or details')

// 4. The file the app writes itself (Export, automatic export, the Drive
// file) reads back: order, sessions, summaries and key points. This is the
// app's Exporter.markdown output, as produced by tests/queue-sim.
const appExport = `# Scribe — All transcriptions

_3 transcriptions, oldest first. Exported 12/12/2025 00:40._

## Contents

1. Filosofia 01 Kant — 06/12/2025 05:46 — 40:00 — Filosofia -- sessione 1
2. Storia 01 La rivoluzione — 07/12/2025 05:46 — 1:35
3. Storia 02 Napoleone & l'Europa — 08/12/2025 05:46 — 1:02:05

---

## Filosofia 01 Kant

<!-- scribe {"id":"id-a","file":"Scribe 10-12-2025 09.00.aac","startedAt":1765000000000,"durationMs":2400000,"subject":"Filosofia","number":1,"theme":"Kant","session":"Filosofia \\u002d\\u002d sessione 1","n":1} -->

*Recording 1 of 3 · 06/12/2025 05:46 · 40:00 · Session: Filosofia -- sessione 1 · Scribe 10-12-2025 09.00.aac*

### Summary

Introduzione a Kant.

### Key points

- Giudizi analitici
- Sintetici a priori

### Critica

*0:00*

- La ragione pura

### Transcript

[0:00] Oggi parliamo di Kant.
[1:05] La critica della ragione pura.

---

## Storia 01 La rivoluzione

<!-- scribe {"id":"id-b","file":"11-12-2025 11.00.m4a","startedAt":1765086400000,"durationMs":95000,"subject":"Storia","number":1,"theme":"La rivoluzione","session":"","n":2} -->

*Recording 2 of 3 · 07/12/2025 05:46 · 1:35 · 11-12-2025 11.00.m4a*

### Transcript

[0:00] La presa della Bastiglia.

---

## Storia 02 Napoleone & l'Europa

<!-- scribe {"id":"id-c","file":"12-12-2025 10.00.m4a","startedAt":1765172800000,"durationMs":3725000,"subject":"Storia","number":2,"theme":"Napoleone","session":"","n":3} -->

*Recording 3 of 3 · 08/12/2025 05:46 · 1:02:05 · 12-12-2025 10.00.m4a*

### Transcript

[0:00] Napoleone nasce in Corsica.
[1:05] Le campagne d'Italia.
`
const fromApp = await page.evaluate((t) => parseScribeExport(t).map((r) => ({ id: r.id, title: r.title, session: r.session, subject: r.subject,
  number: r.number, file: r.sourceName, dur: r.durationMs, at: r.startedAt, n: r.segments.length, notes: r.notes })), appExport)
console.log('4. the app\'s own export:', fromApp.map((r) => `${r.title} [${r.session || '-'}] ${r.n} lines`).join(' | '))
assert(fromApp.map((r) => r.id).join() === 'id-a,id-b,id-c', 'app export: not every recording read back, in order')
const kant = fromApp[0]
assert(kant.session === 'Filosofia -- sessione 1' && kant.subject === 'Filosofia' && kant.number === 1 && kant.file === 'Scribe 10-12-2025 09.00.aac', 'app export: details lost')
assert(kant.dur === 2400000 && kant.at === 1765000000000 && kant.n === 2, 'app export: length, date or transcript lost')
assert(kant.notes && kant.notes.summary === 'Introduzione a Kant.' && kant.notes.keyPoints.join('|') === 'Giudizi analitici|Sintetici a priori' &&
  kant.notes.topics.length === 1 && kant.notes.topics[0].heading === 'Critica', 'app export: summary, key points or sections lost')
assert(fromApp[2].title === "Storia 02 Napoleone & l'Europa" && fromApp[2].dur === 3725000, 'app export: third recording wrong')

// 5. Optionally, a real export
if (process.env.EXPORT_FILE) {
  const n = await page.evaluate((t) => parseScribeExport(t).map((r) => ({ t: r.title, n: r.segments.length, d: r.durationMs, at: r.startedAt, f: r.sourceName })), readFileSync(process.env.EXPORT_FILE, 'utf8'))
  console.log(`5. real export: ${n.length} recordings; ${n.filter((r) => r.n > 0 && r.d > 0).length} with text and length; e.g.`, JSON.stringify(n.slice(0, 2)))
  const titles = readFileSync(process.env.EXPORT_FILE, 'utf8').split('\n').filter((l) => /^## /.test(l) && !/^## Contents/.test(l)).length
  assert(n.length === titles, `real export: read ${n.length} of ${titles}`)
}

console.log(errs.length ? '\nERRORS:\n  ✗ ' + errs.join('\n  ✗ ') : '\nALL PASSED')
await b.close()
process.exit(errs.length ? 1 : 0)
