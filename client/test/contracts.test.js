import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { parse } from 'vue/compiler-sfc'
import { createFocusBuddyApi, transport } from '../src/api/focusbuddy.js'
import vite from '../vite.config.js'

const root = new URL('../../', import.meta.url)
const read = path => readFileSync(new URL(path, root), 'utf8')
const java = 'server/src/main/java/com/sharkat/aiagent/focusbuddy/'
const db = 'server/src/main/resources/db/focusbuddy/'
function files(dir, pattern) {
  const paths = readdirSync(new URL(dir, root), { recursive: true })
    .filter(name => pattern.test(name)).map(name => dir + name.replaceAll('\\', '/'))
  assert.ok(paths.length, 'No inputs in ' + dir)
  return paths
}

// Source checks follow the project's Java record and direct import conventions.
function javaChecks(path, source) {
  const errors = []
  const code = source.replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, '')
  for (const [, name] of code.matchAll(/\bimport\s+(?:static\s+)?([\w.*]+)\s*;/g)) {
    if (name === 'java.sql.SQLException') continue
    if (path === java + 'controller/AccountController.java' &&
        /^com\.sharkat\.aiagent\.focusbuddy\.repository\.(Auth|WeChat)Repository$/.test(name)) continue
    if (/^(com\.sharkat\.aiagent\.focusbuddy\.repository|org\.springframework\.jdbc|java\.sql|javax\.sql)\./.test(name))
      errors.push('direct persistence import ' + name)
  }
  if (path.endsWith('Request.java')) {
    for (const [, fields] of code.matchAll(/\brecord\s+\w+\s*\(([^)]*)\)/g)) {
      if (/\b(user_?id|created_?at|updated_?at|version)\b/i.test(fields)) errors.push('server-owned request field')
    }
  }
  return errors
}

function webChecks(path, source) {
  const errors = []
  if (path.endsWith('.vue')) {
    const { descriptor, errors: syntax } = parse(source, { filename: path })
    assert.equal(syntax.length, 0, path)
    function visit(node) {
      if (node.props?.some(prop => prop.type === 7 && (prop.name === 'html' || prop.arg?.content === 'innerHTML')))
        errors.push('raw HTML binding')
      node.children?.forEach(visit)
    }
    if (descriptor.template) visit(descriptor.template.ast)
  }
  if (/\binnerHTML\s*=|\.insertAdjacentHTML\s*\(/.test(source)) errors.push('raw HTML write')
  if (/\bVITE_\w*(?:SECRET|PASSWORD|PRIVATE_KEY|API_KEY|TOKEN)\b/i.test(source)) errors.push('public credential variable')
  return errors
}

function sqlChecks(path, source) {
  const errors = []
  const sql = source.replace(/\/\*[\s\S]*?\*\/|--[^\n]*/g, '').replaceAll('"', '')
    .replace(/\s+/g, ' ').replace(/\s*([(),;])\s*/g, '$1')
    .replace(/'[^']*'|[A-Z]+/g, word => word.startsWith("'") ? word : word.toLowerCase())
  if (/\bvector_store\b/.test(sql)) errors.push('protected vector table')
  if (/\balter (database|role|user|system)\b[^;]*\bsearch_path\b/.test(sql)) errors.push('persistent search_path')
  if (path.endsWith('V001__create_core_tables.sql')) {
    if (!/create unique index uq_focus_session_user_active on focusbuddy\.focus_session\(user_id\)where status in\('RUNNING','PAUSED'\);/.test(sql))
      errors.push('active session uniqueness')
    for (const key of ['client_request_id', 'start_request_id']) {
      if (!sql.includes('unique(user_id,' + key + ')')) errors.push('user-scoped ' + key)
    }
  }
  if (/\bdrop (?:index|constraint)\b[^;]*\b(uq_focus_session_user_active|uq_task_request|uq_focus_session_start_request)\b/.test(sql))
    errors.push('removed uniqueness')
  return errors
}

const core = db + 'V001__create_core_tables.sql'
test('project boundaries across Java, Vue and migrations', () => {
  const problems = []
  function check(paths, lint) {
    for (const path of paths) for (const message of lint(path, read(path))) problems.push(path + ': ' + message)
  }
  for (const dir of ['controller/', 'tool/', 'dto/']) check(files(java + dir, /\.java$/), javaChecks)
  check(files('client/src/', /\.(vue|m?js|ts)$/), webChecks)
  const migrations = files(db, /\.sql$/)
  assert.ok(migrations.includes(core))
  check(migrations, sqlChecks)
  assert.deepEqual(problems, [])
})

function contrast(css, first, second) {
  function luminance(name) {
    const hex = css.match(new RegExp('--fb-' + name + ':\\s*#([\\da-f]{6})\\s*;', 'i'))?.[1]
    assert.ok(hex, 'Missing solid color ' + name)
    const linear = hex.match(/../g).map(pair => parseInt(pair, 16) / 255)
      .map(c => c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4)
    return linear[0] * 0.2126 + linear[1] * 0.7152 + linear[2] * 0.0722
  }
  const a = luminance(first), b = luminance(second)
  return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05)
}
const css = read('client/src/styles/base.css')
test('normal text contrast on page, sidebar and primary button', () => {
  for (const fg of ['text', 'text-muted']) for (const bg of ['bg', 'sidebar-bg'])
    assert.ok(contrast(css, fg, bg) >= 4.5, fg + ' on ' + bg)
  assert.ok(contrast(css, 'primary-text', 'primary') >= 4.5)
  for (const state of ['danger', 'success', 'warning'])
    assert.ok(contrast(css, state + '-text', state + '-bg') >= 4.5, state)
})

