import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'

const source = fs.readFileSync(new URL('../src/stage.js', import.meta.url), 'utf8')
const stream = source.slice(source.indexOf('function nativeStreamMayRun()'),
  source.indexOf('/**\n * A reusable Motion3'))
const lifecycle = source.slice(source.indexOf('function syncStageVisibility()'),
  source.indexOf('function face(target'))
let clock = 0
let nextTimer = 1
const timers = new Map()
const posts = []
const encodes = []
const notices = []
const bridge = { postMessage: bytes => posts.push(bytes) }
const document = { hidden: false, addEventListener: (_, listener) => { document.changed = listener } }
const ticker = { lastTime: 1, maxFPS: 36 }
const ctx = vm.createContext({
  window: { LuluNativeFrames: bridge }, document, app: { ticker },
  performance: { now: () => clock },
  setTimeout: (run, delay) => { const id = nextTimer++; timers.set(id, { run, delay }); return id },
  clearTimeout: id => timers.delete(id),
  drawNativeCapture: () => ({ toBlob: callback => encodes.push(callback) }),
  notify: event => notices.push(event),
})
vm.runInContext(`
let paused = false, nativeStageVisible = true, nativeStreamEnabled = false;
let nativeStreamFrame = null, nativeStreamTimer = null, nativeStreamGeneration = 0;
let nativeStreamLastFrameAt = 0, nativeStreamLastPostAt = 0, nativeStreamLastTickerTime = -1;
let nativeStreamAckMeanMs = 45, nativeStreamMaxEdge = 1024, nativeStreamWarned = false;
const framePerf = { copyCostMs: 0, captures: 0, encodeCostMs: 0, ackCostMs: 0 };
function setPaused(value) { paused = value; }
${stream}
${lifecycle}
`, ctx)
const runTimer = () => {
  assert.equal(timers.size, 1)
  const [id, timer] = timers.entries().next().value
  timers.delete(id)
  clock += timer.delay
  timer.run()
  return timer.delay
}
const blob = { arrayBuffer: async () => 'jpeg' }
ctx.setNativeStreaming(true)
runTimer()
await encodes.shift()(blob)
assert.deepEqual(posts, ['jpeg'])
bridge.onmessage({ data: 'next:900' })
runTimer()
assert.equal([...timers.values()][0].delay, 22, 'visible frames still wait for the real next Pixi tick')
document.hidden = true
document.changed()
assert.equal(timers.size, 0, 'hiding cancels the scheduled duplicate-ticker retry')
document.hidden = false
ticker.lastTime++
document.changed()
runTimer()
assert.equal(encodes.length, 1)
let finishRead
const pending = encodes.shift()({ arrayBuffer: () => new Promise(resolve => { finishRead = resolve }) })
ctx.setNativeStageVisible(false)
ctx.setNativeStageVisible(true)
assert.equal(timers.size, 0, 'one in-flight read keeps ownership during rapid visibility changes')
finishRead('obsolete')
await pending
assert.deepEqual(posts, ['jpeg'], 'old foreground image is never posted after a quick resume')
ticker.lastTime++
runTimer()
await encodes.shift()(blob)
assert.deepEqual(posts, ['jpeg', 'jpeg'])
ctx.setNativeStageVisible(false)
document.changed() // document visibility alone cannot reopen a hidden Android stage
bridge.onmessage({ data: 'next:900' })
assert.equal(timers.size, 0, 'a late ACK while hidden drains but never schedules another frame')
ctx.setNativeStageVisible(true)
ticker.lastTime++
runTimer()
await encodes.shift()(blob)
assert.deepEqual(posts, ['jpeg', 'jpeg', 'jpeg'])
assert.equal(notices.filter(n => n === 'restore-call-playback').length, 3)
console.log('Native binary frames stop while hidden, reject stale encoding, drain ACKs and resume')
