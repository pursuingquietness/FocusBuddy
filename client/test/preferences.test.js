import { test } from 'node:test'
import assert from 'node:assert/strict'
import * as constants from '../src/constants/focusbuddy.js'
import { createFocusBuddyApi } from '../src/api/focusbuddy.js'

test('preference API sends only the supported reply_style and USER source; delete has one key and no body', async () => {
  const calls = []
  const request = { get: async (...args) => { calls.push(['get',...args]); return { data: [] } }, put: async (...args) => { calls.push(['put',...args]); return { data: { key: 'reply_style', value: '详细', source: 'USER' } } }, delete: async (...args) => { calls.push(['delete',...args]); return { status: 204 } } }
  const api = createFocusBuddyApi(request), signal = new AbortController().signal
  assert.deepEqual(await api.listPreferences({ signal }), [])
  await api.setReplyStyle('详细', { signal })
  await api.deleteReplyStyle({ signal })
  assert.deepEqual(calls, [['get','/focusbuddy/preferences',{signal}], ['put','/focusbuddy/preferences',{key:'reply_style',value:'详细',source:'USER'},{signal}], ['delete','/focusbuddy/preferences',{signal,params:{key:'reply_style'}}]])
  await assert.rejects(async () => api.setReplyStyle('future value'), /./)
  assert.equal(calls.length, 3)
})

test('a non-204 delete response cannot be reported as a cleared preference', async () => {
  const api = createFocusBuddyApi({ delete: async () => ({ status: 200, data: {} }) })
  await assert.rejects(async () => api.deleteReplyStyle(), error => error.code === 'INVALID_PREFERENCE_RESPONSE')
})

test('preference projection distinguishes real absence, supported values and unrelated legacy keys', () => {
  assert.equal(constants.replyStyleValue([]), null)
  assert.equal(constants.replyStyleValue([{key:'reply_style',value:'简短',source:'USER'}]), '简短')
  assert.equal(constants.replyStyleValue([{key:'legacy_key',value:'old explicit value',source:'USER'},{key:'reply_style',value:'详细',source:'USER'}]), '详细')
  for(const data of [null, {}, [{key:'reply_style',value:'other',source:'USER'}], [{key:'reply_style',value:'简短',source:'MODEL'}], [{key:'reply_style',value:'简短',source:'USER'},{key:'reply_style',value:'详细',source:'USER'}]]) assert.throws(()=>constants.replyStyleValue(data), error=>error.code==='INVALID_PREFERENCE_RESPONSE')
})