test('boundary checks reject isolated mutations and accept nearby valid cases', () => {
  const request = java + 'dto/SessionStartRequest.java'
  const account = java + 'controller/AccountController.java'
  const repo = 'import com.sharkat.aiagent.focusbuddy.repository.AuthRepository;'
  const original = `CREATE TABLE focusbuddy.task (UNIQUE (user_id, client_request_id));
    CREATE TABLE focusbuddy.focus_session (UNIQUE (user_id, start_request_id));
    CREATE UNIQUE INDEX uq_focus_session_user_active ON focusbuddy.focus_session (user_id)
    WHERE status IN ('RUNNING', 'PAUSED');`
  assert.deepEqual(javaChecks(account, 'import java.sql.SQLException;'), [])
  for (const [lint, path, clean, bad, reason] of [
    [javaChecks, request, read(request), read(request).replace('Long stepId', 'Long userId'), 'server-owned request field'],
    [javaChecks, account, repo, repo.replace('Auth', 'Task'), 'direct persistence import com.sharkat.aiagent.focusbuddy.repository.TaskRepository'],
    [webChecks, 'Test.vue', '<template>{{ reply }}</template>', '<template><div v-html="reply"/></template>', 'raw HTML binding'],
    [webChecks, 'test.js', 'el.textContent = text', 'el.innerHTML = text', 'raw HTML write'],
    [webChecks, 'test.js', 'import.meta.env.VITE_API_BASE_URL', 'import.meta.env.VITE_API_KEY', 'public credential variable'],
    [sqlChecks, core, original, original.replace("('RUNNING', 'PAUSED')", "('RUNNING')"), 'active session uniqueness'],
    ...['client_request_id', 'start_request_id'].map(key => [sqlChecks, core, original,
      original.replace('UNIQUE (user_id, ' + key, 'UNIQUE (' + key), 'user-scoped ' + key]),
    [sqlChecks, 'next.sql', '-- public.vector_store', 'DROP TABLE public.vector_store;', 'protected vector table'],
    [sqlChecks, 'next.sql', 'SET LOCAL search_path = pg_catalog;', 'ALTER ROLE app SET search_path = public;', 'persistent search_path'],
    [sqlChecks, 'next.sql', 'DROP INDEX unrelated;', 'DROP INDEX focusbuddy.uq_focus_session_user_active;', 'removed uniqueness']
  ]) {
    assert.deepEqual(lint(path, clean), [], reason)
    assert.deepEqual(lint(path, bad), [reason])
  }
  assert.ok(contrast(css.replace(/--fb-text-muted:[^;]+;/, '--fb-text-muted: #eeeeee;'), 'text-muted', 'bg') < 4.5)
})

