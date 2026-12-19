<#
.SYNOPSIS
Runs an explicit, safe verification group. See docs/development/LOCAL_DEVELOPMENT.md.
.EXAMPLE
.\scripts\verify.ps1 backend
.EXAMPLE
.\scripts\verify.ps1 frontend
#>
[CmdletBinding()]
param(
    [ValidateSet('help', 'backend', 'frontend', 'postgres', 'eval')]
    [string]$Mode = 'help',
    [string]$MavenCommand,
    [string]$MavenRepository,
    [string]$NodeCommand,
    [string]$NpmCliPath,
    [switch]$Offline,
    [switch]$EvalPostgres,
    [ValidateSet('agent', 'schedule', 'output-guard')]
    [string]$EvalSuite = 'agent',
    [string]$EvalBaseline,
    [string]$EvalCompareTo,
    [string[]]$EvalJvmProps = @(),
    [string]$EvalOutputDirectory
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$projectRoot = Split-Path -Parent $PSScriptRoot
$serverRoot = Join-Path $projectRoot 'server'
if ($EvalJvmProps.Count -and $Mode -ne 'eval') { throw '-EvalJvmProps is only supported in eval mode.' }
$seenJvmKeys = @{}
$normalizedEvalJvmProps = @(foreach ($entry in $EvalJvmProps) {
    $prop = $entry -creplace '^-D', ''
    if ($prop -cnotmatch '^(?:focusbuddy\.eval\.cleanFence=(?:true|false)|focusbuddy\.eval\.maxRepairs=[01])\z') {
        throw 'Invalid -EvalJvmProps entry. Use only focusbuddy.eval.cleanFence=true|false or focusbuddy.eval.maxRepairs=0|1.'
    }
    $key = ($prop -split '=', 2)[0]
    if ($seenJvmKeys.ContainsKey($key)) { throw "Duplicate -EvalJvmProps key: $key." }
    $seenJvmKeys[$key] = $true
    $prop
})
if ($Mode -eq 'help') {
    Write-Output @'
[HELP] Run from the project root: .\scripts\verify.ps1 <mode>
  backend   FocusBuddy offline Java tests, including fixed-response eval datasets
  frontend  Existing Node tests, then Vite build (no browser check)
  postgres  Nine real PostgreSQL test classes in random isolated schemas
  eval      Fixed Agent baseline cases and JSON/Markdown reports (see docs/development/LOCAL_DEVELOPMENT.md)
Exit codes: 0=PASS, 1=FAIL, 2=BLOCKED (missing prerequisites).
Postgres requires explicit FOCUSBUDDY_PG_TEST=true and test JDBC variables.
Optional tool paths: .local/verify-tools.json; see docs/development/LOCAL_DEVELOPMENT.md.
No dependency installation, service startup, real API calls, or Git writes.
Use -Offline to prevent Maven dependency downloads (requires cached dependencies).
'@
    exit 0
}

$groups = @{
    backend = @(
        'com.sharkat.aiagent.FocusBuddyApplicationTests'
        'com.sharkat.aiagent.focusbuddy.identity.LocalIdentityTest'
        'com.sharkat.aiagent.focusbuddy.auth.ReleaseSecurityTest'
        'com.sharkat.aiagent.focusbuddy.auth.LocalCorsTest'
        'com.sharkat.aiagent.focusbuddy.auth.LocalIdentitySecurityTest'
        'com.sharkat.aiagent.focusbuddy.service.BusinessInputTest'
        'com.sharkat.aiagent.focusbuddy.service.BusinessDataConfigurationTest'
        'com.sharkat.aiagent.focusbuddy.service.UserPreferenceServiceTest'
        'com.sharkat.aiagent.focusbuddy.service.TaskHistoryServiceTest'
        'com.sharkat.aiagent.focusbuddy.service.EvidenceValidationServiceTest'
        'com.sharkat.aiagent.focusbuddy.service.TaskEventServiceTest'
        'com.sharkat.aiagent.focusbuddy.service.StatisticsServiceTest'
        'com.sharkat.aiagent.focusbuddy.schedule.SchedulePlannerTest'
        'com.sharkat.aiagent.focusbuddy.schedule.ScheduleServiceScopeTest'
        'com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanPlannerTest'
        'com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanServiceTest'
        'com.sharkat.aiagent.focusbuddy.controller.TodayPlanControllerTest'
        'com.sharkat.aiagent.focusbuddy.dto.FocusBuddyAgentOutputTest'
        'com.sharkat.aiagent.focusbuddy.dto.UserPreferenceWriteRequestTest'
        'com.sharkat.aiagent.focusbuddy.service.FocusTimingTest'
        'com.sharkat.aiagent.focusbuddy.service.FocusSessionExpiryJobTest'
        'com.sharkat.aiagent.focusbuddy.tool.TaskStatusToolTest'
        'com.sharkat.aiagent.focusbuddy.tool.UserPreferenceToolTest'
        'com.sharkat.aiagent.focusbuddy.tool.RecentTaskRecordsToolTest'
        'com.sharkat.aiagent.focusbuddy.tool.CreateMicroTaskToolTest'
        'com.sharkat.aiagent.focusbuddy.controller.TaskControllerTest'
        'com.sharkat.aiagent.focusbuddy.controller.UserPreferenceControllerTest'
        'com.sharkat.aiagent.focusbuddy.controller.TaskEventControllerTest'
        'com.sharkat.aiagent.focusbuddy.controller.StatisticsControllerTest'
        'com.sharkat.aiagent.focusbuddy.controller.SessionControllerTest'
        'com.sharkat.aiagent.focusbuddy.controller.TaskSessionControllerTest'
        'com.sharkat.aiagent.focusbuddy.service.TaskSuggestionServiceTest'
        'com.sharkat.aiagent.focusbuddy.controller.TaskSuggestionControllerTest'
        'com.sharkat.aiagent.focusbuddy.agent.QwenTaskSuggestionModelTest'
        'com.sharkat.aiagent.focusbuddy.agent.QwenScheduleModelTest'
        'com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentTest'
        'com.sharkat.aiagent.focusbuddy.agent.AgentOutputGuardTest'
        'com.sharkat.aiagent.focusbuddy.agent.FocusBuddyEvidenceTest'
        'com.sharkat.aiagent.focusbuddy.agent.FocusBuddyPromptContextTest'
        'com.sharkat.aiagent.focusbuddy.dto.FocusBuddyChatRequestTest'
        'com.sharkat.aiagent.focusbuddy.agent.FocusBuddyAgentConfigurationTest'
        'com.sharkat.aiagent.focusbuddy.controller.FocusBuddyChatControllerTest'
        'com.sharkat.aiagent.focusbuddy.redis.RedisUserJobRateLimiterTest'
        'com.sharkat.aiagent.focusbuddy.redis.RedisGlobalModelRateLimiterTest'
        'com.sharkat.aiagent.focusbuddy.service.AiJobUsageServiceTest'
        'com.sharkat.aiagent.focusbuddy.eval.FocusBuddyEvalTest'
    )
    postgres = @(
        'com.sharkat.aiagent.focusbuddy.repository.AppUserRepositoryPostgresTest'
        'com.sharkat.aiagent.focusbuddy.repository.UserPreferenceRepositoryPostgresTest'
        'com.sharkat.aiagent.focusbuddy.controller.UserPreferenceApiPostgresTest'
        'com.sharkat.aiagent.focusbuddy.controller.Phase2MemoryAcceptancePostgresTest'
        'com.sharkat.aiagent.focusbuddy.service.BusinessDataPostgresTest'
        'com.sharkat.aiagent.focusbuddy.service.TaskHistoryPostgresTest'
        'com.sharkat.aiagent.focusbuddy.controller.TaskApiPostgresTest'
        'com.sharkat.aiagent.focusbuddy.service.FocusSessionPostgresTest'
        'com.sharkat.aiagent.focusbuddy.service.FailureRecoveryPostgresTest'
        'com.sharkat.aiagent.focusbuddy.todayplan.TodayPlanPostgresTest'
    )
}

function Invoke-Checked {
    param([string]$Command, [string[]]$Arguments, [string]$Label)
    Write-Host "[RUN] $Label"
    $global:LASTEXITCODE = 0
    & $Command @Arguments | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "$Label failed (exit $LASTEXITCODE)." }
}

