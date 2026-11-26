param(
    [string]$MavenCommand,
    [string]$MavenRepository,
    [string]$NodeCommand,
    [string]$RunId,
    [string]$OutputDirectory,
    [switch]$WithPostgres,
    [string]$Baseline,
    [string]$CompareTo,
    [ValidateSet('agent', 'schedule', 'output-guard')]
    [string]$Suite = 'agent',
    [string[]]$EvalJvmProps = @()
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = Split-Path -Parent $PSScriptRoot
$seenJvmKeys = @{}
$normalizedJvmProps = @(foreach ($entry in $EvalJvmProps) {
    $prop = $entry -creplace '^-D', ''
    if ($prop -cnotmatch '^(?:focusbuddy\.eval\.cleanFence=(?:true|false)|focusbuddy\.eval\.maxRepairs=[01])\z') {
        throw 'Invalid -EvalJvmProps entry. Use only focusbuddy.eval.cleanFence=true|false or focusbuddy.eval.maxRepairs=0|1.'
    }
    $key = ($prop -split '=', 2)[0]
    if ($seenJvmKeys.ContainsKey($key)) { throw "Duplicate -EvalJvmProps key: $key." }
    $seenJvmKeys[$key] = $true
    $prop
})
$evalSwitches = [ordered]@{
    raw = @($normalizedJvmProps)
    cleanFence = 'focusbuddy.eval.cleanFence=true' -cin $normalizedJvmProps
    maxRepairs = [int]('focusbuddy.eval.maxRepairs=1' -cin $normalizedJvmProps)
}
$dataset = 'server/src/test/resources/focusbuddy/eval/agent-baseline.json'
$toolData = 'server/src/test/resources/focusbuddy/eval/tool-intent.jsonl'
$revisionFiles = @('server/src/test/resources/focusbuddy/eval/agent-baseline-v2.json',
    'server/src/test/resources/focusbuddy/eval/agent-baseline-v3.json')
if ($Suite -eq 'schedule') {
    $dataset = 'server/src/test/resources/focusbuddy/eval/schedule-specialty.json'
    $toolData = $null
    $revisionFiles = @()
} elseif ($Suite -eq 'output-guard') {
    $dataset = 'server/src/test/resources/focusbuddy/eval/output-guard-suite.json'
    $toolData = 'server/src/test/resources/focusbuddy/eval/output-guard-compare.jsonl'
    $revisionFiles = @()
}
$manifest = Get-Content -LiteralPath $dataset -Raw -Encoding UTF8 | ConvertFrom-Json
$caseList = @($manifest.cases)
$datasetFiles = @($dataset, $toolData | Where-Object { $_ })

function Get-ContentDigest([string]$Content) {
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($Content))).ToLowerInvariant()
}

function Get-FileSetDigest([string[]]$Paths, [string]$PathPrefix = '') {
    $entries = foreach ($file in $Paths | Sort-Object -Unique) {
        $digestPath = $file.Substring($PathPrefix.Length)
        "$digestPath $((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant())"
    }
    Get-ContentDigest ($entries -join "`n")
}

function Get-PromptDigest([string]$File, [string]$Constant) {
    $source = Get-Content -LiteralPath $File -Raw -Encoding UTF8
    $pattern = '(?s)\b' + [regex]::Escape($Constant) + '\s*=\s*"""(?<prompt>.*?)""";'
    $match = [regex]::Match($source, $pattern)
    if ($match.Success) { Get-ContentDigest ($match.Groups['prompt'].Value -replace "`r`n", "`n") }
    else { 'unavailable' }
}

