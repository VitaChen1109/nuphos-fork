// The repo's real backend with two fictional people in one group chat, where one of them posts a link to a design.
import { existsSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

import { api, joinTeam } from './dashboard-scenarios.ts'
import { artifacts, stopAll } from './processes.ts'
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
const { teamId } = stack
const as = (token: string) => {
  const send = api(stack, token)
  return async (method: string, path: string, body?: object) => {
    const reply = await send(method, path, body)
    if (reply.status >= 300) throw new Error(`${method} ${path} answered ${String(reply.status)}`)
    return reply.body as Record<string, any>
  }
}
const alex = as(stack.token)
const mate = await joinTeam(stack, 'teammate')
// Never read by the app: the run hides every sign-in it finds in this directory's JSON files.
writeFileSync(join(artifacts, 'teammate.json'), JSON.stringify({ token: mate.token }), { mode: 0o600 })
const priya = as(mate.token)
await alex('PATCH', '/auth/me', { name: 'Alex Rivera', username: 'alexr', avatarURL: '' })
await priya('PATCH', '/auth/me', { name: 'Priya Shah', username: 'priyas', avatarURL: '' })
await alex('PATCH', `/teams/${teamId}`, { name: 'Northwind Labs' })
await alex('PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
const room = String((await alex('POST', '/agent/channels', { teamId, title: 'Launch room', group: true })).sessionId)
await alex('POST', `/agent/conversations/${room}/participants`, { teamId, userIds: [mate.id] })
// The team exists only in this backend, so the website has no such design. What the app does with the address is what counts.
const design = `https://nuphos.ai/teams/${teamId}/designs/launch-poster`
const post = (text: string) => priya('POST', `/agent/conversations/${room}/channel-messages`, { teamId, text })
await post('The poster for launch day is ready for review.')
await post(`[Launch poster](${design})`)
writeFileSync(join(artifacts, 'ready.json'), JSON.stringify({
  port: Number(new URL(stack.apiUrl).port), token: stack.token, teamId, room, design,
}), { mode: 0o600 })
console.log('ready')

const end = Date.now() + 5_400_000
while (!existsSync(join(artifacts, 'done')) && Date.now() < end) {
  await new Promise((go) => setTimeout(go, 500))
}
await stopAll()
process.exit(0)
