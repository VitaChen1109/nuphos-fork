// #8815. Real backend, MongoDB, file storage and OpenAB with the repo's scripted agent, and a second
// computer run by the real `nuphos agent` host. Its screen program is the repo's stand-in (fake-mac-screen-host.mjs), which refuses as
// mac-screen-host.swift does while a file exists. This machine's own screen and its permissions are never used or changed.
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { existsSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { connect } from 'node:net'
import { join, resolve } from 'node:path'

import { inDatabase } from './agent-sign-in-scenarios.ts'
import { backendLog } from './backend-log.ts'
import { client } from './binding-access-scenarios.ts'
import { artifacts, freePorts, stopAll, until } from './processes.ts'
import { agentOnline, fixtureBundle, signedInAgent, startSecondComputer } from './second-computer.ts'
import { startStack } from './stack.ts'

// A stack that throws would otherwise exit and leave its backend, database and storage container running.
for (const event of ['uncaughtException', 'unhandledRejection'] as const)
  process.once(event, (error: unknown) => {
    console.error(error)
    void stopAll().finally(() => process.exit(1))
  })

type Json = Record<string, any>
const REFUSAL = 'Screen Recording is not allowed for Nuphos yet.'
const LABEL = 'Studio Mac'
const QUESTION = 'Sign in to the release calendar'
const file = (name: string, value: unknown) => writeFileSync(join(artifacts, name), JSON.stringify(value, null, 1), { mode: 0o600 })
const host = join(artifacts, 'screen-host')
const hostLog = join(artifacts, 'screen-host.log')
const refuse = join(artifacts, 'screen-host.off')
writeFileSync(
  host,
  [
    '#!/bin/sh',
    `if [ -e ${JSON.stringify(refuse)} ]; then echo 'mac-screen-host: ${REFUSAL}' >&2; exit 1; fi`,
    `exec node ${JSON.stringify(resolve(import.meta.dirname, 'fake-mac-screen-host.mjs'))} "$@"`,
    '',
  ].join('\n'),
  { mode: 0o755 },
)
const lines = () => (existsSync(hostLog) ? readFileSync(hostLog, 'utf8') : '')

/** Stops the stand-in that listened last, only while that pid is still ours. */
function killHost() {
  const pid = [...lines().matchAll(/^(\d+) listening$/gmu)].at(-1)?.[1]
  if (!pid) return 'never started'
  let command = ''
  try {
    command = execFileSync('ps', ['-o', 'command=', '-p', pid]).toString()
  } catch {
    return 'had exited'
  }
  if (!command.includes('fake-mac-screen-host.mjs')) return 'had exited'
  process.kill(Number(pid))
  return 'stopped'
}

// The local stack ends a silent computer's tunnel after 6 s, before the app gives up by itself (8 s), so card-frozen would show
// the backend's answer instead. Only that timer is longer here; it has to change before the stub loads the backend's config.
const preload = join(artifacts, 'patient-tunnel.ts')
const from = (path: string) => JSON.stringify(resolve(import.meta.dirname, path))
writeFileSync(
  preload,
  [
    `import { LOCAL_STACK_TIMERS } from ${from('../../apps/backend/src/config/local-stack-timers.ts')}`,
    'LOCAL_STACK_TIMERS.tunnelIdleTimeoutMs = 60_000',
    `await import(${from('cli-release-stub.ts')})`,
    '',
  ].join('\n'),
)
const stack = await startStack({ backendStub: { preload, env: {} } })
const { teamId } = stack
const call = client(stack.apiUrl, stack.token)
const api = async (method: string, path: string, body?: object) => {
  const reply = await call(method, path, body)
  if (reply.status >= 300) throw new Error(`${method} ${path} answered ${String(reply.status)} ${reply.text.slice(0, 300)}`)
  return reply.body as Json
}
await api('PATCH', '/auth/me', { name: 'Alex Rivera', username: 'alexr', avatarURL: '' })
await api('PATCH', `/teams/${teamId}`, { name: 'Northwind Labs' })
await api('PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
const me = await api('GET', '/auth/me')
const ownerId = String(me.user?.id ?? me.id ?? '')
if (!ownerId) throw new Error('The signed-in account has no id')

const signedIn = signedInAgent(ownerId)
const computer = await startSecondComputer(stack, LABEL, {
  runtimeDir: fixtureBundle(stack, 'studio'),
  env: { NUPHOS_E2E_MAC_SCREEN_HOST: host, NUPHOS_E2E_MAC_SCREEN_LOG: hostLog },
  prepare: signedIn.prepare,
})
await agentOnline(stack, stack.token, computer.deviceId)
let runtimeId = ''
await until('the computer to offer its agent and its screen', async () => {
  const { runtimes = [] } = await api('GET', `/teams/${teamId}/agent-runtimes`)
  const { devices = [] } = await api('GET', `/agent/devices?teamId=${teamId}`)
  runtimeId = runtimes.find((r: Json) => r.local?.deviceId === computer.deviceId && r.local.online && r.provider === 'claude-code')?.id ?? ''
  return runtimeId !== '' && devices.some((d: Json) => d.deviceId === computer.deviceId && d.desktopRuntimeId)
}, 120_000)

const id = randomUUID()
const ask = { label: 'Ask', category: 'computer', question: QUESTION, body: 'The calendar is open on this computer. Sign in there so I can add the 1.4 dates.' }
await api('POST', '/agent/chat', {
  id,
  teamId,
  agentRuntime: 'claude-code',
  runtimeId,
  messages: [{ id: randomUUID(), role: 'user', parts: [{ type: 'text', text: `Ask it E2E_CALL request_user_decision ${JSON.stringify(ask)} E2E_DELIVERY:i8815` }] }],
})
type Asked = { id: string; question: string; category: string; status: string; desktop?: { display: number; deviceId?: string; title?: string } }
const asked = () =>
  (JSON.parse(
    inDatabase(stack.mongoUri, `const row = await db.collection('agent_conversations').findOne({ sessionId: process.argv[2] })
      console.log(JSON.stringify(row?.inputRequests ?? []))`, id),
  ) as Asked[]).find((r) => r.question === QUESTION && r.status === 'open' && r.desktop)
let card: Asked | undefined
await until('the card to be open on the computer’s screen', async () => (card = asked()), 120_000)
await until('the turn to end', async () => JSON.stringify(await api('GET', `/agent/conversations/${id}?teamId=${teamId}`)).includes('ACK E2E_DELIVERY'), 120_000)
await Bun.sleep(4_000)
await api('PATCH', `/agent/conversations/${id}/title`, { teamId, title: 'Release calendar' })
// The scripted agent is driven by words in the message, so both sides' words are replaced for the pictures. The card is as the backend made it.
inDatabase(
  stack.mongoUri,
  `for (const [role, text] of [['user', 'Add the 1.4 release dates to the calendar.'], ['assistant', 'I need you to sign in first.']])
     await db.collection('agent_messages').updateMany({ sessionId: process.argv[2], role }, { $set: { parts: [{ type: 'text', text }], updatedAt: new Date() } })`,
  id,
)

/** What the backend itself answers a phone's connection to this card's screen. */
const upgrade = () =>
  new Promise<{ status: number; reason: string | null }>((done, fail) => {
    const device = card!.desktop!.deviceId
    const { hostname, port } = new URL(stack.apiUrl)
    const path = `/teams/${teamId}/runtime-desktop/${id}/${String(card!.desktop!.display)}?${device ? `device=${encodeURIComponent(device)}&` : ''}binary=1`
    const socket = connect(Number(port), hostname, () =>
      socket.write(`GET ${path} HTTP/1.1\r\nHost: ${hostname}:${port}\r\nAuthorization: Bearer ${stack.token}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: aTg4MTUtcGhvbmUtcHJvYg==\r\n\r\n`),
    )
    let text = ''
    socket.setTimeout(30_000, () => socket.destroy(new Error('no answer')))
    socket.on('error', fail)
    socket.on('data', (chunk) => {
      text += chunk.toString('latin1')
      const end = text.indexOf('\r\n\r\n')
      if (end < 0) return
      socket.destroy()
      const head = text.slice(0, end)
      const reason = /^x-nuphos-refusal: *(.+)$/imu.exec(head)?.[1]
      done({ status: Number(/^HTTP\/1\.1 (\d+)/u.exec(head)?.[1]), reason: reason ? decodeURIComponent(reason.trim()) : null })
    })
  })

/** Waits until the backend answers the card's connection as meant, and returns that answer. */
const answers = async (what: string, meant: (status: number) => boolean) => {
  let last = { status: 0, reason: null as string | null }
  await until(what, async () => meant((last = await upgrade().catch(() => ({ status: 0, reason: null }))).status), 60_000)
  return last
}
let thaw: (() => void) | undefined
let thawed: Promise<void> | undefined

/** The phone turns the computer's screen, or the computer, off and on from inside its own steps. */
const [controlPort] = await freePorts(1)
const control = Bun.serve({
  hostname: '127.0.0.1',
  port: controlPort,
  idleTimeout: 200,
  async fetch(req) {
    const step = new URL(req.url).pathname.slice(1)
    if (step === 'allow') rmSync(refuse, { force: true })
    else if (step === 'refuse') writeFileSync(refuse, '')
    else if (!['offline', 'online', 'freeze', 'thaw'].includes(step)) return new Response('unknown', { status: 404 })
    let said = step === 'refuse' ? killHost() : ''
    if (step === 'offline') {
      await computer.stop()
      const answer = await answers('the computer to be offline', (status) => status >= 400)
      said = `${String(answer.status)} ${answer.reason ?? 'no reason'}`
    } else if (step === 'online') {
      await computer.start()
      await agentOnline(stack, stack.token, computer.deviceId)
      said = String((await answers('the screen to be back', (status) => status === 101)).status)
    } else if (step === 'freeze') {
      // The computer stays connected and answers nothing.
      thawed = computer.freeze(() => new Promise<void>((go) => (thaw = go)))
    } else if (step === 'thaw') {
      thaw?.()
      await thawed
      said = String((await answers('the screen to be back', (status) => status === 101)).status)
    }
    await Bun.sleep(1_000)
    console.log(`control ${new Date().toISOString()} ${step} ${said}`)
    return Response.json({ step, host: said })
  },
})
writeFileSync(refuse, '')
killHost()
await Bun.sleep(1_500)
const refused = await upgrade()
rmSync(refuse)
const allowed = await upgrade()
file('probe.json', { refused, allowed })
console.log(`probe refused=${JSON.stringify(refused)} allowed=${JSON.stringify(allowed)}`)
if (refused.status !== 409 || !refused.reason?.includes(REFUSAL) || allowed.status !== 101) throw new Error('The computer does not refuse and allow as meant')

file('ready.json', { port: new URL(stack.apiUrl).port, controlPort, token: stack.token, teamId, id, question: QUESTION, computer: LABEL, reason: refused.reason })
console.log('ready')
const end = Date.now() + 5_400_000
while (!existsSync(join(artifacts, 'done')) && Date.now() < end) await Bun.sleep(500)
// The statuses the backend answered the screen's requests with, in order.
file('statuses.json', backendLog().flatMap((line) => {
  const found = /\/runtime-desktop\/([^"?]+)[^"]*","status":(\d+)/u.exec(line)
  return found ? [`${found[1]!.startsWith('runtime/') ? 'computer' : 'card'} ${found[2]}`] : []
}))
thaw?.()
await thawed
control.stop(true)
await stopAll()
process.exit(0)