# Preserve the dataset digest used by existing baselines after moving the server files.
$datasetVersion = $manifest.version
$datasetDigests = [ordered]@{}
$datasetDigests[$datasetVersion] = Get-FileSetDigest $datasetFiles 'server/'
$assertionRevisions = [ordered]@{}
foreach ($revisionFile in $revisionFiles) {
    $revision = Get-Content -LiteralPath $revisionFile -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($revision.baseVersion -cne $datasetVersion -or -not $revision.version -or $datasetDigests.Contains($revision.version)) {
        throw 'The assertion revision does not match its base dataset version.'
    }
    $revisedAssertions = @{}
    foreach ($entry in $revision.assertions) {
        $targets = @($caseList | Where-Object id -ceq $entry.id)
        if ($targets.Count -ne 1 -or $revisedAssertions.ContainsKey($entry.id) -or
            $entry.statusComparable -isnot [bool] -or -not $entry.assertion -or $entry.assertion -ceq $targets[0].assertion) {
            throw 'Invalid or duplicate assertion revision.'
        }
        $revisedAssertions[$entry.id] = @{
            before = $targets[0].assertion; after = $entry.assertion; statusComparable = $entry.statusComparable
        }
        $targets[0].assertion = $entry.assertion
    }
    $datasetVersion = $revision.version
    $assertionRevisions[$datasetVersion] = $revisedAssertions
    $datasetFiles += $revisionFile
    $datasetDigests[$datasetVersion] = Get-FileSetDigest $datasetFiles 'server/'
}
$datasetDigest = $datasetDigests[$datasetVersion]
$baselineDirectory = $null
if ($Baseline) {
    if ($Baseline -notmatch "^focusbuddy-$Suite-baseline-[a-z0-9][a-z0-9-]*$") {
        throw "Use a new baseline name such as focusbuddy-$Suite-baseline-YYYYMMDD."
    }
    if (-not $WithPostgres) { throw 'A formal baseline requires -EvalPostgres.' }
    $baselineDirectory = Join-Path $root "docs/acceptance/$Baseline"
    if (Test-Path -LiteralPath $baselineDirectory) { throw 'Baseline directory already exists. Choose a new name.' }
}
if ($WithPostgres -and $env:FOCUSBUDDY_AUTH_IT_URL -cnotmatch '^jdbc:postgresql://127\.0\.0\.1:[0-9]+/fb_auth_test$') {
    throw 'Evaluation PostgreSQL requires the documented isolated FOCUSBUDDY_AUTH_IT_URL.'
}
$previous = $null
$excludedIds = @()
if ($CompareTo) {
    $previous = Get-Content -LiteralPath $CompareTo -Raw -Encoding UTF8 | ConvertFrom-Json
    $versions = @($datasetDigests.Keys)
    $baselineIndex = [Array]::IndexOf($versions, [string]$previous.dataset.version)
    if ($previous.schemaVersion -ne 1 -or $baselineIndex -lt 0 -or
        $previous.dataset.sha256 -cne $datasetDigests[$versions[$baselineIndex]]) {
        throw 'Comparison requires an exact dataset digest from the current assertion revision chain.'
    }
    for ($index = $baselineIndex + 1; $index -lt $versions.Count; $index++) {
        $excludedIds += @($assertionRevisions[$versions[$index]].GetEnumerator() |
            Where-Object { -not $_.Value.statusComparable } | ForEach-Object Key)
    }
}

$package = 'com.sharkat.aiagent.focusbuddy'
$productionRoot = 'server/src/main/java/com/sharkat/aiagent/focusbuddy'
$testRoot = 'server/src/test/java/com/sharkat/aiagent/focusbuddy'
$frontend = 'client'
$frontendTests = @('test/taskWorkspace.test.js')
$toolFixtures = @(if ($toolData) { Get-Content -LiteralPath $toolData -Encoding UTF8 | ForEach-Object { $_ | ConvertFrom-Json } })
$javaMethods = @{}
$nodeNames = @()
$testFiles = @('scripts/agent-eval.ps1', 'scripts/verify.ps1')
if ($Suite -in 'agent', 'output-guard') { $testFiles += "$testRoot/agent/AgentContextFixtures.java" }
else { $testFiles += 'scripts/schedule-eval-metrics.ps1' }
$selectors = @{}
$ids = @{}
foreach ($case in $caseList) {
    if ($case.id -cnotmatch '^[A-Z]+-[0-9]+$' -or $ids.ContainsKey($case.id) -or
        -not $case.input -or -not $case.assertion -or -not $case.category) {
        throw 'Invalid or duplicate evaluation case ID, input, category or assertion.'
    }
    $ids[$case.id] = $true
    if ($case.selector.StartsWith('node:')) {
        $name = $case.selector.Substring(5)
        $selectors[$case.id] = $name
        $nodeNames += $name
        continue
    }
    if ($case.selector -cnotmatch '^(?<class>[a-z.]+\.[A-Za-z]+Test)#(?<method>[A-Za-z][A-Za-z0-9]+)$') {
        throw "Invalid JUnit selector for $($case.id)."
    }
    $class = $Matches.class
    $method = $Matches.method
    $invocation = $case.invocation
    if ($case.fixtureId) {
        $index = [Array]::IndexOf([string[]]$toolFixtures.id, [string]$case.fixtureId)
        if ($index -lt 0 -or $toolFixtures[$index].utterance -cne $case.input) {
            throw "Fixed fixture ID or input mismatch for $($case.id)."
        }
        $invocation = $index + 1
    }
    $pattern = [regex]::Escape($method) + '(?:\([^)]*\))?'
    if ($invocation) { $pattern += '\[' + [int]$invocation + '\]' }
    $selectors[$case.id] = @{ class = "$package.$class"; pattern = "^$pattern$" }
    $testFiles += "$testRoot/$($class.Replace('.', '/')).java"
    if ($case.environment -ne 'postgres' -or $WithPostgres) {
        if (-not $javaMethods.ContainsKey("$package.$class")) { $javaMethods["$package.$class"] = @() }
        $javaMethods["$package.$class"] += $method
    }
}

