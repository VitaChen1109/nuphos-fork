// #8814: the repo's real backend with four Bots in one group chat, one per presence colour:
// Atlas online, Scribe on a computer that went offline, Quill whose Codex sign-in ended, Newton with its usage limit spent.
import { randomUUID } from 'node:crypto'
import { existsSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

import { artifacts, stopAll, until } from './processes.ts'
import { startStack } from './stack.ts'

const bail = (error: unknown) => {
  console.error(error)
  stopAll()
  process.exit(1)
}
process.once('uncaughtException', bail)
process.once('unhandledRejection', bail)
process.once('SIGTERM', () => {
  stopAll()
  process.exit(143)
})
const stack = await startStack()
const auth = { authorization: `Bearer ${stack.token}`, 'content-type': 'application/json' }
// The body goes as given: the account and team routes refuse a key they do not know, teamId included.
const api = async (method: string, path: string, body?: object) => {
  const response = await fetch(`${stack.apiUrl}${path}`, {
    method,
    headers: auth,
    body: body && JSON.stringify(body),
  })

  if (!response.ok)
    throw new Error(
      `${method} ${path} answered ${String(response.status)}: ${await response.text()}`,
    )

  return (await response.json()) as Record<string, unknown>
}

await api('PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
await api('PATCH', '/auth/me', { name: 'Jordan Lee', username: 'jordanlee', avatarURL: '' })
await api('PATCH', `/teams/${stack.teamId}`, { name: 'Northwind Labs' })

async function computer(label: string, agents: () => Record<string, unknown>) {
  const deviceId = randomUUID()
  await api('PUT', '/agent/devices', { deviceId, label, platform: 'darwin', allowLocalExec: true })
  const host = new WebSocket(
    `${stack.apiUrl.replace(/^http/, 'ws')}/agent/devices/${deviceId}/runtime-tunnel`,
    { headers: { authorization: auth.authorization } } as unknown as string[],
  )

  host.addEventListener('message', (event) => {
    if (String(event.data).includes('"ping"')) host.send(JSON.stringify({ t: 'pong' }))
  })
  await new Promise((opened, failed) => {
    host.addEventListener('open', opened)
    host.addEventListener('error', failed)
  })
  let current = agents
  const report = () => host.send(JSON.stringify({ t: 'status', status: { agents: current() } }))
  report()
  const timer = setInterval(report, 60_000)

  return {
    deviceId,
    send(next: () => Record<string, unknown>) {
      current = next
      report()
    },
    close() {
      clearInterval(timer)
      host.close()
    },
  }
}

const inHours = (hours: number) => new Date(Date.now() + hours * 3_600_000).toISOString()
const claude = (five: number) => {
  const usage = {
    five_hour: { utilization: five, resets_at: inHours(3) },
    seven_day: { utilization: 40, resets_at: inHours(72) },
  }

  return () => ({
    'claude-code': {
      cli: { installed: true, loggedIn: true },
      usage,
      usageAt: new Date().toISOString(),
    },
  })
}
const codex = (loggedIn: boolean) => () => ({ codex: { cli: { installed: true, loggedIn } } })

const studio = await computer('Studio Mac', claude(20))
const design = await computer('Design laptop', codex(true))
const build = await computer('Build server', claude(100))

type Runtime = { id: string; local?: { deviceId?: string } }
const runtimeOf = async (deviceId: string) => {
  let found: Runtime | undefined

  await until('a computer’s runtime', async () => {
    const listed = await api('GET', `/teams/${stack.teamId}/agent-runtimes`)

    found = (listed.runtimes as Runtime[]).find((row) => row.local?.deviceId === deviceId)

    return found
  })

  return found?.id
}
const { teamId } = stack
const bot = async (title: string, avatar: string, runtimeId?: string) =>
  String((await api('POST', '/agent/bots', { teamId, title, avatar, runtimeId })).sessionId)
const bots = {
  // On the stack's own computer by name: left out, the backend may pick one of the three above.
  atlas: await bot('Atlas', '02-leonardo', await runtimeOf(stack.agentDeviceIds()[0])),
  scribe: await bot('Scribe', '07-ada', await runtimeOf(studio.deviceId)),
  quill: await bot('Quill', '09-frida', await runtimeOf(design.deviceId)),
  newton: await bot('Newton', '12-newton', await runtimeOf(build.deviceId)),
}
const groupChat = String(
  (await api('POST', '/agent/channels', { teamId, title: 'Launch planning', group: true }))
    .sessionId,
)

for (const id of Object.values(bots))
  await api('POST', `/agent/conversations/${groupChat}/agents`, { teamId, sessionId: id })

design.send(codex(false))
studio.close()
const want = {
  [bots.atlas]: 'online',
  [bots.scribe]: 'computer_offline',
  [bots.quill]: 'sign_in_required',
  [bots.newton]: 'usage_limit',
}
type Agent = { sessionId: string; presence?: { state: string; reason?: string } }
let seen: Agent[] = []

try {
  await until('each Bot to read as meant', async () => {
    const listed = await api(
      'GET',
      `/agent/conversations/${groupChat}/agents?teamId=${stack.teamId}`,
    )

    seen = listed.agents as Agent[]

    return (
      seen.length === 4 &&
      seen.every((a) => (a.presence?.reason ?? a.presence?.state) === want[a.sessionId])
    )
  })
} catch (error) {
  console.log(`presence: ${JSON.stringify(seen.map((a) => a.presence))}`)
  throw error
}
writeFileSync(
  join(artifacts, 'ready.json'),
  JSON.stringify({
    port: new URL(stack.apiUrl).port,
    token: stack.token,
    teamId: stack.teamId,
    email: stack.email,
    groupChat,
    bots,
  }),
)
console.log('ready')
await until(
  'the run to finish',
  async () => existsSync(join(artifacts, 'done')),
  3_600_000,
)
stopAll()
process.exit(0)