function Resolve-Tool {
    param([string]$Command)
    $resolved = Get-Command $Command -CommandType Application, ExternalScript -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $resolved) { throw 'Tool not found. Configure .local/verify-tools.json; see docs/development/LOCAL_DEVELOPMENT.md.' }
    return $resolved.Source
}

function Read-TestReports {
    param([string[]]$Classes, [string]$Suffix)
    $counts = @{ tests = 0; failures = 0; errors = 0; skipped = 0 }
    foreach ($testClass in $Classes) {
        # A unique suffix prevents old or concurrent runs from supplying this run's evidence.
        $report = Join-Path $serverRoot "target/surefire-reports/TEST-$testClass-$Suffix.xml"
        if (-not (Test-Path -LiteralPath $report)) { throw "Missing current test report for $testClass." }
        [xml]$xml = Get-Content -LiteralPath $report -Raw
        $suite = $xml.testsuite
        foreach ($key in @('tests', 'failures', 'errors', 'skipped')) {
            $value = 0
            if (-not [int]::TryParse($suite.GetAttribute($key), [ref]$value) -or $value -lt 0) {
                throw "Invalid test counts for $testClass."
            }
            $counts[$key] += $value
        }
        if ([int]$suite.tests -eq 0 -or [int]$suite.skipped -gt 0 -or [int]$suite.failures -gt 0 -or [int]$suite.errors -gt 0) {
            throw "Tests were empty, skipped, or failed in $testClass; verification is not PASS."
        }
    }
    return $counts
}

