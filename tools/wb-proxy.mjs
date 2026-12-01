/**
 * goto ← WorkBuddy 直连适配器（本地 OpenAI 兼容端点）
 *
 * 为什么需要这一层：
 *   - goto 后端（Kotlin）用标准 OpenAI /v1/chat/completions 非流式调用
 *   - WorkBuddy 上游只支持 stream:true（实测 code 11101）
 *   - 插件自带网关（:17900）只认分发 key，且需重启宿主才能改 key
 *
 * 本适配器：读 accounts.db 明文凭据 → 直连 copilot.tencent.com/v2/chat/completions
 * → 聚合成非流式响应返回给 goto。零依赖（仅 node:sqlite + fetch）。
 *
 * 启动：node tools/wb-proxy.mjs [port]
 *   → http://127.0.0.1:<port>/v1/chat/completions
 *   → http://127.0.0.1:<port>/v1/models
 */

import { createServer } from 'node:http'
import { DatabaseSync } from 'node:sqlite'

const DB = 'C:/Users/Vens_/.dsh/dsh-workbuddy/accounts.db'
const PORT = Number(process.argv[2] ?? 17950)
const LOGIN_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) WorkBuddy/5.6.0 Chrome/120.0.0.0 Electron/28.0.0 Safari/537.36'

const MODELS = [
  'glm-5.3-flash',
  'glm-5.3',
  'glm-5.4',
  'deepseek-v4-pro',
  'deepseek-v4.1-flash',
  'kimi-k3.1-pro',
  'kimi-k2.8-preview',
  'minimax-m3.1-flash',
  'auto',
]

function loginTarget(domain) {
  const lowered = String(domain ?? '').trim().toLowerCase()
  const global = lowered === 'workbuddy.ai' || lowered.endsWith('.workbuddy.ai')
  if (global) return { base: 'https://www.workbuddy.ai', chatBase: 'https://www.workbuddy.ai' }
  return { base: 'https://www.workbuddy.cn', chatBase: 'https://copilot.tencent.com' }
}

/** 读账号池（每次调用都重读，账号变更即时生效）。 */
function pickAccount() {
  const db = new DatabaseSync(DB, { readOnly: true })
  const rows = db.prepare('SELECT id, nickname, enabled, user_id, credential FROM accounts WHERE enabled = 1').all()
  db.close()
  for (const r of rows) {
    let c = {}
    try {
      c = JSON.parse(r.credential)
    } catch {
      continue
    }
    if (typeof c?.accessToken === 'string' && c.accessToken.length > 0) {
      return { id: r.id, nickname: r.nickname, c }
    }
  }
  return null
}

function chatHeaders(credential) {
  const target = loginTarget(credential.domain)
  return {
    Accept: 'application/json, text/plain, */*',
    'Content-Type': 'application/json',
    'X-Requested-With': 'XMLHttpRequest',
    Origin: target.base,
    Referer: `${target.base}/`,
    'User-Agent': LOGIN_UA,
    Authorization: `Bearer ${credential.accessToken}`,
    ...(credential.uid ? { 'X-User-Id': credential.uid } : { 'X-No-User-Id': '1' }),
    ...(credential.enterpriseId ? { 'X-Enterprise-Id': credential.enterpriseId } : { 'X-No-Enterprise-Id': '1' }),
    ...(credential.domain ? { 'X-Domain': credential.domain } : { 'X-No-Department-Info': '1' }),
    'X-IDE-Type': 'WorkBuddy',
    'X-IDE-Name': 'WorkBuddy',
    'X-Product': 'SaaS',
  }
}

/** 调上游（强制 stream:true），聚合出完整文本 + 工具调用。 */
async function callUpstream({ model, messages, tools, temperature, maxTokens }) {
  const account = pickAccount()
  if (!account) throw Object.assign(new Error('没有可用的 WorkBuddy 账号'), { status: 503 })
  const credential = account.c
  const target = loginTarget(credential.domain)
  const url = `${target.chatBase}/v2/chat/completions`

  const body = {
    model,
    messages,
    stream: true,
    ...(temperature !== undefined && temperature !== null ? { temperature } : {}),
    ...(maxTokens ? { max_tokens: maxTokens } : {}),
    ...(Array.isArray(tools) && tools.length > 0 ? { tools, tool_choice: 'auto' } : {}),
  }

  const res = await fetch(url, {
    method: 'POST',
    headers: {
      ...chatHeaders(credential),
      'X-Conversation-ID': crypto.randomUUID(),
      'X-Conversation-Request-ID': crypto.randomUUID(),
      'X-Conversation-Message-ID': crypto.randomUUID(),
    },
    body: JSON.stringify(body),
  })

  if (!res.ok) {
    const text = await res.text()
    const err = new Error(`upstream ${res.status}: ${text.slice(0, 500)}`)
    err.status = res.status
    throw err
  }

  const raw = await res.text()
  let content = ''
  let reasoning = ''
  const toolCalls = [] // { index, id, name, args }
  let finishReason = null
  let usage = null

  for (const line of raw.split('\n')) {
    const trimmed = line.trim()
    if (!trimmed.startsWith('data:')) continue
    const payload = trimmed.slice(5).trim()
    if (payload === '[DONE]') continue
    let obj
    try {
      obj = JSON.parse(payload)
    } catch {
      continue
    }
    if (obj.usage) usage = obj.usage
    const choice = obj.choices?.[0]
    if (!choice) continue
    if (choice.finish_reason) finishReason = choice.finish_reason
    const delta = choice.delta
    if (!delta) continue
    if (typeof delta.content === 'string') content += delta.content
    if (typeof delta.reasoning_content === 'string') reasoning += delta.reasoning_content
    if (Array.isArray(delta.tool_calls)) {
      for (const tc of delta.tool_calls) {
        const idx = typeof tc.index === 'number' ? tc.index : toolCalls.length
        if (!toolCalls[idx]) toolCalls[idx] = { index: idx, id: '', name: '', args: '' }
        const slot = toolCalls[idx]
        // 只接受非空覆盖（插件实测坑：空 function.name 会清空已解析的名字）
        if (typeof tc.id === 'string' && tc.id.length > 0) slot.id = tc.id
        const fn = tc.function
        if (fn) {
          if (typeof fn.name === 'string' && fn.name.length > 0) slot.name = fn.name
          if (typeof fn.arguments === 'string') slot.args += fn.arguments
        }
      }
    }
  }

  return {
    content,
    reasoning,
    toolCalls: toolCalls.filter(Boolean).filter((t) => t.name.length > 0),
    finishReason: finishReason ?? (toolCalls.length > 0 ? 'tool_calls' : 'stop'),
    usage,
    account: account.nickname,
  }
}

