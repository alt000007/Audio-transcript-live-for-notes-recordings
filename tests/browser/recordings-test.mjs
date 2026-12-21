// Recordings made in the app, the Recordings list, Export and the automatic
// export, with a fake Android side that behaves like the real one: the app
// owns the recording, the queue and the copy of every transcript; the page
// shows them. Run from the repository root after `node standalone/build.mjs`.
import { chromium } from 'playwright'
import { readFileSync } from 'node:fs'

const html = readFileSync(new URL('../../android/app/src/main/assets/index.html', import.meta.url), 'utf8')
const b = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {})
const errs = []
const assert = (c, m) => { if (!c) errs.push('ASSERT: ' + m) }

/** The fake app. Everything it is asked to do is logged in window.__calls. */
function fakeApp() {
  const day = 86400000
  const S = window.__S = {
    jobs: [], recording: null, recovered: [], namesVersion: 1,
    library: [], notes: {}, segs: {}, export: { auto: false, hasFolder: false, folder: '', formats: ['md', 'txt'], perSession: true, lastAt: 0, lastCount: 0, lastFiles: '', error: null, sessions: [] },
    settings: { analyse: true, notifyReady: true, livePreview: false },
  }
  window.__calls = []
  const log = (...a) => window.__calls.push(a)
  const snap = () => JSON.stringify({
    jobs: S.jobs, hiddenWaiting: 0, organise: { name: false, namesVersion: S.namesVersion }, settings: S.settings,
    recording: S.recording, recovered: S.recovered, export: S.export, analysis: { on: true, blocked: null, pending: 0, failed: 0 },
    phoneCopy: { on: true, supported: true, saved: 3, failed: 0 },
  })
  window.__push = () => window.__scribeQueue && window.__scribeQueue(JSON.parse(snap()))
  // Two transcriptions the app has, one of which this page's storage has lost.
  const t0 = Date.now() - 3 * day
  S.library = [
    { id: 'k1', title: 'Filosofia 01 - Kant', file: '01-12-2026 09.00.m4a', subject: 'Filosofia', number: 1, theme: 'Kant', recordedAt: t0, durationMs: 3000000, session: '', origin: '', recovered: false, naming: 'done', analysis: 'done', analysisError: '', notesAt: 5, userTitle: '' },
    { id: 'lost1', title: 'Storia 01 - Napoleone', file: '02-12-2026 09.00.m4a', subject: 'Storia', number: 1, theme: 'Napoleone', recordedAt: t0 + day, durationMs: 2400000, session: 'Esame', origin: '', recovered: false, naming: 'done', analysis: 'done', analysisError: '', notesAt: 7, userTitle: '' },
  ]
  S.segs = { k1: [{ s: 0, e: 5000, t: 'Oggi Kant.' }], lost1: [{ s: 0, e: 5000, t: 'Napoleone nasce in Corsica.' }, { s: 60000, e: 65000, t: 'Le campagne.' }] }
  S.notes = { lost1: { summary: 'La vita di Napoleone.', keyPoints: ['Nasce in Corsica', 'Campagna d\u2019Italia'], topics: [], corrections: [], source: 'analysis' } }
  window.ScribeNative = {
    isNative: () => true, isRecording: () => Boolean(S.recording), getKey: () => 'gsk_x', setKey: () => true,
    diagnostics: () => '{"events":[]}', isBatteryUnrestricted: () => true, linkedDocument: () => '{"linked":false}',
    queueSnapshot: snap, namedJobs: () => '[]', markImported: (id) => { log('markImported', id); const j = S.jobs.find((x) => x.id === id); if (j) j.imported = true },
    knownIds: () => JSON.stringify([...S.library.map((x) => x.id), ...S.jobs.map((x) => x.id)]),
    adoptTranscript: (id) => { log('adopt', id); return true },
    jobSegments: (id) => JSON.stringify(S.segs[id] || []),
    libraryInfo: () => JSON.stringify(S.library),
    jobNotes: (id) => JSON.stringify(S.notes[id] || null),
    updateTranscript: (id, json) => { log('updateTranscript', id, json); return true },
    recordingJobId: () => S.recording || '',
    startRecording: () => log('startRecording'),
    startRecordingWith: (title, session) => {
      log('startRecordingWith', title, session)
      S.recording = 'rec1'
      S.jobs.push({ id: 'rec1', name: (title || 'Scribe 18-12-2026 10.00') + '.aac', title, status: 'recording', createdAt: Date.now(), recordedAt: Date.now(),
        note: 'Recording\u2026', position: 0, chunksDone: 0, chunksTotal: 0, prepared: false, durationMs: 0, processingMs: 0, imported: false, naming: '', origin: 'recording', session })
      setTimeout(() => { window.__scribeState(true); window.__push() }, 10)
    },
    stopRecording: () => {
      log('stopRecording')
      const j = S.jobs.find((x) => x.id === 'rec1')
      Object.assign(j, { status: 'waiting', durationMs: 65000, position: 1, note: '' })
      S.recording = null
      setTimeout(() => { window.__scribeState(false); window.__push() }, 10)
    },
    retryJob: (id) => { log('retryJob', id); const j = S.jobs.find((x) => x.id === id); Object.assign(j, { status: 'waiting', error: null, retryAt: 0 }); window.__push() },
    cancelJob: (id) => log('cancelJob', id),
    removeJob: (id) => log('removeJob', id),
    renameRecording: (id, t) => { log('renameRecording', id, t); const x = S.library.find((y) => y.id === id); if (x) { x.title = t; x.userTitle = t } S.namesVersion++; return true },
    setSession: (ids, name) => { log('setSession', ids, name); for (const id of JSON.parse(ids)) { const x = S.library.find((y) => y.id === id); if (x) x.session = name } S.namesVersion++; return 1 },
    analyseAll: () => { log('analyseAll'); return 2 },
    setQueueSettings: (json) => log('setQueueSettings', json),
    exportFile: (json) => {
      log('exportFile', json)
      const o = JSON.parse(json)
      return JSON.stringify({ ok: true, count: 2, name: 'Scribe - All transcriptions.' + o.format, where: 'Download/Scribe/Scribe - All transcriptions.' + o.format, text: o.action === 'text' ? '# Scribe' : undefined })
    },
    exportStatus: () => JSON.stringify(S.export),
    setExportSettings: (json) => { log('setExportSettings', json); Object.assign(S.export, JSON.parse(json)) },
    chooseExportFolder: () => { log('chooseExportFolder'); Object.assign(S.export, { hasFolder: true, folder: 'Drive/Scribe', auto: true }); setTimeout(() => window.__scribeExportFolder('Drive/Scribe'), 10) },
    exportNow: () => { log('exportNow'); Object.assign(S.export, { lastAt: Date.now(), lastCount: 3, lastFiles: 'Scribe - All transcriptions.md' }); return 3 },
    shareLatestExport: () => { log('shareLatestExport'); return JSON.stringify({ ok: true, count: 3 }) },
    probeRecorder: () => '{"folders":[]}',
  }
}

