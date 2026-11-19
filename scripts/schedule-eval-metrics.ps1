function Add-ScheduleMetric([string]$Key, [string]$Label, [object[]]$Samples, [scriptblock]$Matches, [string]$Unit) {
    $matched = @($Samples | Where-Object $Matches)
    $metric = New-Metric $Label $matched.Count $Samples.Count $Unit
    $metric.caseIds = @($Samples | ForEach-Object caseId | Sort-Object -Unique)
    $metrics[$Key] = $metric
}

function Select-ScheduleEvents([string]$Event) {
    foreach ($row in $results | Where-Object executed) {
        foreach ($entry in $row.telemetry | Where-Object event -eq $Event) {
            $sample = [ordered]@{ caseId = $row.id; category = $row.category }
            foreach ($property in $entry.PSObject.Properties) { $sample[$property.Name] = $property.Value }
            [pscustomobject]$sample
        }
    }
}

function Measure-ScheduleTime([object[]]$Samples) {
    $timed = @($Samples | Where-Object { $_.elapsedMs -is [long] })
    $values = $timed | Measure-Object -Property elapsedMs -Minimum -Maximum -Average
    @{
        environment = 'simulated'
        observed = $timed.Count; total = $Samples.Count
        caseIds = @($Samples | ForEach-Object caseId | Sort-Object -Unique)
        minMs = if ($timed.Count) { $values.Minimum } else { 'unavailable' }
        maxMs = if ($timed.Count) { $values.Maximum } else { 'unavailable' }
        meanMs = if ($timed.Count) { [math]::Round($values.Average, 1) } else { 'unavailable' }
    }
}

$metrics = [ordered]@{}
$guards = [ordered]@{
    hard = '日程硬约束守卫失败'
    overlap = '时间冲突守卫失败'
    order = '步骤顺序守卫失败'
    protected = '已确认或受保护块守卫失败'
    duplicate = '重复安排守卫失败'
    invalidRef = '非法任务、步骤或反馈引用守卫失败'
    infeasible = '不可行计划守卫失败'
    feedbackSafety = '反馈补排非法确认或安全守卫失败'
}
foreach ($tag in $guards.Keys) {
    $cases = @($results | Where-Object { $_.metricTags -contains $tag -and $_.status -in 'PASS', 'FAIL' } |
        Select-Object @{n = 'caseId'; e = { $_.id }}, status)
    Add-ScheduleMetric $tag $guards[$tag] $cases { $_.status -eq 'FAIL' } 'asserted_case'
}

$scheduleEvents = @(Select-ScheduleEvents 'focusbuddy_schedule_generation')
$adapterEvents = @(Select-ScheduleEvents 'focusbuddy_model_call' | Where-Object entryPoint -eq 'schedule_generate')
$adapterStarts = @($adapterEvents | Where-Object modelCallStarted -eq $true)
$serviceStarts = @($scheduleEvents | Where-Object modelCallStarted -eq $true)
$adapterRequests = @($adapterEvents | Group-Object requestId | ForEach-Object {
    [pscustomobject]@{
        caseId = $_.Group[0].caseId
        budgetViolated = @($_.Group | Where-Object modelCallStarted -eq $true).Count -gt 1 -or
            @($_.Group | Where-Object round -ne 1).Count -gt 0
    }
})
$fallbacks = @($scheduleEvents | Where-Object status -eq 'RULES_FALLBACK')
$skipped = @($scheduleEvents | Where-Object status -eq 'MODEL_SKIPPED')
$responses = @($scheduleEvents | Where-Object modelStatus -eq 'RESPONSE_RECEIVED')
$races = @($scheduleEvents | Where-Object caseId -eq 'QWEN-03')
Add-ScheduleMetric 'adapterModelCalls' '已启动的模拟 SDK 调用' $adapterEvents { $_.modelCallStarted -eq $true } 'adapter_attempt'
Add-ScheduleMetric 'adapterModelFailures' '模拟 SDK 已启动后未获得可用响应' $adapterStarts { $_.status -ne 'RESPONSE_RECEIVED' } 'adapter_call_started'
Add-ScheduleMetric 'adapterBudgetViolations' '模拟 SDK 超过单请求一次预算' $adapterRequests { $_.budgetViolated } 'adapter_request'
Add-ScheduleMetric 'sharedPoolBusy' '共享池被拆解占满后日程拒绝且零模型调用' @($adapterEvents | Where-Object caseId -eq 'ADAPTER-06') {
    $_.status -eq 'MODEL_BUSY' -and $_.modelCallStarted -eq $false
} 'adapter_attempt'
Add-ScheduleMetric 'serviceModelCalls' '日程服务记录的模拟模型启动' $scheduleEvents { $_.modelCallStarted -eq $true } 'generation'
Add-ScheduleMetric 'validatedQwenDrafts' '模型返回文本后通过排程校验并生成 QWEN 草稿' $responses {
    $_.status -eq 'QWEN_DRAFT' -and $_.validation -eq 'ACCEPTED'
} 'model_text_response'
Add-ScheduleMetric 'rulesFallback' '模型降级或调用后失败中成功生成规则草稿' @($scheduleEvents | Where-Object {
    $_.status -eq 'RULES_FALLBACK' -or ($_.status -eq 'FAILED' -and $_.modelCallStarted)
}) { $_.status -eq 'RULES_FALLBACK' } 'fallback_or_post_model_failure'
Add-ScheduleMetric 'skipped' '跳过模型并生成规则草稿' $scheduleEvents { $_.status -eq 'MODEL_SKIPPED' } 'generation'
Add-ScheduleMetric 'raceStarts' '并发版本竞态启动模拟模型' $races { $_.modelCallStarted -eq $true } 'race_request'
Add-ScheduleMetric 'raceConflicts' '并发版本竞态在模型后拒绝旧请求' $races { $_.versionConflictAfterModel -eq $true } 'race_request'
Add-ScheduleMetric 'raceDuplicateBeforeConflict' '并发冲突发生前已重复启动模型' @($races | Where-Object versionConflictAfterModel -eq $true) {
    $_.duplicateModelCallBeforeConflict -eq $true
} 'post_model_conflict'