function json(res, status, obj) {
  const body = JSON.stringify(obj)
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': Buffer.byteLength(body) })
  res.end(body)
}

/** 转发 embeddings 到上游（非流式、原样透传）。 */
async function callEmbeddings({ model, input }) {
  const account = pickAccount()
  if (!account) throw Object.assign(new Error('没有可用的 WorkBuddy 账号'), { status: 503 })
  const credential = account.c
  const target = loginTarget(credential.domain)
  const res = await fetch(`${target.chatBase}/v2/embeddings`, {
    method: 'POST',
    headers: chatHeaders(credential),
    body: JSON.stringify({ model, input }),
  })
  const text = await res.text()
  if (!res.ok) {
    const err = new Error(`upstream ${res.status}: ${text.slice(0, 400)}`)
    err.status = res.status
    throw err
  }
  return JSON.parse(text)
}

const server = createServer(async (req, res) => {
  try {
    if (req.method === 'GET' && req.url === '/v1/models') {
      return json(res, 200, {
        object: 'list',
        data: MODELS.map((id) => ({ id, object: 'model', created: 0, owned_by: 'workbuddy-direct' })),
      })
    }

    if (req.method === 'POST' && req.url === '/v1/embeddings') {
      let bodyText = ''
      for await (const chunk of req) bodyText += chunk
      const input = JSON.parse(bodyText || '{}')
      const out = await callEmbeddings({
        model: input.model || 'bge-m3',
        input: Array.isArray(input.input) ? input.input : [input.input],
      })
      // 原样透传（已是 OpenAI 格式：{data:[{embedding:[...]}], usage}）
      return json(res, 200, out)
    }

    if (req.method === 'POST' && req.url === '/v1/chat/completions') {
      let bodyText = ''
      for await (const chunk of req) bodyText += chunk
      const input = JSON.parse(bodyText || '{}')
      const messages = Array.isArray(input.messages) ? input.messages : []
      const model = input.model || 'glm-5.3-flash'

      const out = await callUpstream({
        model,
        messages,
        tools: input.tools,
        temperature: input.temperature,
        maxTokens: input.max_tokens,
      })

      const message = {
        role: 'assistant',
        content: out.content.length > 0 ? out.content : null,
        ...(out.reasoning.length > 0 ? { reasoning_content: out.reasoning } : {}),
        ...(out.toolCalls.length > 0
          ? {
              tool_calls: out.toolCalls.map((t) => ({
                id: t.id || `call_${crypto.randomUUID()}`,
                type: 'function',
                function: { name: t.name, arguments: t.args || '{}' },
              })),
            }
          : {}),
      }

      return json(res, 200, {
        id: `chatcmpl-${crypto.randomUUID()}`,
        object: 'chat.completion',
        created: Math.floor(Date.now() / 1000),
        model,
        choices: [{ index: 0, message, finish_reason: out.finishReason }],
        usage: out.usage ?? { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 },
        // 非标准字段：便于 goto 侧观测实际用的账号
        'x-goto-account': out.account,
      })
    }

    return json(res, 404, { error: { message: `not found: ${req.method} ${req.url}` } })
  } catch (e) {
    const status = typeof e?.status === 'number' ? e.status : 500
    return json(res, status, { error: { message: String(e?.message ?? e) } })
  }
})

server.listen(PORT, '127.0.0.1', () => {
  console.log(`[wb-proxy] goto ← WorkBuddy 直连适配器已就绪 http://127.0.0.1:${PORT}/v1`)
  console.log(`[wb-proxy] 模型: ${MODELS.join(', ')}`)
})