async function open({ breakOrganise = false } = {}) {
  const ctx = await b.newContext({ viewport: { width: 393, height: 830 }, isMobile: true, hasTouch: true })
  await ctx.addInitScript(fakeApp)
  const page = await ctx.newPage()
  page.on('pageerror', (e) => errs.push('pageerror: ' + e.message))
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon/.test(m.text())) errs.push('console: ' + m.text()) })
  const body = breakOrganise ? html.replace('id="org-card"', 'id="org-card-gone"') : html
  await page.route('https://appassets.androidplatform.net/**', (r) => r.fulfill({ status: 200, contentType: 'text/html; charset=utf-8', body }))
  await page.goto('https://appassets.androidplatform.net/assets/index.html', { waitUntil: 'domcontentloaded' })
  return { ctx, page }
}

const { ctx, page } = await open()
// The page's own copy has only one of the app's two transcriptions.
await page.evaluate(async () => {
  await STORE.put({ id: 'k1', title: 'Filosofia 01 - Kant', startedAt: Date.now() - 3 * 86400000, durationMs: 3000000, segments: [{ startMs: 0, text: 'Oggi Kant.' }], notes: null, subject: 'Filosofia', number: 1 })
  // The first load already brought it back; lose it again, as an old version could.
  await STORE.del('lost1')
})
await page.reload({ waitUntil: 'domcontentloaded' })
await page.waitForTimeout(600)
const calls = () => page.evaluate(() => window.__calls)
const rowTitles = () => page.locator('#saved .t').allTextContents()

