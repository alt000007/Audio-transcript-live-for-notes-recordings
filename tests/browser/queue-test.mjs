// The queue list with a fake Android side: finished files leave it, the
// screen is not pulled around, unchanged reports leave the page alone, the
// recorder-folder check explains itself, and recordings made in Scribe are
// handed over for naming. Run from the repository root after building.
import { chromium } from 'playwright'
import { readFileSync } from 'node:fs'

const html = readFileSync(new URL('../../android/app/src/main/assets/index.html', import.meta.url), 'utf8')
const b = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {})
const ctx = await b.newContext({ viewport: { width: 393, height: 830 }, isMobile: true, hasTouch: true })
const errs = []
const calls = []
await ctx.exposeFunction('__log', (c) => calls.push(c))
await ctx.addInitScript(() => {
  const old = Date.now() - 3 * 86400000
  const job = (i, status, extra = {}) => ({ id: 'j' + i, name: `1${i}-11-2026 09.27.m4a`, status, createdAt: old, note: '', position: 0,
    chunksDone: status === 'done' ? 3 : 0, chunksTotal: 3, prepared: true, durationMs: 1500000, processingMs: 500000,
    imported: status === 'done', naming: '', title: '', ...extra })
  const S = { jobs: [] }
  // 22 finished (already in Your recordings), 2 still going, plus a long line behind them.
  for (let i = 0; i < 22; i++) S.jobs.push(job(i, 'done'))
  S.jobs.push(job(30, 'processing'), job(31, 'waiting', { position: 1 }))
  window.__fake = S
  const snap = () => JSON.stringify({ jobs: S.jobs, hiddenWaiting: S.hidden || 0, organise: { name: true }, settings: {} })
  window.ScribeNative = {
    isNative: () => true, isRecording: () => false, startRecording() {}, stopRecording() {},
    getKey: () => 'gsk_x', setKey: () => true, diagnostics: () => '{"events":[]}', isBatteryUnrestricted: () => true,
    queueSnapshot: snap, namedJobs: () => '[]', markImported: () => {},
    knownIds: () => JSON.stringify(S.jobs.map((j) => j.id)),
    jobSegments: (id) => JSON.stringify([{ s: 0, e: 1, t: 'Testo ' + id }]),
    linkedDocument: () => '{"linked":false}',
    adoptTranscript: (id, title, startedAt, dur, segs) => { window.__log('adopt:' + id + ':' + JSON.parse(segs).length); return true },
    probeRecorder: () => JSON.stringify({ allFilesAccess: false, folders: [
      { path: 'Recordings', exists: true, readable: false, audio: -1, inLibrary: 1, private: false },
      { path: 'Android/data/com.android.soundrecorder/files', exists: true, readable: false, audio: -1, inLibrary: 0, private: true },
    ] }),
  }
  window.__push = () => window.__scribeQueue(JSON.parse(snap()))
})
const page = await ctx.newPage()
page.on('pageerror', (e) => errs.push('pageerror: ' + e.message))
page.on('console', (m) => { if (m.type() === 'error' && !/favicon/.test(m.text())) errs.push('console: ' + m.text()) })
await page.route('https://appassets.androidplatform.net/**', (r) => r.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body: html }))
await page.goto('https://appassets.androidplatform.net/assets/index.html', { waitUntil: 'domcontentloaded' })
const assert = (c, m) => { if (!c) errs.push('ASSERT: ' + m) }

// Two transcripts in the library that never went through naming: one recorded
// in Scribe, one from an old import.
await page.evaluate(async () => {
  await STORE.put({ id: 'live1', title: 'Recording — 1/12/26', startedAt: Date.now() - 86400000, durationMs: 60000, segments: [{ startMs: 0, text: 'Oggi Kant.' }], notes: null })
  await STORE.put({ id: 'j0', title: '10-11-2026 09.27', startedAt: Date.now() - 86400000, durationMs: 60000, segments: [{ startMs: 0, text: 'x' }], notes: null, subject: 'Storia', number: 1 })
})
await page.reload({ waitUntil: 'domcontentloaded' })
await page.waitForTimeout(700)

// 1. Finished files are not listed in the queue
await page.tap('#tab-notes')
const rows = await page.locator('#queue .job').count()
console.log('1. queue rows:', rows, '|', await page.textContent('#queue-sum'))
assert(rows === 2, `queue should list only the 2 unfinished files, listed ${rows}`)

// 2. A long line moving forward does not drag the screen to Notes
await page.tap('#tab-set')
await page.evaluate(() => { window.__fake.jobs.push({ ...window.__fake.jobs[23], id: 'j40', status: 'waiting', position: 2 }); window.__push() })
await page.waitForTimeout(200)
assert(!(await page.locator('#p-set').isHidden()), 'an older queued file coming into view switched tabs')
console.log('2. still on Settings after the queue moved: ok')

// 3. Unchanged reports do not rebuild the list
await page.tap('#tab-notes')
await page.evaluate(() => { window.__marker = document.querySelector('#queue .job'); for (let i = 0; i < 20; i++) window.__push() })
const same = await page.evaluate(() => document.querySelector('#queue .job') === window.__marker)
console.log('3. list left alone on 20 identical reports:', same)
assert(same, 'list rebuilt on identical reports')

// 4. Recordings never named are handed to the app; ones it already has are not sent again here
const adopted = calls.filter((c) => c.startsWith('adopt:'))
console.log('4. handed over for naming:', adopted)
assert(adopted.includes('adopt:live1:1') && !adopted.some((c) => c.startsWith('adopt:j0')), 'adoption wrong')
// A fresh recording made in Scribe is handed over when saved
await page.evaluate(() => {
  const s = { id: 'live2', title: 'Recording 2', startedAt: Date.now(), durationMs: 5000, engine: 'native', notes: null,
    segments: [{ index: 0, startMs: 0, endMs: 4000, text: 'Hegel e la dialettica.', status: 'done' }] }
  saveSession(s)
})
assert(calls.includes('adopt:live2:1'), 'a recording made in Scribe was not handed over for naming')

// 5. The recorder-folder check explains the answer
await page.tap('#tab-set')
await page.tap('#org-probe')
const probe = (await page.textContent('#org-probe-out')).replace(/\s+/g, ' ')
console.log('5.', probe.slice(0, 160))
assert(/Recordings/.test(probe) && /private/.test(probe), 'probe answer missing detail')

console.log(errs.length ? '\nERRORS:\n  ✗ ' + errs.join('\n  ✗ ') : '\nALL PASSED')
await b.close()
process.exit(errs.length ? 1 : 0)
