// #8609: a command that prints a line every 3 s until `stop` is written beside the ACP log.
// fixture-live-output.mjs ends its commands at once, and this one has to be still running while the app is looked at.
import { randomUUID } from 'node:crypto'
import { existsSync } from 'node:fs'
import { dirname, join } from 'node:path'

export async function tick({ send, sessionId }) {
  const stop = join(dirname(process.env.E2E_ACP_LOG), 'stop')
  const toolCallId = randomUUID()
  const say = (update) => send({ method: 'session/update', params: { sessionId, update } })
  const update = (fields) => say({ sessionUpdate: 'tool_call_update', toolCallId, ...fields })

  say({
    sessionUpdate: 'tool_call',
    toolCallId,
    title: 'npm run test:checkout',
    kind: 'execute',
    status: 'in_progress',
    content: [{ type: 'terminal', terminalId: 'checkout-tests' }],
  })
  const line = (n) => `ok ${String(n)} - checkout case ${String(n)}\n`
  for (let n = 1; n <= 200 && !existsSync(stop); n += 1) {
    update({ _meta: { terminal_output_delta: line(n) } })
    await new Promise((resolve) => setTimeout(resolve, 3000))
  }
  update({ status: 'completed' })
  await new Promise((resolve) => setTimeout(resolve, 1000))
  say({
    sessionUpdate: 'agent_message_chunk',
    content: { type: 'text', text: 'The checkout tests passed.' },
  })

  return { stopReason: 'end_turn' }
}