// 1. A transcription the page had lost comes back from the app's copy, with its summary.
await page.tap('#tab-notes')
let titles = await rowTitles()
console.log('1. Recordings:', titles)
assert(titles.includes('Storia 01 - Napoleone') && titles.includes('Filosofia 01 - Kant'), 'lost transcription not brought back')
assert(/back in Recordings/.test(await page.textContent('#alerts')), 'no word that it was brought back')
await page.locator('#saved [data-open]', { hasText: 'Napoleone' }).tap()
const notes = await page.textContent('#notes-out')
assert(/La vita di Napoleone/.test(notes) && /Nasce in Corsica/.test(notes), 'summary and key points from the app not shown: ' + notes.slice(0, 120))
assert(await page.locator('#saved .pill', { hasText: 'Esame' }).count() === 1, 'session not shown on its row')

// 2. Record → stop → it is in the list straight away, then transcribed by itself, then opens.
await page.tap('#tab-rec')
await page.fill('#title', 'Lezione di prova')
await page.fill('#sessionname', 'Filosofia esame')
await page.tap('#record')
await page.waitForTimeout(120)
let c = await calls()
assert(c.some((x) => x[0] === 'startRecordingWith' && x[1] === 'Lezione di prova' && x[2] === 'Filosofia esame'), 'recording not started with title and session: ' + JSON.stringify(c.slice(-3)))
await page.tap('#tab-notes')
const recRow = page.locator('#saved .sess', { hasText: 'Lezione di prova' })
assert(await recRow.locator('.pill', { hasText: 'Recording' }).count() === 1, 'recording not listed as recording')
console.log('2. while recording:', (await recRow.innerText()).replace(/\s+/g, ' '))
await page.waitForTimeout(1700)   // a real recording, not a mis-tap
await recRow.locator('[data-job="stop"]').tap()
await page.waitForTimeout(120)
assert((await calls()).some((x) => x[0] === 'stopRecording'), 'Stop in the list did not stop')
assert(await recRow.locator('.pill', { hasText: 'Waiting' }).count() === 1, 'stopped recording not waiting to be transcribed')
assert(!(await page.evaluate(() => savedRows.some((r) => r.title === 'Lezione di prova'))), 'the live preview was saved as if it were the transcript')
assert(/Recording saved.*Recordings\/Scribe/s.test(await page.textContent('#alerts')), 'not told the audio is also in Recordings/Scribe')
// The app transcribes it.
await page.evaluate(() => { const j = __S.jobs.find((x) => x.id === 'rec1'); Object.assign(j, { status: 'processing', chunksDone: 1, chunksTotal: 2, prepared: true }); __push() })
await page.waitForTimeout(80)
assert(await recRow.locator('.pill', { hasText: 'Transcribing 50%' }).count() === 1, 'progress not shown')
await page.evaluate(() => {
  const j = __S.jobs.find((x) => x.id === 'rec1'); Object.assign(j, { status: 'done', chunksDone: 2 })
  __S.segs.rec1 = [{ s: 0, e: 4000, t: 'Prima frase della lezione.' }, { s: 30000, e: 34000, t: 'Seconda frase.' }]
  __push()
})
await page.waitForTimeout(300)
const saved = await page.evaluate(() => savedRows.filter((r) => r.id === 'rec1').map((r) => ({ title: r.title, n: r.segments.length, session: r.session })))
console.log('   done:', JSON.stringify(saved))
assert(saved.length === 1 && saved[0].n === 2 && saved[0].session === 'Filosofia esame', 'finished recording not in the list once, with its session')
await page.locator('#saved [data-open]', { hasText: 'Lezione di prova' }).tap()
await page.tap('#v-tx')
const tx = await page.textContent('#tx-out')
assert(/Prima frase della lezione/.test(tx), 'tapping it does not open its transcript: ' + tx.slice(0, 200) + ' | ' + JSON.stringify(await page.evaluate(() => session && { id: session.id, preview: session.preview, segs: session.segments.length })))
assert((await page.textContent('#n-title')) === 'Lezione di prova', 'opened the wrong recording')

// 3. A recording cut off by the app being closed: said once, not every time.
await page.evaluate(() => { __S.recovered = [{ id: 'rv1', title: 'Scribe 17-12-2026 11.00', durationMs: 754000, kind: 'interrupted' }]; __push(); __push() })
await page.waitForTimeout(80)
const rec = await page.locator('#alerts .banner', { hasText: 'recovered' }).count()
console.log('3. recovered notices:', rec)
assert(rec === 1, `recovered recording announced ${rec} times`)
assert(/Scribe 17-12-2026 11\.00.*12:34/.test(await page.textContent('#alerts')), 'recovered notice lacks name and length')

