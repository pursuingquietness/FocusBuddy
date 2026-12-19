// Explicit local-only test fixture. It never uses a real model or migrates the formal schema.
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import net from 'node:net'
import { fileURLToPath } from 'node:url'
import { randomUUID, timingSafeEqual } from 'node:crypto'
import { spawn, spawnSync } from 'node:child_process'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const PRIVATE = path.join(ROOT, '.local/focusbuddy-demo.json')
const PORT = 8129
const pause = ms => new Promise(resolve => setTimeout(resolve, ms))

export function loadDatabaseSettings(root = ROOT) {
  const settings = {}
  const file = path.join(root, 'server/config/application-local.yml')
  let inside = false, indent = 0
  for (const line of fs.existsSync(file) ? fs.readFileSync(file, 'utf8').split(/\r?\n/) : []) {
    const text = line.trim()
    if (text === 'datasource:') { inside = true; indent = line.length - line.trimStart().length; continue }
    if (!inside || !text || text.startsWith('#')) continue
    if (line.length - line.trimStart().length <= indent) break
    const entry = text.match(/^(url|username|password):\s*(.*)$/)
    if (entry) {
      let value = entry[2].replace(/^["']|["']$/g, '')
      const env = value.match(/^\$\{([^:}]+)(?::(.*))?\}$/)
      if (env) value = process.env[env[1]] ?? env[2] ?? ''
      settings[entry[1]] = value
    }
  }
  settings.url = process.env.PGVECTOR_URL || settings.url || 'jdbc:postgresql://127.0.0.1:5432/sharkat'
  settings.username = process.env.PGVECTOR_USERNAME || settings.username
  settings.password = process.env.PGVECTOR_PASSWORD || settings.password
  if (settings.url !== 'jdbc:postgresql://127.0.0.1:5432/sharkat' || !settings.username || !settings.password) throw new Error('BLOCKED: expected local sharkat database and configured credentials; no migrations attempted')
  return settings
}

export function fakeMessage(body) {
  const messages = body.input?.messages || []
  const text = message => typeof message?.content === 'string' ? message.content : (message?.content || []).map(item => item.text || '').join('')
  const input = text([...messages].reverse().find(message => message.role === 'user'))
  if (messages.some(message => message.role === 'system' && text(message).includes('suggestedFirstStep'))) {
    return { role: 'assistant', content: JSON.stringify({ title: '准备论文分享', steps: ['打开论文摘要', '写下一条问题'], stepEstimatedMinutes: [2, 3], suggestedFirstStep: '打开论文摘要', suggestedTimeboxSeconds: 120, reason: '【受控假模型】只验证业务流程，先从一个具体动作开始。', evidenceRecordIds: [] }) }
  }
  const tool = messages.at(-1)
  if (tool?.role === 'tool') {
    const result = JSON.parse(text(tool))
    const records = result.records || []
    return { role: 'assistant', content: JSON.stringify({ reply: input.includes('安全渲染') ? '【受控假模型】<img src=x onerror="window.__unsafeExecuted=true"> 应显示为普通文字。' : '【受控假模型】已读取真实业务结果；请分别查看工具与已验证事实。', evidence_record_ids: records.map(record => record.event_id), evidence_claims: records.map(record => ({ event_id: record.event_id, task_id: String(record.task_id), reported_started: record.reported_started })) }) }
  }
  const create = /创建|拆解/.test(input), history = /历史/.test(input), preference = /偏好|回复风格/.test(input)
  const name = create ? 'create_micro_task' : history ? 'get_recent_task_records' : preference ? 'get_user_preferences' : 'get_task_status'
  const args = create ? { title: '准备论文分享', category: 'general', steps: ['打开论文摘要', '写下一条问题'], stepEstimatedMinutes: [2, 3] } : history ? { category: input.includes('study') ? 'study' : 'general', limit: 5 } : preference ? {} : { taskId: Number(input.match(/任务\s*#?\s*(\d+)/)?.[1] || 1) }
  return { role: 'assistant', content: '', tool_calls: [{ id: randomUUID(), type: 'function', function: { name, arguments: JSON.stringify(args) } }] }
}

export async function runCleanupSteps(steps) {
  const errors = []
  for (const [label, run] of steps) {
    try { await run() } catch (failure) { errors.push(label + ': ' + failure.message) }
  }
  return errors
}

async function control(action, value) {
  const saved = JSON.parse(fs.readFileSync(PRIVATE, 'utf8'))
  const response = await fetch('http://127.0.0.1:' + PORT + '/__demo/control', { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-FocusBuddy-Demo-Token': saved.controlToken }, body: JSON.stringify({ action, value }), signal: AbortSignal.timeout(45000) })
  const data = await response.json()
  if (!response.ok) throw new Error(data.error || 'Demo control failed')
  console.log(JSON.stringify(data, null, 2))
}

async function start() {
  for (const port of [8123, 3004, PORT]) {
    const used = await new Promise(resolve => { const socket = net.connect({ host: '127.0.0.1', port }); socket.once('connect', () => { socket.destroy(); resolve(true) }); socket.once('error', () => resolve(false)) })
    if (used) throw new Error('BLOCKED: port ' + port + ' is already occupied; no existing process will be stopped')
  }
  const settings = loadDatabaseSettings()
  const windows = process.platform === 'win32'
  const defaultPgBin = windows && process.env.ProgramFiles ? path.join(process.env.ProgramFiles, 'PostgreSQL', '16', 'bin') : ''
  const pgBin = process.env.FOCUSBUDDY_PG_BIN || defaultPgBin
  const psql = pgBin ? path.join(pgBin, windows ? 'psql.exe' : 'psql') : 'psql'
  if (spawnSync(psql, ['--version'], { windowsHide: true, stdio: 'ignore' }).status !== 0) throw new Error('BLOCKED: PostgreSQL psql is unavailable; set FOCUSBUDDY_PG_BIN to the installed bin directory')
  for (const required of [path.join(ROOT, 'server/target/sharkat-ai-agent-0.5.0.jar'), path.join(ROOT, 'client/dist/index.html')]) if (!fs.existsSync(required)) throw new Error('BLOCKED: required build file missing: ' + required)
  const schema = 'focusbuddy_demo_' + randomUUID().replaceAll('-', '')
  const output = path.join(ROOT, 'tmp/run/' + schema)
  fs.mkdirSync(output, { recursive: true }); fs.mkdirSync(path.dirname(PRIVATE), { recursive: true })
  const env = { ...process.env, PGPASSWORD: settings.password, PGCLIENTENCODING: 'UTF8', PGCONNECT_TIMEOUT: '5' }
  function sql(query) {
    const result = spawnSync(psql, ['-X', '-q', '-t', '-A', '-w', '-h', '127.0.0.1', '-p', '5432', '-U', settings.username, '-d', 'sharkat', '-v', 'ON_ERROR_STOP=1', '-f', '-'], { input: query, encoding: 'utf8', env, windowsHide: true })
    if (result.status !== 0) throw new Error('Scoped PostgreSQL operation failed; credentials and SQL are not logged')
    return result.stdout.trim()
  }
  const state = { schema, output, model: 'FAKE', modelCalls: 0, realQwenCalls: 0, modelMode: 'normal', backendPid: null, frontendPid: null, userId: null, testDdl: ['V001', 'V002', 'V005', 'V006', 'V007', 'V008'], formalMigrationsExecuted: 0 }
  const token = randomUUID() + randomUUID()
  let ownedSchema = false, backend, frontend, closing = false, server, formalBefore
  function snapshot() {
    if (!ownedSchema) return { ...state }
    return { ...state, database: JSON.parse(sql(`SELECT json_build_object('tasks',(SELECT count(*) FROM ${schema}.task),'sessions',(SELECT count(*) FROM ${schema}.focus_session),'events',(SELECT count(*) FROM ${schema}.task_event),'feedback',(SELECT count(*) FROM ${schema}.task_event WHERE event_type LIKE 'USER_REPORTED_%'),'active',(SELECT count(*) FROM ${schema}.focus_session WHERE status IN ('RUNNING','PAUSED'))) `)) }
  }
  function record() { fs.writeFileSync(PRIVATE, JSON.stringify({ ...state, controlToken: token, closed: closing }, null, 2), { mode: 0o600 }); fs.writeFileSync(path.join(output, 'state.json'), JSON.stringify(snapshot(), null, 2)) }
  function formalFingerprint() {
    return Object.fromEntries(['app_user', 'task', 'task_step', 'focus_session', 'task_event', 'user_preference'].map(table => [table, sql(`SELECT count(*) || ':' || md5(coalesce(string_agg(md5(row_to_json(t)::text),'' ORDER BY id),'')) FROM focusbuddy.${table} t`)]))
  }
  async function stopBackend() { if (backend && backend.exitCode === null) { const child = backend; child.kill(); await Promise.race([new Promise(resolve => child.once('exit', resolve)), pause(5000)]) }; backend = undefined; state.backendPid = null }
  async function startBackend() {
    if (backend?.exitCode === null) return
    const childEnv = { ...process.env, FOCUSBUDDY_DEV_USER_ID: String(state.userId), FOCUSBUDDY_EXPIRY_ENABLED: 'true', FOCUSBUDDY_SCHEDULE_QWEN_ENABLED: 'false', DASHSCOPE_API_KEY: 'owned-fake-no-real-key' }
    let launchError
    backend = spawn('java', ['-Xmx512m', '-jar', path.join(ROOT, 'server/target/sharkat-ai-agent-0.5.0.jar'), '--spring.profiles.active=local,focusbuddy-dev', '--focusbuddy.database.schema=' + schema, '--focusbuddy.expiry.fixed-delay-ms=1000', '--focusbuddy.expiry.initial-delay-ms=1000', '--spring.ai.dashscope.base-url=http://127.0.0.1:' + PORT, '--spring.ai.dashscope.chat.base-url=http://127.0.0.1:' + PORT, '--spring.ai.dashscope.api-key=owned-fake-no-real-key', '--spring.ai.dashscope.chat.api-key=owned-fake-no-real-key'], { cwd: path.join(ROOT, 'server'), env: childEnv, windowsHide: true, stdio: ['ignore', fs.openSync(path.join(output, 'backend.log'), 'a'), 'ignore'] })
    backend.on('error', failure => { launchError = failure.code || 'spawn failed' })
    state.backendPid = backend.pid
    for (let attempt = 0; attempt < 60; attempt++) {
      if (closing) return
      if (launchError) throw new Error('Backend spawn failed: ' + launchError)
      if (backend.exitCode !== null) throw new Error('Backend exited; inspect owned backend.log')
      try { const response = await fetch('http://127.0.0.1:8123/api/focusbuddy/me'); if (response.ok && (await response.json()).id === state.userId) return } catch {}
      await pause(500)
    }
    throw new Error('Backend readiness timeout')
  }
  async function cleanup() {
    if (closing) return
    closing = true
    const errors = await runCleanupSteps([
      ['stop-backend', async () => { await stopBackend() }],
      ['stop-frontend', async () => { if (frontend?.exitCode === null) { frontend.kill(); await pause(500) } }],
      ['read-final-fixture-counts', async () => { if (ownedSchema) state.finalDatabase = snapshot().database }],
      ['drop-owned-schema', async () => {
        if (!ownedSchema) return
        if (!/^focusbuddy_demo_[0-9a-f]{32}$/.test(schema)) throw new Error('Unsafe cleanup rejected')
        sql('DROP SCHEMA ' + schema + ' CASCADE'); ownedSchema = false
        state.schemaRemoved = sql("SELECT count(*) FROM pg_namespace WHERE nspname='" + schema + "'") === '0'
      }],
      ['check-formal-records', async () => {
        if (!formalBefore) return
        state.formalRowsPreserved = JSON.stringify(formalBefore) === JSON.stringify(formalFingerprint())
        if (!state.formalRowsPreserved) throw new Error('Formal record fingerprint changed')
      }]
    ])
    if (errors.length) state.cleanupErrors = errors
    try {
      fs.writeFileSync(PRIVATE, JSON.stringify({ ...state, controlToken: token, closed: true }, null, 2), { mode: 0o600 })
      fs.writeFileSync(path.join(output, 'state.json'), JSON.stringify(state, null, 2))
    } finally {
      server?.close()
      console.log('Demo closed; owned schema removed=' + state.schemaRemoved + ', formal rows preserved=' + state.formalRowsPreserved)
      process.exit(errors.length || state.startError ? 1 : 0)
    }
  }
  // Install before creating the demo schema or starting child processes.
  process.on('SIGINT', cleanup); process.on('SIGTERM', cleanup)
  try {
    if (sql('SELECT current_database()') !== 'sharkat') throw new Error('Unexpected database target')
    formalBefore = formalFingerprint()
    for (const file of ['V001__create_core_tables.sql', 'V002__create_user_preference.sql', 'V005__task_deadlines.sql', 'V006__persistent_task_order.sql', 'V007__daily_schedule.sql', 'V008__schedule_reminders.sql']) { sql(fs.readFileSync(path.join(ROOT, 'server/src/main/resources/db/focusbuddy', file), 'utf8').replaceAll('focusbuddy', schema)); ownedSchema = true }
    state.userId = Number(sql(`INSERT INTO ${schema}.app_user(display_name) VALUES ('Local Demo - FAKE model') RETURNING id`))
    server = http.createServer(async (req, res) => {
      const send = (value, status = 200) => { res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); res.end(JSON.stringify(value)) }
      if (req.headers.origin || req.headers.host !== '127.0.0.1:' + PORT) return send({ error: 'Local server requests only' }, 403)
      let raw = ''
      try {
        for await (const chunk of req) { raw += chunk; if (raw.length > 65536) return send({ error: 'Input too large' }, 413) }
        if (req.url === '/__demo/control' && req.method === 'POST') {
          const supplied = Buffer.from(req.headers['x-focusbuddy-demo-token'] || ''), expected = Buffer.from(token)
          if (supplied.length !== expected.length || !timingSafeEqual(supplied, expected)) return send({ error: 'Control denied' }, 403)
          const { action, value } = JSON.parse(raw)
          if (action === 'status') return send(snapshot())
          if (action === 'model' && ['normal', 'failure', 'empty'].includes(value)) state.modelMode = value
          else if (action === 'backend-stop') await stopBackend()
          else if (action === 'backend-start') await startBackend()
          else if (action === 'stop') { send({ stopping: true }); void cleanup(); return }
          else return send({ error: 'Unsupported control action' }, 400)
          record(); return send(snapshot())
        }
        if (req.method !== 'POST' || !/^\/api\/v1\/services\/aigc\/(text|multimodal)-generation\/generation$/.test(req.url)) return send({ error: 'Not found' }, 404)
        state.modelCalls++
        if (state.modelMode === 'failure') { record(); return send({ code: 'InvalidApiKey', message: 'owned fake provider failure' }, 500) }
        const message = state.modelMode === 'empty' ? { role: 'assistant', content: '' } : fakeMessage(JSON.parse(raw))
        const reply = (message, reason) => ({ request_id: 'owned-fake', output: { choices: [{ finish_reason: reason, message }] },
          usage: { input_tokens: 10, output_tokens: 10 } })
        record()
        if (req.headers['x-dashscope-sse'] !== 'enable') return send(reply(message, message.tool_calls ? 'tool_calls' : 'stop'))
        res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8' })
        const frame = (message, reason) => res.write('data: ' + JSON.stringify(reply(message, reason)) + '\n\n')
        if (message.tool_calls) {
          frame({ ...message, tool_calls: message.tool_calls.map((call, index) => ({ ...call, index })) }, 'tool_calls')
        } else {
          const chars = [...message.content]
          const middle = Math.ceil(chars.length / 2)
          frame({ ...message, content: chars.slice(0, middle).join('') }, 'null')
          await pause(300)
          if (res.destroyed) return
          frame({ ...message, content: chars.slice(middle).join('') }, 'stop')
        }
        res.end('data: [DONE]\n\n')
      } catch { send({ error: 'Invalid local fixture request' }, 400) }
    })
    await new Promise((resolve, reject) => { server.once('error', reject); server.listen(PORT, '127.0.0.1', resolve) })
    if (closing) return
    record()
    await startBackend()
    if (closing) return
    let frontendError
    frontend = spawn(process.execPath, [path.join(ROOT, 'client/node_modules/vite/bin/vite.js'), 'preview', '--host', '127.0.0.1', '--port', '3004', '--strictPort'], { cwd: path.join(ROOT, 'client'), windowsHide: true, stdio: ['ignore', fs.openSync(path.join(output, 'frontend.log'), 'w'), 'ignore'] })
    frontend.on('error', failure => { frontendError = failure.code || 'spawn failed' })
    state.frontendPid = frontend.pid
    for (let attempt = 0; attempt < 40; attempt++) { if (frontendError) throw new Error('Frontend spawn failed: ' + frontendError); if (frontend.exitCode !== null) throw new Error('Frontend preview exited'); try { if ((await fetch('http://127.0.0.1:3004/api/health')).ok) break } catch {}; if (attempt === 39) throw new Error('Frontend proxy not ready'); await pause(250) }
    state.ready = true; record()
    console.log('FAKE model + real PostgreSQL owned schema + built frontend: http://127.0.0.1:3004/focusbuddy')
    console.log('Stop with node scripts/focusbuddy-demo.mjs stop ; evidence: ' + path.relative(ROOT, output))
  } catch (failure) { state.startError = failure.message; console.error(failure.message); await cleanup() }
}

async function main() {
  const [action = '--help', value] = process.argv.slice(2)
  if (['--help', 'help'].includes(action)) { console.log('Local FocusBuddy demo: FAKE model, real PostgreSQL random schema, built dist preview.\nCommands: start | status | model normal|failure|empty | backend-stop | backend-start | stop\nRequires running local PostgreSQL, psql and built Java JAR/dist. No formal migrations or real Qwen calls.'); return }
  if (action === 'start') return start()
  if (['status', 'model', 'backend-stop', 'backend-start', 'stop'].includes(action)) return control(action, value)
  throw new Error('Unknown command; use --help')
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main().catch(failure => { console.error(failure.message); process.exitCode = 1 })