import { LOCAL_OPTIONS } from '../src/composables/localOptions.js'
import { DRAFT_SHELF } from '../src/composables/draftShelf.js'
import { SCHEDULE_REMINDERS } from '../src/composables/useScheduleReminders.js'
import fs from 'node:fs'
import { registerHooks } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { createRenderer, h, nextTick } from 'vue'
import api from '../src/api/focusbuddy.js'
registerHooks({ load(url, context, next) {
  if(!url.endsWith('.vue')) return next(url,context)
  const { descriptor } = parse(fs.readFileSync(new URL(url),'utf8'), {filename:url})
  return { format:'module',source:compileScript(descriptor,{id:url,inlineTemplate:true,templateOptions:{compilerOptions:{hoistStatic:false}}}).content,shortCircuit:true }
} })
const Preferences = (await import('../src/views/focusbuddy/Preferences.vue')).default
const element = (tag,text='') => ({tag,tagName:tag.toUpperCase(),text,value:'',children:[],props:{},parent:null,addEventListener(){},removeEventListener(){}})
const renderer=createRenderer({
  createElement: tag=>element(tag),createText:text=>element('text',text),createComment:text=>element('comment',text),
  setText:(el,text)=>{el.text=text},setElementText:(el,text)=>{el.text=text;el.children=[]},parentNode:el=>el.parent,nextSibling:el=>el.parent?.children[el.parent.children.indexOf(el)+1]||null,
  insert(el,parent,anchor){if(el.parent)el.parent.children.splice(el.parent.children.indexOf(el),1);el.parent=parent;const i=anchor?parent.children.indexOf(anchor):-1;parent.children.splice(i<0?parent.children.length:i,0,el)},
  remove(el){if(el.parent)el.parent.children.splice(el.parent.children.indexOf(el),1);el.parent=null},patchProp:(el,key,before,after)=>{el.props[key]=after}
})
const flatten=el=>el.tag==='comment'?'':[el.text,...el.children.map(flatten)].join(' ')
const find=(el,predicate)=>predicate(el)?el:el.children.map(child=>find(child,predicate)).find(Boolean)
const button=(root,label)=>find(root,el=>el.tag==='button'&&flatten(el).trim()===label)
const badge=root=>flatten(find(root,el=>el.props.class==='fb-badge')).trim()
const flush=async()=>{for(let i=0;i<4;i++){await new Promise(resolve=>setImmediate(resolve));await nextTick()}}
const deferred=()=>{let resolve;const promise=new Promise(done=>{resolve=done});return {promise,resolve}}
const account={id:7,displayName:'Preference A',identityMode:'LOCAL_DEVELOPMENT'}
const preference=value=>({key:'reply_style',value,source:'USER'})
const failure=status=>Object.assign(new Error('PRIVATE'),{response:{status,data:{message:'PRIVATE'}}})
async function mountPreferences(overrides={}){
 const originals={...api},calls=[],listeners=new Map()
 globalThis.document={activeElement:null}
 globalThis.window={addEventListener:(name,fn)=>listeners.set(name,fn),removeEventListener:name=>listeners.delete(name)}
 Object.defineProperty(globalThis,'navigator',{configurable:true,value:{onLine:true}})
 Object.assign(api,{getMe:async()=>account,listPreferences:async()=>{calls.push(['get']);return [preference('简短')]},setReplyStyle:async value=>{calls.push(['put',value]);return preference(value)},deleteReplyStyle:async()=>{calls.push(['delete'])},...overrides})
 const root=element('root'),app=renderer.createApp({render:()=>h(Preferences)})
 app.provide(LOCAL_OPTIONS, { state: { minutes: 15, template: [] }, save: (...args) => calls.push(args) })
 app.provide(DRAFT_SHELF, { state: { enabled: false } })
 app.provide(SCHEDULE_REMINDERS, { state: { leadMinutes: 0, available: true } })
 app.mount(root);await flush()
 const choose=async value=>{const radio=find(root,el=>el.tag==='input'&&el.props.value===value);radio.props['onUpdate:modelValue'](value);await nextTick()}
 const submit=async()=>{const form=find(root,el=>el.tag==='form');return form.props.onSubmit({preventDefault(){}})}
 return {root,calls,listeners,choose,submit,cleanup:()=>{app.unmount();Object.assign(api,originals)}}
}

test('settings loads real preference and an empty list is unconfigured without any automatic write',async()=>{
 const f=await mountPreferences({listPreferences:async()=>[]})
 try{assert.equal(badge(f.root),'未设置');assert.match(flatten(f.root),/尚未保存/);assert.equal(f.calls.length,0)}finally{f.cleanup()}
 const second=await mountPreferences({listPreferences:async()=>[preference('详细')]})
 try{assert.match(badge(second.root),/已保存.*详细/);assert.doesNotMatch(flatten(second.root),/演示记录|预览保存偏好/)}finally{second.cleanup()}
})

test('only a successful PUT updates saved state and duplicate submissions send one write',async()=>{
 const wait=deferred();let writes=0
 const f=await mountPreferences({setReplyStyle:async()=>{writes++;return wait.promise}})
 try{
  await f.choose('详细');const pending=f.submit();await flush();await f.submit()
  assert.equal(writes,1);assert.match(badge(f.root),/简短/)
  wait.resolve(preference('详细'));await pending;await flush()
  assert.match(badge(f.root),/已保存.*详细/);assert.match(flatten(f.root),/偏好已保存/)
 }finally{f.cleanup()}
})