// 4. A shared file goes through by itself; a failed one says why and retries.
await page.evaluate(() => {
  window.__scribeShareIncoming('05-12-2026 09.00.m4a', 1)
  __S.jobs.push({ id: 'sh1', name: '05-12-2026 09.00.m4a', title: '', status: 'failed', error: '1 of 3 parts failed: Groq could not read this audio', retryAt: Date.now() + 600000,
    createdAt: Date.now(), recordedAt: Date.now() - 86400000, chunksDone: 2, chunksTotal: 3, prepared: true, durationMs: 900000, processingMs: 0, imported: false, naming: '' })
  __push()
})
await page.waitForTimeout(80)
const failRow = page.locator('#saved .sess', { hasText: '05-12-2026 09.00' })
const failText = (await failRow.innerText()).replace(/\s+/g, ' ')
console.log('4. failed row:', failText)
assert(/Failed/.test(failText) && /could not read this audio/.test(failText) && /Trying again by itself/.test(failText), 'failure reason or automatic retry not shown')
await failRow.locator('[data-job="retry"]').tap()
assert((await calls()).some((x) => x[0] === 'retryJob' && x[1] === 'sh1'), 'Retry did not reach the app')
assert(await failRow.locator('.pill', { hasText: 'Waiting' }).count() === 1, 'retried file not back in line')

// 5. Export: visible, counts, every choice reaches the app.
await page.tap('#export-open')
assert(!(await page.locator('#export-card').isHidden()), 'Export card not shown')
const count = await page.textContent('#ex-count')
console.log('5. export:', count)
const done = await page.evaluate(() => savedRows.filter((r) => (r.segments || []).length).length)
assert(count.startsWith(`${done} transcriptions`), `count wrong: ${count} (list has ${done})`)
await page.tap('#ex-share')
await page.selectOption('#ex-scope', 'session')
await page.selectOption('#ex-session', 'Esame')
assert((await page.textContent('#ex-count')).startsWith('1 transcription'), 'session count wrong')
await page.tap('#ex-save')
await page.selectOption('#ex-scope', 'range')
await page.fill('#ex-from', '2000-01-01'); await page.fill('#ex-to', '2099-12-31')
await page.dispatchEvent('#ex-to', 'change')
await page.locator('input[name="ex-format"][value="docx"]').check()
assert(await page.locator('#ex-copy').isDisabled(), 'Copy offered for a Word file')
await page.tap('#ex-share')
await page.selectOption('#ex-scope', 'one')
await page.selectOption('#ex-one', 'lost1')
await page.locator('input[name="ex-format"][value="txt"]').check()
await page.tap('#ex-copy')
await page.waitForTimeout(80)
const ex = (await calls()).filter((x) => x[0] === 'exportFile').map((x) => JSON.parse(x[1]))
console.log('   sent:', ex.map((o) => `${o.scope}/${o.format}/${o.action}${o.session ? '/' + o.session : ''}${o.ids ? '/' + o.ids : ''}`).join('  '))
assert(ex.length === 4, 'not every export reached the app')
assert(ex[0].scope === 'all' && ex[0].format === 'md' && ex[0].action === 'share', 'export all wrong')
assert(ex[1].scope === 'session' && ex[1].session === 'Esame' && ex[1].action === 'save', 'export session wrong')
assert(ex[2] && ex[2].scope === 'range' && ex[2].from < ex[2].to && ex[2].format === 'docx', 'export range wrong')
assert(ex[3] && ex[3].scope === 'ids' && ex[3].ids[0] === 'lost1' && ex[3].format === 'txt' && ex[3].action === 'text', 'export one wrong')
assert(/Saved 2 transcriptions as/.test(await page.textContent('#alerts')), 'where it was saved not said')
// Selected recordings, from Select.
await page.tap('#ex-close')
await page.tap('#saved-select')
await page.locator('#saved [data-open]', { hasText: 'Kant' }).tap()
await page.tap('#sel-share')
await page.waitForTimeout(50)
const selEx = (await calls()).filter((x) => x[0] === 'exportFile').map((x) => JSON.parse(x[1])).pop()
assert(selEx.scope === 'ids' && selEx.ids.length === 1 && selEx.ids[0] === 'k1', 'selected export wrong: ' + JSON.stringify(selEx))
// A session for the selected, from the bar.
page.once('dialog', (d) => d.accept('Ripasso'))
await page.tap('#sel-session')
assert((await calls()).some((x) => x[0] === 'setSession' && x[1] === '["k1"]' && x[2] === 'Ripasso'), 'session from the bar not set')
await page.tap('#saved-select')

