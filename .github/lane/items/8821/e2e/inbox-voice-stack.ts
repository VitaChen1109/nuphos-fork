// The repo's real backend, database, file store and agent host, with six open questions for the Inbox's voice input to answer.
// Stand-ins: the agent is the repo's scripted fixture, not a model, and calls the real request_user_decision tool, so the backend stores
// each question as it does any agent's. Speech to text answers one fixed sentence: recognizing real speech is not tested here.
import { randomUUID } from 'node:crypto'
import { existsSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'

import { agentLog } from './agent-log.ts'
import { inDatabase } from './agent-sign-in-scenarios.ts'
import { backendLog } from './backend-log.ts'
import { client } from './binding-access-scenarios.ts'
import { artifacts, freePorts, stopAll, until } from './processes.ts'
import { startStack } from './stack.ts'

const bail = async (error: unknown) => {
  console.error(error)
  await stopAll()
  process.exit(1)
}
process.once('uncaughtException', bail)
process.once('unhandledRejection', bail)
process.once('SIGTERM', () => void bail('stopped'))

const SAID = 'The security review ends on Friday.'
const SITES = { light: 'docs site', dark: 'pricing page', arrow: 'help center', other: 'status page', form: 'release notes', waits: 'newsletter' }
type Key = keyof typeof SITES
const KEYS = Object.keys(SITES) as Key[]
/** Asked as two questions on one form. */
const FORMS: Key[] = ['form', 'waits']
// Whole or not at all: the runner reads a file as soon as it is there.
const file = (name: string, value: unknown) => {
  writeFileSync(join(artifacts, `${name}.part`), JSON.stringify(value, null, 2), { mode: 0o600 })
  renameSync(join(artifacts, `${name}.part`), join(artifacts, name))
}

const heard: { bytes: number; mp4: boolean }[] = []
const afterTranscript: ReturnType<typeof stored>[] = []
const [sttPort] = await freePorts(1)
const stt = Bun.serve({
  hostname: '127.0.0.1',
  port: sttPort,
  async fetch(request) {
    const upload = (await request.formData()).get('file')
    if (new URL(request.url).pathname !== '/v1/audio/transcriptions' || !(upload instanceof File))
      return Response.json({ error: { message: 'not a transcription' } }, { status: 400 })
    const audio = Buffer.from(await upload.arrayBuffer())
    heard.push({ bytes: audio.length, mp4: audio.toString('latin1', 4, 8) === 'ftyp' })
    // The test touches nothing for 6 seconds after a transcript it means to edit: nothing may have been answered by itself.
    setTimeout(() => afterTranscript.push(stored()), 3_000)
    // The fourth recording is the form's that waits: long enough to touch Send and Return while it is transcribed.
    if (heard.length === 4) await Bun.sleep(20_000)
    return Response.json({ text: SAID, languages: [{ code: 'en' }] })
  },
})
const stack = await startStack({
  backendStub: {
    preload: resolve(import.meta.dirname, 'cli-release-stub.ts'),
    env: { OPENAI_BASE_URL: `http://127.0.0.1:${String(sttPort)}/v1` },
  },
})
const { teamId } = stack
const owner = client(stack.apiUrl, stack.token)
const api = async (method: string, path: string, body?: object) => {
  const reply = await owner(method, path, body)
  if (reply.status >= 300) throw new Error(`${method} ${path} answered ${String(reply.status)}`)
}
await api('PATCH', '/auth/me', { name: 'Alex Rivera', username: 'alexr', avatarURL: '' })
await api('PATCH', `/teams/${teamId}`, { name: 'Northwind Labs' })
await api('PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
// The stack runs with a billing service, so the team needs a plan of its own to transcribe.
inDatabase(stack.mongoUri, `const { ObjectId } = await import('mongodb')
  await db.collection('teams').updateOne({ _id: new ObjectId(process.argv[2]) }, { $set: { boxVcpuLimit: 2 } })`, teamId)

type Asked = { id: string; question: string; status: string; options?: string[]; questions?: object[] }
/** The questions a Task has open, as the database holds them. Read only. */
const openIn = (session: string) =>
  (JSON.parse(inDatabase(stack.mongoUri, `const row = await db.collection('agent_conversations').findOne({ sessionId: process.argv[2] })
    console.log(JSON.stringify(row?.inputRequests ?? []))`, session)) as Asked[]).filter((r) => r.status === 'open')

const asked = {} as Record<Key, { session: string; id: string; question: string }>
for (const key of KEYS) {
  const session = randomUUID()
  const question = `When should the ${SITES[key]} go live?`
  const input = {
    label: `Asking about the ${SITES[key]}`,
    category: 'preference',
    question,
    body: 'The staging checks passed.',
    ...(FORMS.includes(key)
      ? { questions: [{ question: 'Who writes them?', options: ['Ada', 'Grace'] }, { question: 'Where do they go?', options: ['Blog', 'Email'] }] }
      : { options: ['Today', 'Next week'] }),
  }
  await api('POST', '/agent/chat', {
    id: session,
    teamId,
    messages: [{ id: randomUUID(), role: 'user', parts: [{ type: 'text',
      text: `Ask E2E_SHOWN E2E_CALL request_user_decision ${JSON.stringify(input)} E2E_DELIVERY:ask-${key}` }] }],
  })
  await until(`the agent's turn about the ${SITES[key]} to finish`, async () =>
    agentLog(stack).some((e) => e.event === 'finish' && e.marker === `E2E_DELIVERY:ask-${key}`))
  let open: Asked[] = []
  await until(`the question about the ${SITES[key]}`, async () => (open = openIn(session)).length === 1)
  const [request] = open
  if (request?.question !== question || (FORMS.includes(key) ? request.questions : request.options)?.length !== 2)
    throw new Error(`The question about the ${SITES[key]} is not stored as asked`)
  asked[key] = { session, id: request.id, question }
  await api('PATCH', `/agent/conversations/${session}/title`, { teamId, title: `Launch the ${SITES[key]}` })
}

/** Whether each question is still open, and every place in the database that holds the typed words. */
function stored() {
  const holds = JSON.parse(inDatabase(stack.mongoUri, `const holds = []
    for (const { name } of await db.listCollections().toArray())
      for await (const doc of db.collection(name).find())
        for (const m of JSON.stringify(doc).matchAll(/Not yet\\.[^"\\\\]*/g)) holds.push([name, m[0], String(doc.sessionId ?? '')])
    console.log(JSON.stringify(holds))`)) as [string, string, string][]
  return {
    open: KEYS.filter((key) => openIn(asked[key].session).some((r) => r.id === asked[key].id)),
    holds: holds.map(([place, words, session]) => ({ place, words, question: KEYS.find((key) => asked[key].session === session) ?? 'none' })),
  }
}

type Line = Record<string, unknown>
/** What the backend logged of a question: the app's answers to it, and how often it was dismissed. */
function logged(key: Key) {
  const { session, id } = asked[key]
  const lines = backendLog().filter((l) => l.startsWith('{')).map((l) => JSON.parse(l) as Line)
  const events = lines.filter((l) => l.tool_call_id === id).map((l) => String(l.event)).filter((e) => e.startsWith('agent.pending_decision.'))
  const posts = lines.filter((l) => l.event === 'http.request' && l.method === 'POST' && String(l.path).includes(`/decisions/${id}/`))
  return {
    events,
    posts: posts.map((l) => ({
      answer: l.path === `/agent/conversations/${session}/decisions/${id}/answer`,
      status: l.status,
      fromTheApp: String(l.client_version).startsWith('nuphos-android/'),
    })),
  }
}
/** Turns in which the agent was told that its question was answered, and that ended. */
function woken(key: Key) {
  const log = agentLog(stack)
  const session = log.find((e) => e.event === 'start' && e.marker === `E2E_DELIVERY:ask-${key}`)?.sessionId
  const told = log.flatMap((e, at) => (e.event === 'start' && e.answered && e.sessionId === session ? [at] : []))
  return told.filter((at) => log.slice(at).some((e) => e.event === 'finish' && e.sessionId === session)).length
}

const ANSWERED: Key[] = ['light', 'dark', 'arrow', 'waits']
async function verdict() {
  // The agent is woken with each answer.
  await until('the agent to be told the four answers', async () => ANSWERED.every((key) => woken(key) > 0)).catch(() => undefined)
  const now = stored()
  const seen = Object.fromEntries(KEYS.map((key) => [key, { ...logged(key), agentTold: woken(key) }])) as Record<Key, ReturnType<typeof logged> & { agentTold: number }>
  const holds = (key: Key, words: string, places = now.holds) => places.some((h) => h.question === key && h.words.startsWith(words))
  const edited = (key: Key) => `Not yet. Security review ends on Friday (${key}).`
  const wrong: string[] = []
  const need = (ok: boolean | undefined, what: string) => void (ok || wrong.push(what))
  need(heard.length === 4 && heard.every((h) => h.bytes > 0 && h.mp4), 'four recordings are transcribed, and not the one left behind or the canceled one')
  const [first, second] = afterTranscript
  need(first?.open.length === 6 && first.holds.length === 0, 'light: nothing is stored before Send')
  need(second?.open.includes('dark') && !second.holds.some((h) => h.question === 'dark'), 'dark: nothing is stored before Send')
  for (const key of ANSWERED) {
    const { events, posts, agentTold } = seen[key]
    need(!now.open.includes(key) && events.join() === 'agent.pending_decision.answered', `${key}: closed by one answer, not dismissed or lost`)
    need(posts.length === 1 && posts[0]?.answer && posts[0].status === 200 && posts[0].fromTheApp, `${key}: that answer came from the app`)
    need(agentTold === 1, `${key}: the agent is told once`)
  }
  for (const key of ['other', 'form'] as Key[])
    need(now.open.includes(key) && !seen[key].events.length && !seen[key].posts.length && !seen[key].agentTold, `${key}: still open, never answered`)
  for (const key of ['light', 'dark'] as Key[]) need(holds(key, edited(key)), `${key}: the edited words are stored`)
  need(holds('arrow', `Not yet. ${SAID}`), 'arrow: the transcript is stored after the typed words')
  need(holds('waits', `Not yet. ${SAID}`), 'waits: the transcript is stored after the typed words')
  need(holds('waits', 'Not yet. Ask Grace.'), 'waits: the other answer is stored')
  need(!now.holds.some((h) => h.question === 'waits' && h.words.trim() === 'Not yet.'), 'waits: the typed words are stored nowhere without the transcript')
  need(!now.holds.some((h) => !['arrow', 'waits'].includes(h.question) && h.words.includes(SAID)), 'the unedited transcript is in no other question')
  return { asMeant: wrong.length === 0, wrong, heard, questions: seen, ...now }
}

const before = stored()
if (before.open.length !== 6 || before.holds.length) throw new Error('The questions are not as meant before the app opens')
file('ready.json', {
  port: new URL(stack.apiUrl).port,
  token: stack.token,
  teamId,
  said: SAID,
  questions: Object.fromEntries(KEYS.map((key) => [key, asked[key].question])),
})
console.log('ready')
const end = Date.now() + 3_600_000
while (!existsSync(join(artifacts, 'done')) && Date.now() < end) {
  if (existsSync(join(artifacts, 'ask-stored'))) {
    file('stored.json', await verdict().catch((error: unknown) => ({ asMeant: false, error: String(error).slice(0, 500) })))
    rmSync(join(artifacts, 'ask-stored'))
  }
  await Bun.sleep(500)
}
await stt.stop()
await stopAll()
process.exit(0)