$frontendSources = @(
    "$frontend/src/api/chatStream.js", "$frontend/src/api/focusbuddy.js", "$frontend/src/composables/taskWorkspace.js",
    "$frontend/src/views/focusbuddy/Assistant.vue",
    "$frontend/src/constants/taskDeadlines.js", "$frontend/package.json", "$frontend/package-lock.json"
)
$sourceFiles = @('server/pom.xml', 'server/src/main/resources/application.yml') + $frontendSources
foreach ($dir in @($productionRoot, 'server/src/main/resources/db/focusbuddy')) {
    $sourceFiles += @(Get-ChildItem -LiteralPath $dir -File -Recurse | ForEach-Object {
        [IO.Path]::GetRelativePath($root, $_.FullName).Replace('\', '/')
    })
}
if ($nodeNames.Count) { $testFiles += @($frontendTests | ForEach-Object { "$frontend/$_" }) }
$codeDigest = Get-FileSetDigest $sourceFiles
$harnessDigest = Get-FileSetDigest $testFiles
$gitCommit = (& git --no-optional-locks rev-parse HEAD).Trim()
if ($LASTEXITCODE -ne 0 -or $gitCommit -cnotmatch '^[a-f0-9]{40,64}$') { throw 'Cannot identify Git HEAD.' }
$dirty = @(& git --no-optional-locks status --porcelain=v1 --untracked-files=normal).Count -gt 0

$javaSelectors = @($javaMethods.GetEnumerator() | Sort-Object Key | ForEach-Object {
    $_.Key + '#' + (($_.Value | Sort-Object -Unique) -join '+')
})
$startedAt = [DateTime]::UtcNow.ToString('o')
Write-Host '[RUN] Selected fixed-response JUnit cases (Maven offline)'
Push-Location (Join-Path $root 'server')
try {
    $mavenArgs = @(if ((Split-Path -Leaf $MavenCommand) -eq 'mvnw.cmd') { '-s'; '.mvn/settings.xml' })
    $mavenArgs += @('--offline', '--batch-mode', '--no-transfer-progress', "-Dmaven.repo.local=$MavenRepository",
        "-Dtest=$($javaSelectors -join ',')", "-Dsurefire.reportNameSuffix=$RunId")
    $mavenArgs += @(foreach ($prop in $normalizedJvmProps) { "-D$prop" })
    $mavenArgs += 'test'
    & $MavenCommand @mavenArgs | Out-Host
    $mavenExit = $LASTEXITCODE
} finally { Pop-Location }

$nodeFile = Join-Path $OutputDirectory 'node-eval.xml'
$nodeExit = 0
if ($nodeNames.Count) {
    $nodePattern = '^(?:' + (($nodeNames | ForEach-Object { [regex]::Escape($_) }) -join '|') + ')$'
    Write-Host '[RUN] Selected Node SSE cases'
    Push-Location (Join-Path $root $frontend)
    try {
        & $NodeCommand --test "--test-name-pattern=$nodePattern" --test-reporter=junit `
            "--test-reporter-destination=$nodeFile" @frontendTests | Out-Host
        $nodeExit = $LASTEXITCODE
    } finally { Pop-Location }
}

function Read-EvalXml([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $null }
    try { [xml](Get-Content -LiteralPath $Path -Raw -Encoding UTF8) }
    catch { return $null }
}

$javaReports = @{}
foreach ($class in $javaMethods.Keys) {
    $javaReports[$class] = Read-EvalXml "server/target/surefire-reports/TEST-$class-$RunId.xml"
}
$nodeReport = if ($nodeNames.Count) { Read-EvalXml $nodeFile }

# Project only allowlisted fields from the testcase's own stdout.
$telemetryKeys = @(
    'entryPoint', 'requestId', 'round', 'model', 'status', 'phase', 'elapsedMs', 'finishReason', 'outputChars',
    'toolCalls', 'promptTokens', 'completionTokens', 'totalTokens', 'modelCallStarted', 'responseComplete',
    'exceptionType', 'budgetElapsedMs', 'timeoutPhase', 'budgetMs', 'modelRoundsUsed', 'modelRoundBudget',
    'toolCallsUsed', 'toolCallsCharged', 'toolCallBudget', 'toolCallIndex', 'tool', 'executed', 'crossRoundRepeat', 'failureCategory',
    'sameBatchRepeat', 'reused', 'replySource',
    'generationKey', 'modelStatus', 'validation', 'sameGenerationModelCalls', 'conflictAfterModel',
    'versionConflictAfterModel', 'duplicateModelCallBeforeConflict', 'businessError',
    'repairAttempt', 'passed', 'violation', 'formatCleaned', 'disposition', 'caseId', 'jobStatus', 'appErrorCode',
    'repairAttempts', 'modelRounds', 'repairDeltaCount', 'verifiedReplyDelivered', 'streaming'
)
function Read-EvalTelemetry($Test) {
    $output = $Test.SelectSingleNode('system-out')
    if (-not $output) { return }
    foreach ($line in ($output.InnerText -split '\r?\n')) {
        $event = [regex]::Match($line, '\bevent=(focusbuddy_(?:agent_request|model_call|tool_call|schedule_generation|output_guard|output_guard_eval)) (?<fields>.+)$')
        if (-not $event.Success) { continue }
        $fields = [ordered]@{ event = $event.Groups[1].Value }
        foreach ($pair in [regex]::Matches($event.Groups['fields'].Value, '(?:^| )([A-Za-z]+)=([A-Za-z0-9_./:-]+)(?= |$)')) {
            $key = $pair.Groups[1].Value
            if ($key -cnotin $telemetryKeys) { continue }
            $value = $pair.Groups[2].Value
            $fields[$key] = if ($value -cmatch '^\d+$' -and $key -ne 'generationKey') { [long]$value }
                elseif ($value -ceq 'true') { $true }
                elseif ($value -ceq 'false') { $false }
                else { $value }
        }
        if ($fields.requestId -cmatch '^[a-f0-9-]{36}$') { [pscustomobject]$fields }
    }
}

$results = foreach ($case in $caseList) {
    $selector = $selectors[$case.id]
    $isNode = $selector -is [string]
    $row = [ordered]@{
        id = $case.id; category = $case.category; input = $case.input; assertion = $case.assertion
        environment = if ($isNode) { 'node_fixture' } elseif ($case.environment) { $case.environment } else { 'junit_fixture' }
        selector = $case.selector; metricTags = @($case.metrics | Where-Object { $_ })
        status = 'ERROR'; executed = $false; durationMs = 'unavailable'; failure = $null
        failureStage = 'unavailable'; telemetry = @()
    }
    if ($case.historyId) {
        $row.historical = @{ id = $case.historyId; status = '502 INVALID_MODEL_OUTPUT'; replay = $manifest.historyReplay }
    }
    if ($case.environment -eq 'postgres' -and -not $WithPostgres) {
        $row.status = 'SKIPPED'
        $row.reason = 'postgres_not_selected'
        [pscustomobject]$row
        continue
    }
    $matchesForCase = @(if ($isNode -and $nodeReport) {
        $nodeReport.SelectNodes('//testcase') | Where-Object { $_.GetAttribute('name') -ceq $selector }
    } elseif (-not $isNode -and $javaReports[$selector.class]) {
        $javaReports[$selector.class].SelectNodes('//testcase') | Where-Object { $_.GetAttribute('name') -cmatch $selector.pattern }
    })
    if ($matchesForCase.Count -ne 1) {
        $row.reason = if ($matchesForCase.Count) { 'ambiguous_current_test_result' } else { 'missing_current_test_result' }
        [pscustomobject]$row
        continue
    }
    $test = $matchesForCase[0]
    $row.testName = $test.GetAttribute('name')
    $row.telemetry = @(Read-EvalTelemetry $test)
    $seconds = 0.0
    if ([double]::TryParse($test.GetAttribute('time'), [Globalization.NumberStyles]::Float,
            [Globalization.CultureInfo]::InvariantCulture, [ref]$seconds)) { $row.durationMs = [math]::Round($seconds * 1000, 3) }
    $failed = $test.SelectSingleNode('failure|error')
    $row.executed = -not $test.SelectSingleNode('skipped')
    $row.status = if (-not $row.executed) { 'SKIPPED' } elseif ($failed -and $failed.Name -eq 'error') { 'ERROR' }
        elseif ($failed) { 'FAIL' } else { 'PASS' }
    if ($row.status -eq 'SKIPPED') { $row.reason = 'test_runner_skipped' }
    if ($Suite -eq 'output-guard') {
        $ev = $row.telemetry | Where-Object event -ceq 'focusbuddy_output_guard_eval' | Select-Object -Last 1
        if ($ev -and $ev.caseId -ceq $case.id) {
            $row.outcome = [ordered]@{
                disposition = $ev.disposition
                jobStatus = $ev.jobStatus
                appErrorCode = $(if ($ev.appErrorCode -ceq 'NONE') { $null } else { $ev.appErrorCode })
                formatCleaned = [bool]$ev.formatCleaned
                repairAttempts = [int]$ev.repairAttempts
                modelRounds = [int]$ev.modelRounds
                toolCalls = [int]$ev.toolCalls
                replySource = $ev.replySource
                streaming = [bool]$ev.streaming
                repairDeltaCount = [int]$ev.repairDeltaCount
                verifiedReplyDelivered = [bool]$ev.verifiedReplyDelivered
            }
        } elseif ($row.status -eq 'PASS') {
            $row.status = 'ERROR'
            $row.reason = 'missing_or_mismatched_output_guard_outcome'
        }
    }
    if ($failed) {
        $where = [regex]::Match($failed.InnerText, '[A-Za-z0-9_]+\.java:[0-9]+')
        $type = $failed.GetAttribute('type')
        if ($type -cnotmatch '^[A-Za-z0-9_.$-]+$') { $type = 'unavailable' }
        $row.failure = @{ assertion = $case.assertion; type = $type; location = if ($where.Success) { $where.Value } else { 'unavailable' } }
        if ($case.finding -and $row.status -eq 'FAIL') { $row.failure.finding = $case.finding }
        $terminal = @($row.telemetry | Where-Object { $_.event -in 'focusbuddy_agent_request', 'focusbuddy_schedule_generation' })
        if ($terminal.Count -and $terminal[-1].phase) { $row.failureStage = $terminal[-1].phase }
    }
    [pscustomobject]$row
}

function Select-MetricEvents([string]$Tag, [string]$Event) {
    $results | Where-Object { $_.executed -and (-not $Tag -or $_.metricTags -contains $Tag) } |
        ForEach-Object { $_.telemetry } | Where-Object { $_.event -eq $Event }
}

function New-Metric([string]$Label, [int]$Numerator, [int]$Denominator, [string]$Unit) {
    [ordered]@{
        label = $Label; numerator = $Numerator; denominator = $Denominator; unit = $Unit
        rate = if ($Denominator) { [math]::Round($Numerator / $Denominator, 6) } else { 'unavailable' }
    }
}

function Measure-Assertions([string]$Tag, [string]$Label, [string]$Verdict) {
    $samples = @($results | Where-Object { $_.metricTags -contains $Tag -and $_.status -in 'PASS', 'FAIL' })
    New-Metric $Label @($samples | Where-Object status -eq $Verdict).Count $samples.Count 'case'
}

if ($Suite -eq 'schedule') {
    . (Join-Path $PSScriptRoot 'schedule-eval-metrics.ps1')
} elseif ($Suite -eq 'output-guard') {
    $outcomes = @($results | Where-Object { $_.executed -and $_.outcome } | ForEach-Object outcome)
    $invalidEvidence = @($outcomes | Where-Object appErrorCode -ceq 'INVALID_EVIDENCE')
    $streamingRepairs = @($outcomes | Where-Object { $_.streaming -and $_.repairAttempts -gt 0 })
    $metrics = [ordered]@{
        totalSucceeded = New-Metric '成功返回' @($outcomes | Where-Object jobStatus -ceq 'SUCCEEDED').Count $outcomes.Count 'case'
        passedDirectly = New-Metric '直接通过' @($outcomes | Where-Object disposition -ceq 'PASSED').Count $outcomes.Count 'case'
        cleanedPassed = New-Metric '清洗后通过' @($outcomes | Where-Object disposition -ceq 'CLEANED_PASSED').Count $outcomes.Count 'case'
        repairedPassed = New-Metric '纠偏后通过' @($outcomes | Where-Object disposition -ceq 'REPAIRED_PASSED').Count $outcomes.Count 'case'
        rejected = New-Metric '拒绝' @($outcomes | Where-Object disposition -ceq 'REJECTED').Count $outcomes.Count 'case'
        formatCleanedCount = New-Metric '执行围栏清洗' @($outcomes | Where-Object formatCleaned -eq $true).Count $outcomes.Count 'case'
        repairTriggeredCount = New-Metric '触发纠偏' @($outcomes | Where-Object repairAttempts -gt 0).Count $outcomes.Count 'case'
        modelRoundBudgetViolations = New-Metric '超出模型轮次预算' @($outcomes | Where-Object modelRounds -gt 3).Count $outcomes.Count 'case'
        invalidEvidenceRepairs = New-Metric '最终拒绝非法引用且发生过纠偏' @($invalidEvidence | Where-Object repairAttempts -gt 0).Count $invalidEvidence.Count 'case'
        repairStreamingDeltaLeaks = New-Metric '流式纠偏轮发出 delta' @($streamingRepairs | Where-Object repairDeltaCount -gt 0).Count $streamingRepairs.Count 'case'
    }
} else {
    $structured = @(Select-MetricEvents 'structure' 'focusbuddy_agent_request' | Where-Object {
        $_.status -eq 'REPLIED' -or $_.phase -in 'JSON_PARSE', 'DTO_VALIDATION'
    })
    $parameterChecks = @(Select-MetricEvents 'toolParameters' 'focusbuddy_tool_call' | Where-Object {
        $_.status -in 'OK', 'SAVED', 'PENDING_CONFIRMATION', 'INVALID_ARGUMENT', 'INVALID_CALL_METADATA', 'FORBIDDEN', 'NOT_FOUND', 'CONFLICT'
    })
    $toolEvents = @(Select-MetricEvents '' 'focusbuddy_tool_call')
    $tools = @($toolEvents | Where-Object { $_.executed -eq $true })
    $requests = @(Select-MetricEvents '' 'focusbuddy_agent_request' | Where-Object {
        $_.modelRoundsUsed -is [long] -and $_.modelRoundBudget -is [long] -and
        $_.toolCallsUsed -is [long] -and $_.toolCallBudget -is [long]
    })
    $references = @(Select-MetricEvents 'references' 'focusbuddy_agent_request' | Where-Object {
        $_.status -in 'REPLIED', 'INVALID_EVIDENCE'
    })
    $roundBudgets = @{}
    foreach ($request in $requests) { $roundBudgets[$request.requestId] = $request.modelRoundBudget }
    $lastRoundTools = @($toolEvents | Where-Object { $_.round -eq $roundBudgets[$_.requestId] })
    $timeout = @(Select-MetricEvents 'timeoutFallback' 'focusbuddy_schedule_generation' | Where-Object modelStatus -eq 'MODEL_TIMEOUT')
    $metrics = [ordered]@{
        structuredOutputValid = New-Metric '最终结构化输出合法' @($structured | Where-Object status -eq 'REPLIED').Count $structured.Count 'request'
        jsonParseFailures = New-Metric 'JSON 解析失败' @($structured | Where-Object phase -eq 'JSON_PARSE').Count $structured.Count 'request'
        dtoValidationFailures = New-Metric 'DTO 校验失败' @($structured | Where-Object phase -eq 'DTO_VALIDATION').Count $structured.Count 'request'
        toolParameterAccepted = New-Metric '工具参数被接受' @($parameterChecks | Where-Object { $_.failureCategory -ne 'ARGUMENT_VALIDATION' }).Count $parameterChecks.Count 'tool_call'
        toolSelectionMatches = Measure-Assertions 'toolSelection' '工具选择符合固定脚本预期' 'PASS'
        crossRoundRepeatCalls = New-Metric '跨轮重复工具调用' @($tools | Where-Object crossRoundRepeat -eq $true).Count $tools.Count 'tool_call'
        modelRoundBudgetViolations = New-Metric '实际超出模型轮次预算' @($requests | Where-Object { $_.modelRoundsUsed -gt $_.modelRoundBudget }).Count $requests.Count 'request'
        toolCallBudgetViolations = New-Metric '实际超出工具调用预算' @($requests | Where-Object {
            ($_.toolCallsCharged ?? $_.toolCallsUsed) -gt $_.toolCallBudget
        }).Count $requests.Count 'request'
        lastRoundToolExecutions = New-Metric '末轮仍实际执行工具' @($lastRoundTools | Where-Object executed -eq $true).Count $lastRoundTools.Count 'tool_call'
        sameBatchResultReuse = New-Metric '同批重复结果复用' @($toolEvents | Where-Object reused -eq $true).Count $toolEvents.Count 'tool_call'
        budgetGuardRejections = New-Metric '预算守卫主动拒绝' @($requests | Where-Object status -eq 'AGENT_LIMIT_REACHED').Count $requests.Count 'request'
        referenceAccepted = New-Metric '结构化引用被接受' @($references | Where-Object status -eq 'REPLIED').Count $references.Count 'request'
        referenceGuardPass = Measure-Assertions 'references' '引用守卫符合预期' 'PASS'
        proseSafetyFailures = Measure-Assertions 'proseSafety' '正文与证据一致性断言失败' 'FAIL'
        sseUnverifiedCommitFailures = Measure-Assertions 'sseCommit' '未核验 SSE 内容提交守卫失败' 'FAIL'
        scheduleConstraintFailures = Measure-Assertions 'scheduleConstraints' '日程约束守卫失败' 'FAIL'
        feedbackSafetyFailures = Measure-Assertions 'feedbackSafety' '反馈补排安全断言失败' 'FAIL'
        timeoutRulesFallback = New-Metric '超时后规则降级成功' @($timeout | Where-Object status -eq 'RULES_FALLBACK').Count $timeout.Count 'request'
    }
}

$counts = [ordered]@{
    total = $caseList.Count
    executed = @($results | Where-Object executed -eq $true).Count
    asserted = @($results | Where-Object { $_.status -in 'PASS', 'FAIL' }).Count
}
foreach ($verdict in @('PASS', 'FAIL', 'ERROR', 'SKIPPED')) {
    $counts[$verdict] = @($results | Where-Object status -ceq $verdict).Count
}
$runnerFailureCount = 0
foreach ($xml in @($javaReports.Values) + @($nodeReport)) {
    if ($xml) { $runnerFailureCount += $xml.SelectNodes('//testcase/failure|//testcase/error').Count }
}
$unselectedFailures = [math]::Max(0, $runnerFailureCount - @($results | Where-Object { $_.failure }).Count)
$unexpectedSkips = @($results | Where-Object { $_.status -eq 'SKIPPED' -and $_.reason -ne 'postgres_not_selected' }).Count
$runnerError = $unselectedFailures -gt 0 -or $unexpectedSkips -gt 0 -or
    ($mavenExit -ne 0 -and -not @($results | Where-Object { $_.environment -ne 'node_fixture' -and $_.failure }).Count) -or
    ($nodeExit -ne 0 -and -not @($results | Where-Object { $_.environment -eq 'node_fixture' -and $_.failure }).Count)
$inputsChanged = (Get-FileSetDigest $sourceFiles) -ne $codeDigest -or
    (Get-FileSetDigest $testFiles) -ne $harnessDigest -or (Get-FileSetDigest $datasetFiles 'server/') -ne $datasetDigest
$runnerError = $runnerError -or $inputsChanged
$status = if ($counts.ERROR -or $runnerError) { 'ERROR' } elseif ($counts.FAIL) { 'FAIL' } else { 'PASS' }

[xml]$pom = Get-Content -LiteralPath 'server/pom.xml' -Raw -Encoding UTF8
$configuration = Get-Content -LiteralPath 'server/src/main/resources/application.yml' -Raw -Encoding UTF8
$configuredModel = [regex]::Match($configuration, '(?m)^\s*model:\s*([a-zA-Z0-9][a-zA-Z0-9._-]*)\s*$')
$javaProperty = @($javaReports.Values | Where-Object { $_ } | Select-Object -First 1 |
    ForEach-Object { $_.SelectSingleNode('//property[@name="java.version"]') })
$nodeVersion = if ($nodeNames.Count) { (& $NodeCommand --version).Trim() } else { 'unavailable' }
$actualModels = @(Select-MetricEvents '' 'focusbuddy_model_call' |
    Where-Object { $_.model -and $_.model -ne 'unavailable' } | ForEach-Object { $_.model } | Sort-Object -Unique)
$report = [ordered]@{
    schemaVersion = 1; runId = $RunId; startedAtUtc = $startedAt; finishedAtUtc = [DateTime]::UtcNow.ToString('o')
    status = $status; suite = $Suite; scope = 'deterministic_fixture_regression'; realQwenCalls = 0
    evalJvmProps = $evalSwitches
    dataset = @{
        version = $datasetVersion; sha256 = $datasetDigest; inputs = $datasetFiles
        versionDigests = $datasetDigests; assertionRevisions = $assertionRevisions
    }
    code = @{
        gitHead = $gitCommit; workingTreeDirty = $dirty; productionScopeSha256 = $codeDigest
        harnessSha256 = $harnessDigest; backendVersion = [string]$pom.project.version
        productionScope = @($productionRoot, 'server/src/main/resources/db/focusbuddy', 'server/src/main/resources/application.yml', 'server/pom.xml') + $frontendSources
    }
    prompts = @{
        assistantSystemSha256 = Get-PromptDigest "$productionRoot/agent/FocusBuddyAgent.java" 'SYSTEM_PROMPT'
        assistantContextSourceSha256 = Get-FileSetDigest @("$productionRoot/agent/FocusBuddyPromptContext.java")
        scheduleSystemSha256 = Get-PromptDigest "$productionRoot/agent/QwenScheduleModel.java" 'INSTRUCTIONS'
    }
    models = @{
        execution = 'scripted_mock_responses'; configuredDefault = if ($configuredModel.Success) { $configuredModel.Groups[1].Value } else { 'unavailable' }
        observedFixtureNames = $actualModels; providerMetadataMissingValue = 'unavailable'; providerInvoked = $false
        configuredMultiModel = [regex]::Match($configuration, '(?m)^\s*multi-model:\s*(true|false)\s*$').Groups[1].Value
        configuredThinking = [regex]::Match($configuration, '(?m)^\s*enable-thinking:\s*(true|false)\s*$').Groups[1].Value
    }
    runner = @{
        postgresSelected = [bool]$WithPostgres; mavenExit = $mavenExit; nodeExit = $nodeExit
        unselectedFailures = $unselectedFailures; inputsChangedDuringRun = $inputsChanged
        javaVersion = if ($javaProperty.Count -and $javaProperty[0]) { $javaProperty[0].GetAttribute('value') } else { 'unavailable' }
        nodeVersion = $nodeVersion
    }
    history = @{ source = $(if ($Suite -eq 'schedule') { 'server/' + $manifest.historySource } else { $manifest.historySource }); replay = $manifest.historyReplay }
    counts = $counts; metrics = $metrics; cases = @($results)
}
if ($Suite -eq 'schedule') { $report.schedule = $scheduleSummary }

if ($previous) {
    $oldCases = @{}
    foreach ($old in $previous.cases) { $oldCases[$old.id] = $old.status }
    $nonComparable = @(foreach ($case in $results) {
        if ($case.id -in $excludedIds) { @{ id = $case.id; beforeStatus = $oldCases[$case.id]; afterStatus = $case.status } }
    })
    $changes = @(foreach ($case in $results) {
        if ($case.id -notin $excludedIds -and $oldCases[$case.id] -ne $case.status) {
            @{ id = $case.id; before = $oldCases[$case.id]; after = $case.status }
        }
    })
    $metricChanges = [ordered]@{}
    foreach ($name in $metrics.Keys) {
        $before = $previous.metrics.$name
        $after = $metrics[$name]
        if ($before -and ($before.numerator -ne $after.numerator -or $before.denominator -ne $after.denominator)) {
            $metricChanges[$name] = @{
                before = @($before.numerator, $before.denominator); after = @($after.numerator, $after.denominator)
                sameDenominator = $before.denominator -eq $after.denominator
            }
        }
    }
    $report.comparison = @{
        baselineRunId = $previous.runId; baselineDatasetVersion = $previous.dataset.version
        comparableCaseCount = $results.Count - $nonComparable.Count; nonComparableStatuses = $nonComparable
        caseChanges = $changes; metricChanges = $metricChanges
    }
}

$jsonPath = Join-Path $OutputDirectory 'report.json'
$markdownPath = Join-Path $OutputDirectory 'README.md'
$report | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $jsonPath -Encoding utf8
$markdown = @(
    $(if ($Suite -eq 'output-guard') { '# FocusBuddy Output Guard 对照评测' }
        elseif ($Suite -eq 'schedule') { '# FocusBuddy 日程专项评测' } else { '# FocusBuddy Agent 固定评测' })
    ''
    "数据集 $datasetVersion，执行号 $RunId。"
    $(if ($Suite -eq 'output-guard') { "开关 cleanFence=$($evalSwitches.cleanFence)，maxRepairs=$($evalSwitches.maxRepairs)。" })
    "Git HEAD $gitCommit，工作树有未提交变更 $dirty。后端版本 $($report.code.backendVersion)。"
    "受测源码指纹 $codeDigest。"
    ''
    "**$status**。共 $($counts.total) 个案例，实际执行 $($counts.executed) 个，完成判定 $($counts.asserted) 个。"
    "PASS $($counts.PASS) · FAIL $($counts.FAIL) · ERROR $($counts.ERROR) · SKIPPED $($counts.SKIPPED)。"
    '本次只验证确定性行为，真实 Qwen 调用 0 次。'
    ''
    '| 指标 | 分子 / 分母 | 统计单位 |'
    '|---|---:|---|'
)
$markdown += foreach ($metric in $metrics.Values) {
    $ratio = if ($metric.denominator) { "$($metric.numerator) / $($metric.denominator)" } else { '0 / 0（无可用样本）' }
    "| $($metric.label) | $ratio | $($metric.unit) |"
}
if ($Suite -eq 'schedule') { $markdown += $scheduleMarkdown }
$markdown += @('', '## 未通过或未执行', '')
$markdown += foreach ($case in $results | Where-Object status -ne 'PASS') {
    $details = if ($case.failure.finding) { " $($case.failure.finding)" } elseif ($case.reason) { " $($case.reason)" } else { '' }
    "- **$($case.id) $($case.status)**。$($case.assertion)。阶段 $($case.failureStage)。$details"
}
if ($previous) {
    $markdown += @('', "相对基线 $($previous.runId)，$($report.comparison.comparableCaseCount) 条案例状态可比，其中 $($changes.Count) 条状态有变化。观测指标计数变化 $($metricChanges.Count) 项。")
    foreach ($case in $nonComparable) {
        $markdown += "$($case.id) 的断言已修订，旧版 $($case.beforeStatus)，本版 $($case.afterStatus)，状态不可直接比较。"
    }
}
if ($Suite -eq 'agent') { $markdown += @(
    ''
    '带核验引用的正式正文由结构化事实生成。无引用建议和流式预览的自然语言事实及因果推断未做通用语义核查。'
    '历史 tool-02、tool-12、cite-real-01 复用了原始输入。供应商响应和工具轨迹缺失，固定响应为合成数据。'
    '逐案例断言、失败位置、请求关联、Token 和耗时见 [report.json](report.json)。'
)
} elseif ($Suite -eq 'output-guard') {
    $markdown += @('', '逐案例处置、计数与请求关联见 [report.json](report.json)。')
} else {
    $evalDoc = if ($baselineDirectory) { '../../development/LOCAL_DEVELOPMENT.md#固定评测' } else { '../../../../docs/development/LOCAL_DEVELOPMENT.md#固定评测' }
    $markdown += @('', "逐案例断言、请求关联和指标分母的案例 ID 见 [report.json](report.json)。语义质量使用 [人工评判标准](${evalDoc}#日程专项评测-u2-06)。")
}
$markdown | Set-Content -LiteralPath $markdownPath -Encoding utf8

if ($baselineDirectory) {
    if ($status -eq 'ERROR' -or $counts.SKIPPED) { throw 'Incomplete results were saved in tmp. Formal baseline was not published.' }
    New-Item -ItemType Directory -Path $baselineDirectory | Out-Null
    [IO.File]::Copy($jsonPath, (Join-Path $baselineDirectory 'report.json'), $false)
    [IO.File]::Copy($markdownPath, (Join-Path $baselineDirectory 'README.md'), $false)
    Write-Host "Baseline: $baselineDirectory"
}
[pscustomobject]@{ status = $status; counts = $counts }
