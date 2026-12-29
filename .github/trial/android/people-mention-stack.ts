// Trial only. The real backend, MongoDB and file store of stack.ts, with fictional people. Alex, two people who are both called Casey Morgan, and Sam are in one
// group; Noah is only in the team. The server also looks for "@Name" in the text of a post without ids, which finds both Caseys: only the
// ids the phone sends can reach one of them, so one mentioned Casey and one not is what shows that the pick itself arrived.
import { existsSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

import { inDatabase, join as joinTeam } from './agent-sign-in-scenarios.ts'
import { client } from './binding-access-scenarios.ts'
import { startDesktop } from './desktop.ts'
import { artifacts, stopAll, until } from './processes.ts'
import { startStack } from './stack.ts'

const TITLE = 'Launch review'
const file = (name: string, value: unknown) => writeFileSync(join(artifacts, name), JSON.stringify(value, null, 1), { mode: 0o600 })
const stack = await startStack()
const { teamId } = stack
const owner = client(stack.apiUrl, stack.token)
type Client = typeof owner
const api = async (as: Client, method: string, path: string, body?: object) => {
  const reply = await as(method, path, body)
  if (reply.status >= 300) throw new Error(`${method} ${path} answered ${String(reply.status)} ${JSON.stringify(reply.body).slice(0, 300)}`)
  return reply.body as Record<string, any>
}
const idOf = (me: Record<string, any>) => String(me.user?.id ?? me.id)
await api(owner, 'PATCH', '/auth/me', { name: 'Alex Rivera', username: 'alexr', avatarURL: '' })
await api(owner, 'PATCH', `/teams/${teamId}`, { name: 'Northwind Labs' })
await api(owner, 'PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
const alex = idOf(await api(owner, 'GET', '/auth/me'))

const person = async (key: string, name: string, username: string) => {
  const { member, id } = await joinTeam(stack, owner, key)
  await api(member, 'PATCH', '/auth/me', { name, username, avatarURL: '' })
  const me = await api(member, 'GET', '/auth/me')
  return { member, id, email: String(me.user?.email ?? me.email) }
}
const casey = await person('casey', 'Casey Morgan', 'caseym')
const other = await person('casey-two', 'Casey Morgan', 'casey2')
const sam = await person('sam', 'Sam Park', 'spark')
const noah = await person('noah', 'Noah Outside', 'noaho')

const { sessionId } = await api(owner, 'POST', '/agent/channels', { teamId, title: TITLE, group: true })
await api(owner, 'POST', `/agent/conversations/${String(sessionId)}/participants`, { teamId, userIds: [casey.id, other.id, sam.id] })
const bot = await api(owner, 'POST', '/agent/bots', { teamId, title: 'Launch planner', avatar: '02-leonardo' })
await api(owner, 'POST', `/agent/conversations/${String(sessionId)}/agents`, { teamId, sessionId: bot.sessionId })

const who = (id: string) => ({ [alex]: 'Alex', [casey.id]: 'Casey (picked)', [other.id]: 'the other Casey', [sam.id]: 'Sam', [noah.id]: 'Noah' })[id] ?? id
/** The phone's posts as the database holds them, read only, and each person's own mentions over the API. */
async function stored() {
  const rows = JSON.parse(inDatabase(stack.mongoUri, `const rows = await db.collection('agent_messages').find({ sessionId: process.argv[2], role: 'user' }).toArray()
    console.log(JSON.stringify(rows.map((m) => ({ text: (m.parts ?? []).filter((p) => p.type === 'text').map((p) => p.text).join(''), mentions: m.metadata?.mentions?.map((x) => x.id) ?? null }))))`,
    String(sessionId)).trim()) as { text: string; mentions: string[] | null }[]
  // Being added to the group is listed here too, as `invited`; the Inbox leaves those out (InboxView.tsx), and so does this.
  const inbox = async (as: Client) => (((await api(as, 'GET', `/agent/channels/mentions?teamId=${teamId}`)).mentions ?? []) as Record<string, any>[]).filter((m) => !m.invited)
  const listed = { casey: await inbox(casey.member), otherCasey: await inbox(other.member), sam: await inbox(sam.member) }
  const picked = rows.find((r) => r.text.includes('the pricing page'))
  const deleted = rows.find((r) => r.text.includes('nobody by name'))
  const asMeant = Boolean(picked && deleted) && JSON.stringify(picked?.mentions) === JSON.stringify([casey.id]) && !deleted?.mentions?.length &&
    listed.casey.length === 1 && listed.casey[0]?.channelId === sessionId && listed.otherCasey.length === 0 && listed.sam.length === 0
  return {
    asMeant,
    posts: rows.map((r) => ({ text: r.text, mentions: r.mentions?.map(who) ?? null })),
    inbox: Object.fromEntries(Object.entries(listed).map(([k, v]) => [k, v.map((m) => ({ title: m.title, sender: m.sender?.name, text: m.text }))])),
  }
}

/** Casey signs in to the real Desktop app and opens the Inbox. */
async function desktop() {
  const app = await startDesktop(stack.apiUrl)
  const { page } = app
  try {
    page.setDefaultTimeout(40_000)
    await page.evaluate(() => localStorage.setItem('nuphos.locale', 'en'))
    await page.reload()
    const last = stack.signInCode(casey.email)
    await page.locator('input[type=email]').fill(casey.email)
    await page.getByRole('button', { name: 'Continue with email' }).click()
    await page.getByText('Enter the 6-digit code').waitFor()
    // The code of the earlier sign-in is used up; wait for the new one.
    await until('a new sign-in code', async () => stack.signInCode(casey.email) !== last)
    await page.locator('input[placeholder="000000"]').fill(stack.signInCode(casey.email) ?? '')
    await page.getByRole('tab', { name: 'Inbox' }).click()
    const row = page.getByRole('button', { name: new RegExp(`Alex Rivera mentioned you in ${TITLE}`) })
    await row.waitFor()
    await page.waitForTimeout(1_000)
    await page.screenshot({ path: join(artifacts, 'desktop-casey-inbox.png') })
    return { asMeant: true, row: await row.innerText() }
  } catch (error) {
    await page.screenshot({ path: join(artifacts, 'desktop-failed.png') }).catch(() => undefined)
    return { asMeant: false, error: String(error).slice(0, 500) }
  }
}

console.log(`before the app: ${JSON.stringify(await stored())}`)
file('people-mention.json', { port: new URL(stack.apiUrl).port, token: stack.token, teamId, title: TITLE, caseyEmail: casey.email, otherEmail: other.email, samEmail: sam.email, noahEmail: noah.email })
console.log('ready')
const end = Date.now() + 5_400_000
while (!existsSync(join(artifacts, 'done')) && Date.now() < end) {
  for (const [name, read] of [['stored', stored], ['desktop', desktop]] as const)
    if (existsSync(join(artifacts, `ask-${name}`))) {
      file(`${name}.json`, await read().catch((error: unknown) => ({ asMeant: false, error: String(error).slice(0, 500) })))
      rmSync(join(artifacts, `ask-${name}`))
    }
  await Bun.sleep(500)
}
await stopAll()
process.exit(0)