// Only literal Spring mappings plus the suggestion job controller's PATH constant.
// Exercise the real client serializer without starting HTTP or invoking a model.
function springRoutes() {
  const routes = new Set()
  for (const path of files(java + 'controller/', /Controller\.java$/)) {
    const source = read(path)
    const code = source.replace('value = TaskSuggestionJobController.PATH',
      () => 'value = ' + source.match(/String PATH\s*=\s*("[^"]+")/)[1])
    const base = code.match(/@RequestMapping\(\s*(?:value\s*=\s*)?"([^"]+)"/)?.[1]
    if (!base) continue
    for (const [, method, args] of code.matchAll(/@(Get|Post|Put|Delete)Mapping\b(?:\(([^)]*)\))?/g)) {
      const suffix = args?.match(/"([^"]+)"/)?.[1] ?? ''
      routes.add(method.toUpperCase() + ' ' + (base + suffix).replace(/\{[^}]+\}/g, '{}'))
    }
  }
  return routes
}

test('client operations match Spring methods, paths and request headers', async () => {
  assert.match(read('server/src/main/resources/application.yml'), /^\s*context-path:\s*\/api\s*$/m)
  assert.equal(transport.defaults.baseURL, '/api')
  assert.ok(vite.server.proxy['/api'])
  const routes = springRoutes()
  const calls = []
  const request = Object.fromEntries(['get', 'post', 'put', 'delete'].map(method => [
    method, async (url, ...args) => {
      calls.push({ method, url, headers: args.at(-1)?.headers ?? {} })
      return { status: 204, data: {} }
    }
  ]))
  const api = createFocusBuddyApi(request)
  const key = '00000000-0000-4000-8000-000000000001'
  const date = '2035-01-01'
  const cases = {
    getMe: [], getEvent: [1], getStatistics: [{}], listPreferences: [],
    setDeadlineOrder: ['task', 'asc'], setOrderMode: ['task', 'manual'], setReplyStyle: ['简短'], deleteReplyStyle: [],
    listTasks: [], getTask: [1], createTask: [{}, key], reorderTasks: [{}], getStepOrder: [1],
    reorderSteps: [1, {}], setDeadline: [1, 2, null], completeStep: [1, 2], completeTask: [1], cancelTask: [1],
    startSession: [1, {}, key], getActiveSession: [], getSession: [1], changeSession: [1, 'pause'],
    reportFeedback: [1, {}, { requestId: key }], getFeedbackRequest: [1, key], listFeedback: [1],
    suggest: ['x'], submitSuggestionJob: ['x', key], getSuggestionJob: [key],
    chat: [{ message: 'x' }, { requestId: key }], getChatJob: [key],
    getSchedule: [date, 'UTC'], getScheduleReminders: [], setScheduleReminderLead: [5],
    changeScheduleReminder: [1, {}], changeSchedule: [date, {}], submitScheduleGeneration: [date, {}, key],
    getScheduleGeneration: [key], setScheduleEstimate: [date, 'UTC', {}],
    getTodayPlan: [date, 'UTC'], generateTodayPlan: [date, {}, key],
    adjustTodayPlan: [date, {}, key], reorderTodayPlan: [date, {}],
    confirmTodayPlan: [date, {}, key], discardTodayPlan: [date, {}],
    setTodayPlanEstimate: [date, 'UTC', {}]
  }
  assert.deepEqual(Object.keys(api).sort(), [...Object.keys(cases), 'chatStream'].sort())
  assert.ok(routes.has('POST /focusbuddy/chat/stream')) // fetch tested in focusbuddyApi.test.js
  const keyed = ['createTask', 'startSession', 'reportFeedback', 'submitSuggestionJob', 'chat', 'submitScheduleGeneration',
    'generateTodayPlan', 'adjustTodayPlan', 'confirmTodayPlan']
  for (const [name, args] of [...Object.entries(cases), ['setDeadline', [1, null, null]],
    ...['resume', 'end', 'cancel'].map(action => ['changeSession', [1, action]])]) {
    calls.length = 0
    await api[name](...args)
    assert.equal(calls.length, 1, name)
    const { method, url, headers } = calls[0]
    const route = method.toUpperCase() + ' ' + url.split('/').map(part =>
      [key, date, '1', '2'].includes(part) ? '{}' : part).join('/')
    assert.ok(routes.has(route), name + ' missing Spring mapping for ' + route)
    assert.equal(headers['Idempotency-Key'], keyed.includes(name) ? key : undefined, name)
    if (name !== 'createTask') assert.equal(headers['FocusBuddy-Task-Confirmation'], undefined, name)
  }
})