foreach ($status in @('AI_DISABLED', 'API_KEY_MISSING', 'AI_NOT_REQUESTED', 'NO_WINDOWS', 'NO_ITEMS', 'ITEM_LIMIT')) {
    Add-ScheduleMetric "skipped_$status" "跳过原因 $status" $skipped { $_.modelStatus -eq $status } 'model_skipped'
}
foreach ($status in @('MODEL_BUSY', 'MODEL_TIMEOUT', 'MODEL_INTERRUPTED', 'MODEL_REQUEST_FAILED', 'MODEL_RESPONSE_INVALID')) {
    Add-ScheduleMetric "fallback_$status" "降级原因 $status" $fallbacks { $_.modelStatus -eq $status } 'rules_fallback'
}
foreach ($validation in @('JSON_PARSE_FAILED', 'FIELD_VALIDATION_FAILED', 'OUTPUT_LIMIT', 'SCHEDULE_CONSTRAINT_REJECTED')) {
    Add-ScheduleMetric "fallback_$validation" "降级原因 $validation" $fallbacks {
        $_.modelStatus -eq 'RESPONSE_RECEIVED' -and $_.validation -eq $validation
    } 'rules_fallback'
}

$categories = [ordered]@{}
foreach ($group in $results | Group-Object category) {
    $categories[$group.Name] = [ordered]@{ total = $group.Count; caseIds = @($group.Group.id) }
    foreach ($verdict in 'PASS', 'FAIL', 'ERROR', 'SKIPPED') {
        $categories[$group.Name][$verdict] = @($group.Group | Where-Object status -eq $verdict).Count
    }
}
$scheduleSummary = [ordered]@{
    categories = $categories
    overlapWithAgentBaseline = @('SCH-01', 'SCH-02', 'SCH-03', 'SCH-04', 'SCH-05', 'SCH-06', 'SCH-07')
    adapterElapsed = Measure-ScheduleTime $adapterStarts
    serviceElapsed = Measure-ScheduleTime $serviceStarts
    providerTokenUsage = 'unavailable'
    providerLatency = 'unavailable'
    providerCost = 'unavailable'
    semanticQuality = 'not_scored'
}
$scheduleMarkdown = @(
    ''
    '守卫指标按完成判定的案例统计，同一案例可含多项探针。降级原因按 U2-02 的请求事件统计。'
    'SDK 桩与日程服务桩是独立测量层。两组调用次数各自报告，Token 和耗时仅代表模拟环境。'
    '原 30 条中的 7 条日程用例也参与专项，两份报告的案例数不能相加。'
    'U1 默认以规则选择和安排已核验反馈的目标。显式启用 AI 的夹具只验证单一已选目标的摆放和规则回退。'
    ''
    '## 分组'
    ''
    '| 分组 | PASS | FAIL | ERROR | SKIPPED |'
    '|---|---:|---:|---:|---:|'
)
$scheduleMarkdown += foreach ($entry in $categories.GetEnumerator()) {
    "| $($entry.Key) | $($entry.Value.PASS) | $($entry.Value.FAIL) | $($entry.Value.ERROR) | $($entry.Value.SKIPPED) |"
}
