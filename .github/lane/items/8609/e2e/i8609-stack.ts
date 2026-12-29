// #8609: the repo's real backend and runtime. Each `want-<phase>` file starts a new conversation whose agent runs one command
// that keeps printing; `chat-<phase>` then holds its id, and `frames-<phase>.txt` how many output frames the backend sent.
import { randomUUID } from 'node:crypto'
import { existsSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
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
// The command that keeps printing, added to this checkout's stand-in for the agent before anything starts it.
const agent = join(import.meta.dirname, 'acp-fixture.mjs')
const before = (text: string, anchor: string, added: string) => {
  if (text.split(anchor).length !== 2) throw new Error(`acp-fixture.mjs has no single ${anchor}`)

  return text.replace(anchor, () => added + anchor)
}
writeFileSync(
  agent,
  before(
    before(
      readFileSync(agent, 'utf8'),
      'import { formSteps }',
      "import { tick } from './i8609-ticker.mjs'\n",
    ),
    '  refuse(text, outOfUsage',
    "  if (text.includes('Run the checkout tests')) return tick({ send, sessionId })\n",
  ),
)
const stack = await startStack()
const headers = { authorization: `Bearer ${stack.token}`, 'content-type': 'application/json' }
// The body goes as given: the account and team routes refuse a key they do not know, teamId included.
const api = async (method: string, path: string, body?: object) => {
  const response = await fetch(`${stack.apiUrl}${path}`, {
    method,
    headers,
    body: body && JSON.stringify(body),
  })

  if (!response.ok) throw new Error(`${method} ${path} answered ${String(response.status)}`)

  return (await response.json()) as Record<string, unknown>
}

await api('PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
await api('PATCH', '/auth/me', { name: 'Jordan Lee', username: 'jordanlee', avatarURL: '' })
await api('PATCH', `/teams/${stack.teamId}`, { name: 'Northwind Labs' })

type Tool = { terminal?: { status?: string; output?: string } }
const runningTools = async (id: string) => {
  const read = await api('GET', `/agent/conversations/${id}?teamId=${stack.teamId}`)
  const state = read.runtimeState as { tools?: Tool[] } | undefined

  return (state?.tools ?? []).filter((tool) => tool.terminal?.status === 'running')
}

async function start(phase: string) {
  const id = randomUUID()
  rmSync(join(artifacts, 'stop'), { force: true })
  const response = await fetch(`${stack.apiUrl}/agent/chat`, {
    method: 'POST',
    headers,
    body: JSON.stringify({
      id,
      teamId: stack.teamId,
      messages: [
        { id: randomUUID(), role: 'user', parts: [{ type: 'text', text: 'Run the checkout tests' }] },
      ],
    }),
  })

  if (!response.ok || !response.body) throw new Error(`chat answered ${String(response.status)}`)
  // Read to its end in the background: how many output frames the backend sent in this phase.
  const body = response.body
  void (async () => {
    let frames = 0
    let rest = ''
    const decoder = new TextDecoder()
    try {
      for await (const chunk of body) {
        const lines = (rest + decoder.decode(chunk, { stream: true })).split('\n')
        rest = lines.pop() ?? ''
        frames += lines.filter((line) => line.includes('"tool-output-delta"')).length
      }
      const left = (await runningTools(id)).length
      writeFileSync(
        join(artifacts, `frames-${phase}.txt`),
        `output frames sent ${String(frames)}, commands still running ${String(left)}\n`,
      )
    } catch (error) {
      console.log(`FRAMES ${phase} read ended after ${String(frames)}: ${String(error)}`)
    }
  })()
  await until('the command to run', async () => (await runningTools(id)).length === 1)
  const stored = (await runningTools(id))[0]?.terminal?.output ?? ''
  console.log(`START ${phase} running=1 stored-output-chars=${String(stored.length)}`)
  writeFileSync(join(artifacts, `chat-${phase}`), id)
}

writeFileSync(
  join(artifacts, 'ready.json'),
  JSON.stringify({
    port: new URL(stack.apiUrl).port,
    token: stack.token,
    teamId: stack.teamId,
    email: stack.email,
  }),
)
console.log('ready')
await until(
  'the run to finish',
  async () => {
    for (const file of readdirSync(artifacts).filter((name) => name.startsWith('want-'))) {
      rmSync(join(artifacts, file))
      await start(file.slice('want-'.length))
    }

    return existsSync(join(artifacts, 'done'))
  },
  3_600_000,
)
stopAll()
process.exit(0)
