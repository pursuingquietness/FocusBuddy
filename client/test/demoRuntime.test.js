import { test } from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
const script=fileURLToPath(new URL('../../scripts/focusbuddy-demo.mjs',import.meta.url))

test('reproducible demo help requires no database, credentials or model calls',()=>{
 const result=spawnSync(process.execPath,[script,'--help'],{encoding:'utf8'})
 assert.equal(result.status,0)
 assert.match(result.stdout,/FAKE/)
 assert.match(result.stdout,/stop/)
 assert.doesNotMatch(result.stdout,/Bearer|password=/)
})

const {fakeMessage}=await import('../../scripts/focusbuddy-demo.mjs')
test('fake suggestion uses the real strict candidate DTO and never marks a task saved',()=>{
 const reply=fakeMessage({input:{messages:[{role:'system',content:'suggestedFirstStep'},{role:'user',content:'准备分享'}]}})
 const candidate=JSON.parse(reply.content)
 assert.deepEqual(candidate.steps,['打开论文摘要','写下一条问题'])
 assert.deepEqual(candidate.stepEstimatedMinutes,[2,3])
 assert.equal(candidate.suggestedFirstStep,candidate.steps[0])
 assert.equal(candidate.suggestedTimeboxSeconds,120)
 assert.deepEqual(candidate.evidenceRecordIds,[])
 assert.equal(candidate.id,undefined)
})
test('fake chat requests only the actual allowlisted create tool without credentials or confirmation',()=>{
 const reply=fakeMessage({input:{messages:[{role:'user',content:'创建任务'}]}})
 const call=reply.tool_calls[0]
 assert.equal(call.function.name,'create_micro_task')
 assert.deepEqual(JSON.parse(call.function.arguments),{title:'准备论文分享',category:'general',steps:['打开论文摘要','写下一条问题'],stepEstimatedMinutes:[2,3]})
})
test('fake evidence response preserves original decimal IDs for real server validation',()=>{
 const record={event_id:'9223372036854775807',task_id:70,reported_started:false}
 const reply=fakeMessage({input:{messages:[{role:'user',content:'历史'},{role:'tool',content:JSON.stringify({records:[record]})}]}})
 assert.deepEqual(JSON.parse(reply.content).evidence_claims,[{event_id:'9223372036854775807',task_id:'70',reported_started:false}])
})
test('one cleanup failure cannot prevent the remaining owned resources being cleaned',async()=>{
 const demo=await import('../../scripts/focusbuddy-demo.mjs')
 const order=[]
 const errors=await demo.runCleanupSteps([
  ['stop-backend',async()=>{order.push(1);throw new Error('owned stop failed')}],
  ['drop-schema',async()=>{order.push(2)}],
  ['stop-postgres',async()=>{order.push(3)}]
 ])
 assert.deepEqual(order,[1,2,3]);assert.equal(errors.length,1);assert.match(errors[0],/stop-backend/)
})