// 6. Rename from a recording's menu; the app keeps it.
await page.locator('#saved .sess', { hasText: 'Kant' }).locator('[data-more]').tap()
assert(!(await page.locator('#sheet').isHidden()), 'menu not shown')
page.once('dialog', (d) => d.accept('Kant — la critica'))
await page.locator('#sheet [data-act="rename"]').tap()
await page.waitForTimeout(50)
assert((await calls()).some((x) => x[0] === 'renameRecording' && x[1] === 'k1' && x[2] === 'Kant — la critica'), 'rename not sent to the app')
assert((await rowTitles()).includes('Kant — la critica'), 'rename not shown')
await page.evaluate(() => __push())
await page.waitForTimeout(80)
assert((await rowTitles()).includes('Kant — la critica'), 'rename undone by the next sync')

// 7. Automatic export: needs a folder, then keeps itself up to date.
await page.tap('#tab-set')
assert(!(await page.locator('#autoexport-card').isHidden()), 'automatic export card hidden')
await page.locator('#ax-on').click()   // with no folder yet, it asks for one first
await page.waitForTimeout(80)
assert((await calls()).some((x) => x[0] === 'chooseExportFolder'), 'turning it on did not ask for a folder')
assert(await page.locator('#ax-on').isChecked(), 'not on after the folder was chosen')
assert(/Drive\/Scribe/.test(await page.textContent('#ax-folder-v')), 'folder not shown')
await page.locator('#ax-docx').check()
const lastSet = JSON.parse((await calls()).filter((x) => x[0] === 'setExportSettings').pop()[1])
assert(lastSet.formats.join(',') === 'md,txt,docx' && lastSet.perSession === true, 'formats not sent: ' + JSON.stringify(lastSet))
await page.tap('#ax-now')
await page.evaluate(() => __push())
await page.waitForTimeout(50)
const axs = await page.textContent('#ax-status')
console.log('7. auto-export:', axs)
assert(/Up to date: 3 transcriptions/.test(axs), 'status not shown')
await page.tap('#ax-share')
assert((await calls()).some((x) => x[0] === 'shareLatestExport'), 'Share latest did nothing')

// 8. Analysis and notification settings reach the app.
await page.locator('#q-analyse').uncheck()
let qs = JSON.parse((await calls()).filter((x) => x[0] === 'setQueueSettings').pop()[1])
assert(qs.analyse === false && qs.notifyReady === true && qs.livePreview === false, 'settings wrong: ' + JSON.stringify(qs))
await page.locator('#q-phonecopy').uncheck()
qs = JSON.parse((await calls()).filter((x) => x[0] === 'setQueueSettings').pop()[1])
assert(qs.phoneCopy === false, 'the Recordings/Scribe switch did not reach the app')
assert(/3 saved so far/.test(await page.textContent('#q-phonecopy-v')), 'how many are saved is not shown')
await page.locator('#q-phonecopy').check()
await page.tap('#q-analyse-all')
assert((await calls()).some((x) => x[0] === 'analyseAll'), 'Summarise older recordings did nothing')
assert(/2 recordings<\/strong> will be summarised|2 recordings will be summarised/.test(await page.innerHTML('#alerts')), 'no word on how many')
await ctx.close()

// 9. One part failing at start-up no longer takes the list and Export with it.
const broken = await open({ breakOrganise: true })
const before = errs.length
await broken.page.waitForTimeout(600)
errs.splice(before)   // the broken part's own error is expected here
await broken.page.tap('#tab-notes')
const bt = await broken.page.locator('#saved .t').allTextContents()
const banner = await broken.page.textContent('#alerts')
console.log('9. with a broken part:', bt, '|', banner.replace(/\s+/g, ' ').slice(0, 90))
assert(/Part of the app did not start/.test(banner) && /organise/.test(banner), 'the failure was not reported')
assert(bt.includes('Storia 01 - Napoleone'), 'the list did not load')
await broken.page.tap('#export-open')
assert(!(await broken.page.locator('#export-card').isHidden()), 'Export does not work')
await broken.ctx.close()

console.log(errs.length ? '\nERRORS:\n  ✗ ' + errs.join('\n  ✗ ') : '\nALL PASSED')
await b.close()
process.exit(errs.length ? 1 : 0)
