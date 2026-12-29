// The repo's real backend with two fictional people in one group chat, behind a local proxy on a free port.
// Alex is in a second workspace too. The proxy forwards everything; on request it adds a round trip, or refuses
// to read the chat. Priya posts through /__ctl/post.
import { existsSync, writeFileSync } from 'node:fs'
import { createServer, request } from 'node:http'
import { connect } from 'node:net'
import { join } from 'node:path'

import { joinTeam } from './dashboard-scenarios.ts'
import { startLatencyProxy } from './latency-proxy.ts'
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
const as = (token: string) => async (method: string, path: string, body?: object) => {
  const response = await fetch(`${stack.apiUrl}${path}`, {
    method,
    headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' },
    body: body && JSON.stringify(body),
  })
  const text = await response.text()
  if (!response.ok) throw new Error(`${method} ${path} answered ${String(response.status)}: ${text.slice(0, 300)}`)
  return (text ? JSON.parse(text) : {}) as Record<string, any>
}
const alex = as(stack.token)
const mate = await joinTeam(stack, 'teammate')
// Never read by the app: the run hides every sign-in it finds in this directory's JSON files.
writeFileSync(join(artifacts, 'teammate.json'), JSON.stringify({ token: mate.token }), { mode: 0o600 })
const priya = as(mate.token)
await alex('PATCH', '/auth/me', { name: 'Alex Rivera', username: 'alexr', avatarURL: '' })
await priya('PATCH', '/auth/me', { name: 'Priya Shah', username: 'priyas', avatarURL: '' })
await alex('PATCH', `/teams/${teamId}`, { name: 'Northwind Labs' })
const otherTeam = String((await alex('POST', '/teams', { name: 'Harbor Studio' })).team.id)
await alex('PUT', '/auth/ai-consent', { version: '2026-11-23', accepted: true })
const room = String((await alex('POST', '/agent/channels', { teamId, title: 'Launch room', group: true })).sessionId)
await alex('POST', `/agent/conversations/${room}/participants`, { teamId, userIds: [mate.id] })
const post = (text: string) => priya('POST', `/agent/conversations/${room}/channel-messages`, { teamId, text })
await post('Welcome to the launch room')
const slow = await startLatencyProxy(stack.apiUrl)
const upstreamPort = Number(new URL(slow.url).port)
const log = (line: string) => console.log(`proxy ${new Date().toISOString()} ${line}`)

let refusing = false
let refused = 0

const server = createServer((req, res) => {
  const url = new URL(req.url ?? '/', 'http://x')
  const { pathname, searchParams } = url
  if (pathname === '/__ctl/set') {
    if (searchParams.has('latency')) slow.latency(Number(searchParams.get('latency')))
    if (searchParams.has('refuse')) {
      refusing = searchParams.get('refuse') === '1'
      if (refusing) refused = 0
    }
    log(`set ${url.search}`)
    res.end(String(refused))
    return
  }
  if (pathname === '/__ctl/post') {
    post(searchParams.get('text') ?? '').then(() => res.end('ok'), (error: unknown) => { log(String(error)); res.writeHead(500); res.end(String(error)) })
    return
  }
  if (refusing && req.method === 'GET' && pathname === `/agent/conversations/${room}`) {
    refused++
    res.writeHead(500, { 'content-type': 'application/json' })
    res.end('{"error":{"message":"Refused by the test"}}')
    return
  }
  const upstream = request({ hostname: '127.0.0.1', port: upstreamPort, path: req.url, method: req.method, headers: req.headers }, (back) => {
    res.writeHead(back.statusCode ?? 502, back.headers)
    res.flushHeaders()
    back.pipe(res)
    back.on('error', () => res.destroy())
  })
  upstream.on('error', () => res.destroy())
  res.on('close', () => upstream.destroy())
  req.pipe(upstream)
})
server.on('upgrade', (req, socket, head: Buffer) => {
  const upstream = connect(upstreamPort, '127.0.0.1', () => {
    const lines = [`${req.method ?? 'GET'} ${req.url ?? '/'} HTTP/1.1`]
    for (let n = 0; n < req.rawHeaders.length; n += 2) lines.push(`${req.rawHeaders[n] ?? ''}: ${req.rawHeaders[n + 1] ?? ''}`)
    upstream.write(`${lines.join('\r\n')}\r\n\r\n`)
    if (head.length > 0) upstream.write(head)
    socket.pipe(upstream)
    upstream.pipe(socket)
  })
  upstream.on('error', () => socket.destroy())
  socket.on('error', () => upstream.destroy())
})
await new Promise<void>((go, no) => { server.once('error', no); server.listen(0, '127.0.0.1', go) })
const address = server.address()
if (!address || typeof address === 'string') throw new Error('The proxy has no port')
const PORT = address.port
const reach = await fetch(`http://127.0.0.1:${String(PORT)}/teams/${teamId}/agent-runtimes`, { headers: { authorization: `Bearer ${stack.token}` } })
if (!reach.ok) throw new Error(`through the proxy: ${String(reach.status)}`)
writeFileSync(join(artifacts, 'ready.json'), JSON.stringify({
  port: PORT, token: stack.token, teamId, otherTeam, room,
}), { mode: 0o600 })
console.log('ready')

const end = Date.now() + 5_400_000
while (!existsSync(join(artifacts, 'done')) && Date.now() < end) {
  await new Promise((go) => setTimeout(go, 500))
}
await stopAll()
process.exit(0)
