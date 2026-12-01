/**
 * goto 直连 WorkBuddy 上游（绕过插件网关的分发 key 校验）。
 *
 * 复用插件的调用路径（lib/workbuddy-api.js + workbuddy-client.js 的实证结论）：
 *   POST {chatBase}/v2/chat/completions   （OpenAI 格式）
 *   chatBase: cn → https://copilot.tencent.com / global → https://www.workbuddy.ai
 *   凭据: accounts.db 里的明文 accessToken / uid / enterpriseId / domain
 *
 * 用法：node wb-direct.mjs "你的问题"
 */

import { DatabaseSync } from 'node:sqlite'

const DB = 'C:/Users/Vens_/.dsh/dsh-workbuddy/accounts.db'
const LOGIN_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) WorkBuddy/5.6.0 Chrome/120.0.0.0 Electron/28.0.0 Safari/537.36'

function loginTarget(domain) {
  const lowered = String(domain ?? '').trim().toLowerCase()
  const global = lowered === 'workbuddy.ai' || lowered.endsWith('.workbuddy.ai')
  if (global) return { base: 'https://www.workbuddy.ai', chatBase: 'https://www.workbuddy.ai' }
  return { base: 'https://www.workbuddy.cn', chatBase: 'https://copilot.tencent.com' }
}

function pickAccount() {
  const db = new DatabaseSync(DB, { readOnly: true })
  const rows = db.prepare('SELECT id, nickname, enabled, credential FROM accounts WHERE enabled = 1').all()
  db.close()
  const accounts = rows.map((r) => {
    let c = {}
    try {
      c = JSON.parse(r.credential)
    } catch {
      /* ignore */
    }
    return { id: r.id, nickname: r.nickname, c }
  })
  return accounts.find((a) => typeof a.c?.accessToken === 'string' && a.c.accessToken.length > 0) ?? null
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

export async function chat({ prompt, model = 'glm-5.3-flash', maxTokens = 256 }) {
  const account = pickAccount()
  if (!account) throw new Error('没有可用的 WorkBuddy 账号')
  const credential = account.c
  const target = loginTarget(credential.domain)
  const url = `${target.chatBase}/v2/chat/completions`
  // 上游只支持流式（实测：非流式返回 code 11101 "Non-stream chat request is currently not supported"）
  const body = {
    model,
    messages: [{ role: 'user', content: prompt }],
    stream: true,
    max_tokens: maxTokens,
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
    return { status: res.status, ok: false, account: account.nickname, url, text: '', error: text.slice(0, 800) }
  }
  // 解析 SSE
  const raw = await res.text()
  let content = ''
  let reasoning = ''
  let chunks = 0
  for (const line of raw.split('\n')) {
    const trimmed = line.trim()
    if (!trimmed.startsWith('data:')) continue
    const payload = trimmed.slice(5).trim()
    if (payload === '[DONE]') continue
    try {
      const obj = JSON.parse(payload)
      const delta = obj.choices?.[0]?.delta
      if (typeof delta?.content === 'string') content += delta.content
      if (typeof delta?.reasoning_content === 'string') reasoning += delta.reasoning_content
      chunks += 1
    } catch {
      /* 忽略非 JSON 行 */
    }
  }
  return {
    status: res.status,
    ok: true,
    account: account.nickname,
    url,
    text: content,
    reasoning,
    chunks,
    rawLen: raw.length,
  }
}

// CLI
if (import.meta.url === `file://${process.argv[1]?.replace(/\\/g, '/')}`) {
  const prompt = process.argv[2] ?? '说“你好”两个字'
  const r = await chat({ prompt })
  console.log('status:', r.status, 'account:', r.account)
  console.log('url:', r.url)
  console.log('body:', r.body.slice(0, 1200))
}