$runId = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
$resultDirectory = Join-Path $projectRoot "tmp/run/verify/$Mode-$runId"
$result = [ordered]@{
    mode = $Mode
    status = 'BLOCKED'
    startedAtUtc = [DateTime]::UtcNow.ToString('o')
    finishedAtUtc = $null
    steps = @()
    tests = $null
    failures = $null
    errors = $null
    skipped = $null
    testClasses = @(if ($Mode -ne 'frontend') { $groups[$Mode] })
    reportSuffix = $runId
    message = ''
}
$exitCode = 2
$originalPath = $env:PATH
Push-Location $projectRoot
try {
    New-Item -ItemType Directory -Force -Path $resultDirectory | Out-Null
    $localConfig = Join-Path $projectRoot '.local/verify-tools.json'
    if (Test-Path -LiteralPath $localConfig) {
        $settings = Get-Content -LiteralPath $localConfig -Raw | ConvertFrom-Json
        foreach ($key in @('MavenCommand', 'MavenRepository', 'NodeCommand', 'NpmCliPath')) {
            if (-not (Get-Variable -Name $key -ValueOnly) -and $settings.$key) {
                Set-Variable -Name $key -Value ([string]$settings.$key)
            }
        }
    }

    if ($MavenRepository) {
        $MavenRepository = [IO.Path]::GetFullPath($MavenRepository, $projectRoot)
    }

    if ($Mode -eq 'postgres') {
        if ($env:FOCUSBUDDY_PG_TEST -cne 'true') { throw 'Set FOCUSBUDDY_PG_TEST=true explicitly before running postgres.' }
        if ($env:FOCUSBUDDY_TEST_JDBC_URL -cne 'jdbc:postgresql://127.0.0.1:5432/sharkat') {
            throw 'Postgres tests only allow the documented local sharkat target; check FOCUSBUDDY_TEST_JDBC_URL.'
        }
        foreach ($name in @('FOCUSBUDDY_TEST_JDBC_USERNAME', 'FOCUSBUDDY_TEST_JDBC_PASSWORD')) {
            if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) { throw "Missing $name (value is not logged)." }
        }
        Write-Host '[SCOPE] Real PostgreSQL; each test creates and removes only its own random schema.'
    }

    if ($Mode -eq 'eval') {
        $evalOutputDir = $resultDirectory
        if ($PSBoundParameters.ContainsKey('EvalOutputDirectory')) {
            $evalOutputDir = [IO.Path]::GetFullPath($EvalOutputDirectory, $projectRoot)
            $tmpRoot = [IO.Path]::GetFullPath((Join-Path $projectRoot 'tmp'))
            $tmpPrefix = $tmpRoot + [IO.Path]::DirectorySeparatorChar
            if (-not [IO.Path]::TrimEndingDirectorySeparator($evalOutputDir).StartsWith($tmpPrefix, [StringComparison]::OrdinalIgnoreCase)) {
                throw '-EvalOutputDirectory must be strictly inside the project tmp directory.'
            }
            for ($path = $evalOutputDir; $path.Length -ge $tmpRoot.Length; $path = [IO.Path]::GetDirectoryName($path)) {
                $item = Get-Item -LiteralPath $path -Force -ErrorAction SilentlyContinue
                if ($item -and ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                    throw '-EvalOutputDirectory must not traverse a symbolic link or junction inside tmp.'
                }
            }
            New-Item -ItemType Directory -Force -Path $evalOutputDir | Out-Null
        }
        if (-not $MavenCommand) {
            $installed = Get-Command 'mvn.cmd' -ErrorAction SilentlyContinue
            $MavenCommand = if ($installed) { $installed.Source } else { Join-Path $serverRoot 'mvnw.cmd' }
        }
        if (-not $MavenRepository) { $MavenRepository = Join-Path $projectRoot 'tmp/build-check/repository' }
        if (-not $NodeCommand) { $NodeCommand = 'node' }
        $mavenTool = Resolve-Tool $MavenCommand
        $nodeTool = if ($EvalSuite -eq 'agent') { Resolve-Tool $NodeCommand }
        $exitCode = 1
        $evaluation = & (Join-Path $PSScriptRoot 'agent-eval.ps1') -MavenCommand $mavenTool -NodeCommand $nodeTool `
            -MavenRepository $MavenRepository -RunId $runId -OutputDirectory $evalOutputDir `
            -WithPostgres:$EvalPostgres -Baseline $EvalBaseline -CompareTo $EvalCompareTo -Suite $EvalSuite `
            -EvalJvmProps $normalizedEvalJvmProps
        $result.tests = $evaluation.counts.total
        $result.failures = $evaluation.counts.FAIL
        $result.errors = $evaluation.counts.ERROR
        $result.skipped = $evaluation.counts.SKIPPED
        $result.steps += 'Agent evaluation report and Markdown summary generated'
        Write-Host "Evaluation: $evalOutputDir/report.json"
        if ($evaluation.status -eq 'ERROR') { throw 'Evaluation evidence is incomplete or a runner failed. See report.json.' }
        if ($evaluation.status -eq 'FAIL') { throw 'One or more evaluation assertions failed. See report.json.' }
    } elseif ($Mode -eq 'frontend') {
        if (-not $NodeCommand) { $NodeCommand = 'node' }
        $NodeCommand = Resolve-Tool $NodeCommand
        $env:PATH = (Split-Path -Parent $NodeCommand) + ';' + $originalPath
        if ($NpmCliPath) {
            if (-not (Test-Path -LiteralPath $NpmCliPath -PathType Leaf)) { throw 'NpmCliPath does not exist.' }
            $npmTool = $NodeCommand
            $npmArguments = @($NpmCliPath, 'run', 'build')
        } else {
            $npmTool = Resolve-Tool 'npm.cmd'
            $npmArguments = @('run', 'build')
        }
        Set-Location (Join-Path $projectRoot 'client')
        if (-not (Test-Path -LiteralPath 'node_modules' -PathType Container)) {
            throw 'Frontend dependencies missing. Run npm ci --no-audit --no-fund in the frontend directory first.'
        }
        $exitCode = 1
        $nodeReport = Join-Path $resultDirectory 'node-tests.xml'
        Invoke-Checked $NodeCommand @('--test', '--test-reporter=junit', "--test-reporter-destination=$nodeReport",
            'test/contracts.test.js', 'test/routes.test.js', 'test/focusbuddyApi.test.js', 'test/chatStream.test.js',
            'test/home.test.js', 'test/candidateGuidance.test.js', 'test/draftShelf.test.js', 'test/taskWorkspace.test.js', 'test/taskConfirmation.test.js',
            'test/tasksProgress.test.js', 'test/taskFeedback.test.js', 'test/focusSession.test.js', 'test/focusImmersive.test.js',
            'test/scheduleWindows.test.js', 'test/scheduleMove.test.js', 'test/scheduleEdit.test.js', 'test/scheduleTime.test.js',
            'test/scheduleRedesign.test.js', 'test/todayPlan.test.js',
            'test/scheduleReminders.test.js', 'test/scheduleJobs.test.js', 'test/scheduleIssues.test.js', 'test/datePicker.test.js',
            'test/historyModule.test.js', 'test/historyComponents.test.js', 'test/historyReview.test.js',
            'test/preferences.test.js', 'test/account.test.js', 'test/demoRuntime.test.js') 'Frontend Node tests'
        if (-not (Test-Path -LiteralPath $nodeReport)) { throw 'Missing current Node test report.' }
        [xml]$nodeXml = Get-Content -LiteralPath $nodeReport -Raw
        $result.tests = $nodeXml.SelectNodes('//testcase').Count
        $result.failures = $nodeXml.SelectNodes('//testcase/failure').Count
        $result.errors = $nodeXml.SelectNodes('//testcase/error').Count
        $result.skipped = $nodeXml.SelectNodes('//testcase/skipped').Count
        if ($result.tests -eq 0 -or $result.failures -gt 0 -or $result.errors -gt 0 -or $result.skipped -gt 0) {
            throw 'Node tests were empty, skipped, or failed; verification is not PASS.'
        }
        Write-Host ("[COUNTS] tests={0}, failures={1}, errors={2}, skipped={3}" -f $result.tests, $result.failures, $result.errors, $result.skipped)
        $result.steps += 'Frontend Node tests passed'
        Invoke-Checked $npmTool $npmArguments 'Frontend Vite build'
        $result.steps += 'Frontend Vite build passed'
    } else {
        if (-not $MavenCommand) {
            $MavenCommand = Join-Path $serverRoot 'mvnw.cmd'
        }
        $MavenCommand = Resolve-Tool $MavenCommand
        if (-not $MavenRepository) { $MavenRepository = Join-Path $projectRoot 'tmp/build-check/repository' }
        $arguments = @('--batch-mode', '--no-transfer-progress', "-Dmaven.repo.local=$MavenRepository",
            ('-Dtest=' + ($groups[$Mode] -join ',')), "-Dsurefire.reportNameSuffix=$runId", 'test')
        if ((Split-Path -Leaf $MavenCommand) -eq 'mvnw.cmd') {
            $arguments = @('-s', '.mvn/settings.xml', '-Dapi.version=1.44') + $arguments
        }
        if ($Offline) { $arguments = @('--offline') + $arguments }
        $exitCode = 1
        Set-Location $serverRoot
        Invoke-Checked $MavenCommand $arguments "$Mode Java tests"
        $counts = Read-TestReports $groups[$Mode] $runId
        foreach ($key in @('tests', 'failures', 'errors', 'skipped')) { $result[$key] = $counts[$key] }
        $result.steps += "$Mode Java tests and fresh reports checked"
        Write-Host ("[COUNTS] tests={0}, failures={1}, errors={2}, skipped={3}" -f $result.tests, $result.failures, $result.errors, $result.skipped)
    }
    $result.status = 'PASS'
    $result.message = 'Only the selected checks passed; browser, startup, real model, and deployment are separate checks.'
    $exitCode = 0
} catch {
    $result.status = if ($exitCode -eq 2) { 'BLOCKED' } else { 'FAIL' }
    $result.message = $_.Exception.Message
} finally {
    $env:PATH = $originalPath
    Pop-Location
    $result.finishedAtUtc = [DateTime]::UtcNow.ToString('o')
    if (Test-Path -LiteralPath $resultDirectory) {
        $result | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $resultDirectory 'summary.json') -Encoding UTF8
    }
}
Write-Output "[$($result.status)] $Mode - $($result.message)"
Write-Output "Result: $resultDirectory/summary.json"
exit $exitCode