test('failed or unknown save retains draft, requires a real reread and does not claim persistence',async()=>{
 let writes=0
 const f=await mountPreferences({setReplyStyle:async()=>{writes++;throw failure(503)}})
 try{
  await f.choose('详细');await f.submit();await flush()
  assert.match(flatten(f.root),/结果.*确认|结果.*核对/);assert.doesNotMatch(flatten(f.root),/偏好已保存|PRIVATE/)
  await f.submit();assert.equal(writes,1)
  api.listPreferences=async()=>[preference('详细')]
  await button(f.root,'重新读取偏好').props.onClick();await flush()
  assert.match(badge(f.root),/已保存.*详细/);assert.equal(writes,1)
 }finally{f.cleanup()}
})

test('delete requires its explicit confirmation and duplicate clicks cannot send another delete',async()=>{
 const wait=deferred();let deletes=0
 const f=await mountPreferences({deleteReplyStyle:async()=>{deletes++;return wait.promise}})
 try{
  await button(f.root,'移除已保存的偏好').props.onClick();await flush();assert.equal(deletes,0)
  const confirm=button(f.root,'确认移除偏好');const request=confirm.props.onClick();await flush();await confirm.props.onClick()
  assert.equal(deletes,1);assert.match(badge(f.root),/简短/)
  wait.resolve();await request;await flush()
  assert.equal(badge(f.root),'未设置');assert.match(flatten(f.root),/偏好已移除/)
 }finally{f.cleanup()}
})

test('failed delete never pretends the preference was removed',async()=>{
 const f=await mountPreferences({deleteReplyStyle:async()=>{throw failure(503)}})
 try{await button(f.root,'移除已保存的偏好').props.onClick();await flush();await button(f.root,'确认移除偏好').props.onClick();await flush();assert.doesNotMatch(flatten(f.root),/偏好已移除/);assert.match(badge(f.root),/待核对/)}finally{f.cleanup()}
})

test('failed initial read is not empty preference and can be retried after storage recovers',async()=>{
 const f=await mountPreferences({listPreferences:async()=>{throw failure(503)}})
 try{
  assert.equal(badge(f.root),'尚未读取');assert.doesNotMatch(flatten(f.root),/偏好已保存|PRIVATE/)
  assert.equal(button(f.root,'保存偏好').props.disabled,true)
  api.listPreferences=async()=>[];await button(f.root,'重新读取偏好').props.onClick();await flush();assert.equal(badge(f.root),'未设置')
 }finally{f.cleanup()}
})

test('identity change after a write hides the former user preference rather than transferring success',async()=>{
 const wait=deferred();const f=await mountPreferences({setReplyStyle:async()=>wait.promise})
 try{
  await f.choose('详细');const pending=f.submit();await flush();api.getMe=async()=>({...account,id:8})
  wait.resolve(preference('详细'));await pending;await flush()
  assert.match(flatten(f.root),/身份已变化/);assert.doesNotMatch(badge(f.root),/已保存/);assert.doesNotMatch(flatten(f.root),/偏好已保存/)
 }finally{f.cleanup()}
})

test('leaving during a read aborts it and removes this page network listeners',async()=>{
 let signal;const wait=deferred();const f=await mountPreferences({listPreferences:async options=>{signal=options.signal;return wait.promise}})
 assert.match(flatten(f.root),/正在读取/);f.cleanup();assert.equal(signal.aborted,true);assert.equal(f.listeners.size,0)
 wait.resolve([preference('详细')]);await flush()
})

test('preferences groups sections with scope tags and anchor navigation without resetting form',async()=>{
 const f=await mountPreferences()
 try{
  for(const id of ['pref-reply-style','pref-reminders','pref-device','pref-drafts']){
   assert.ok(find(f.root,el=>el.props.id===id),'missing '+id)
   assert.ok(find(f.root,el=>el.tag==='a'&&el.props.href==='#'+id),'missing nav #'+id)
  }
  assert.match(flatten(f.root),/跟随账号 · 需保存/)
  assert.match(flatten(f.root),/仅当前浏览器/)
 }finally{f.cleanup()}
})
