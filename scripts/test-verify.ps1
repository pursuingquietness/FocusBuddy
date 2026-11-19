# No Pester dependency: exercise the entry point in an isolated fake project.
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$entryPoint = Join-Path $PSScriptRoot 'verify.ps1'
if (-not (Test-Path -LiteralPath $entryPoint)) { throw 'Missing verification entry point: scripts/verify.ps1' }
$fixture = Join-Path $projectRoot ('tmp/verify-self-test/' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path (Join-Path $fixture 'scripts'), (Join-Path $fixture '.local'), (Join-Path $fixture 'client/node_modules'), (Join-Path $fixture 'server') | Out-Null
Copy-Item -LiteralPath $entryPoint -Destination (Join-Path $fixture 'scripts/verify.ps1')
$fakeTool = Join-Path $fixture 'fake-tool.ps1'
@'
$ErrorActionPreference = 'Stop'
Add-Content -LiteralPath $env:VERIFY_SELFTEST_TRACE -Value ($args -join ' ')
if ($env:VERIFY_SELFTEST_FAIL -eq 'test' -and $args -contains '--test') { exit 9 }
if ($env:VERIFY_SELFTEST_FAIL -eq 'maven') { exit 8 }
if ($args -contains '--test' -and $env:VERIFY_SELFTEST_FAIL -ne 'missing-report') {
    $destination = ($args | Where-Object { $_ -like '--test-reporter-destination=*' }) -replace '^--test-reporter-destination=', ''
    if ($destination) {
        $case = if ($env:VERIFY_SELFTEST_FAIL -eq 'skipped') { '<testcase name="fixture"><skipped /></testcase>' } else { '<testcase name="fixture" />' }
        Set-Content -LiteralPath $destination -Value ('<testsuites><testsuite>' + $case + '</testsuite></testsuites>')
    }
}
$selector = @($args | Where-Object { $_ -like '-Dtest=*' })
if ($selector.Count -gt 0) {
    $suffix = ($args | Where-Object { $_ -like '-Dsurefire.reportNameSuffix=*' }) -replace '^-Dsurefire.reportNameSuffix=', ''
    $reportDir = Join-Path (Get-Location) 'target/surefire-reports'
    New-Item -ItemType Directory -Force -Path $reportDir | Out-Null
    foreach ($testClass in ($selector[0].Substring(7) -split ',')) {
        if ($env:VERIFY_SELFTEST_FAIL -eq 'missing-report') { continue }
        $skipped = if ($env:VERIFY_SELFTEST_FAIL -eq 'skipped') { 1 } else { 0 }
        $xml = '<testsuite name="' + $testClass + '" tests="2" errors="0" failures="0" skipped="' + $skipped + '" />'
        Set-Content -LiteralPath (Join-Path $reportDir ('TEST-' + $testClass + '-' + $suffix + '.xml')) -Value $xml
    }
}
exit 0
'@ | Set-Content -LiteralPath $fakeTool -Encoding UTF8
@{ MavenCommand = $fakeTool; NodeCommand = $fakeTool; NpmCliPath = $fakeTool } |
    ConvertTo-Json | Set-Content -LiteralPath (Join-Path $fixture '.local/verify-tools.json') -Encoding UTF8
$shell = (Get-Process -Id $PID).Path
$savedEnvironment = @{}
$variableNames = @('VERIFY_SELFTEST_TRACE', 'VERIFY_SELFTEST_FAIL', 'FOCUSBUDDY_PG_TEST', 'FOCUSBUDDY_TEST_JDBC_URL', 'FOCUSBUDDY_TEST_JDBC_USERNAME', 'FOCUSBUDDY_TEST_JDBC_PASSWORD')
foreach ($name in $variableNames) { $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name) }
$env:VERIFY_SELFTEST_TRACE = Join-Path $fixture 'calls.txt'
$checks = 0

function Assert-Run {
    param([string]$Mode, [int]$ExpectedCode, [string]$ExpectedStatus)
    # Run outside the project to catch accidental dependence on the caller's directory.
    Push-Location ([IO.Path]::GetTempPath())
    try {
        $output = & $shell -NoProfile -File (Join-Path $fixture 'scripts/verify.ps1') $Mode 2>&1
        $code = $LASTEXITCODE
    } finally { Pop-Location }
    if ($code -ne $ExpectedCode -or ($output -join "`n") -notmatch "\[$ExpectedStatus\]") {
        throw "Unexpected result for ${Mode}: exit=$code; $($output -join "`n")"
    }
    $script:checks++
}

try {
    $env:VERIFY_SELFTEST_FAIL = ''
    Assert-Run 'help' 0 'HELP'
    if (Test-Path -LiteralPath $env:VERIFY_SELFTEST_TRACE) { throw 'Help must not run tools.' }
    foreach ($mode in @('backend', 'frontend')) { Assert-Run $mode 0 'PASS' }
    $backend = Get-ChildItem -LiteralPath (Join-Path $fixture 'tmp/run/verify') -Filter 'summary.json' -Recurse |
        ForEach-Object { Get-Content -LiteralPath $_.FullName -Raw | ConvertFrom-Json } |
        Where-Object mode -eq 'backend'
    if ($backend.tests -le 0 -or $backend.skipped -ne 0) { throw 'Successful reports must contain real test counts.' }

    $env:VERIFY_SELFTEST_FAIL = 'maven'
    Assert-Run 'backend' 1 'FAIL'
    $env:VERIFY_SELFTEST_FAIL = 'skipped'
    Assert-Run 'backend' 1 'FAIL'
    $env:VERIFY_SELFTEST_FAIL = 'missing-report'
    Assert-Run 'backend' 1 'FAIL'

    $env:VERIFY_SELFTEST_FAIL = 'test'
    Set-Content -LiteralPath $env:VERIFY_SELFTEST_TRACE -Value ''
    Assert-Run 'frontend' 1 'FAIL'
    if ((Get-Content -LiteralPath $env:VERIFY_SELFTEST_TRACE -Raw) -match 'run build') { throw 'A failed frontend test must stop the build.' }
    $env:VERIFY_SELFTEST_FAIL = 'skipped'
    Assert-Run 'frontend' 1 'FAIL'
    $env:VERIFY_SELFTEST_FAIL = 'missing-report'
    Assert-Run 'frontend' 1 'FAIL'

    $env:VERIFY_SELFTEST_FAIL = ''
    $env:FOCUSBUDDY_PG_TEST = ''
    Set-Content -LiteralPath $env:VERIFY_SELFTEST_TRACE -Value ''
    Assert-Run 'postgres' 2 'BLOCKED'
    if (-not [string]::IsNullOrWhiteSpace((Get-Content -LiteralPath $env:VERIFY_SELFTEST_TRACE -Raw))) { throw 'Missing database opt-in must stop before Maven.' }
    $env:FOCUSBUDDY_PG_TEST = 'true'
    $env:FOCUSBUDDY_TEST_JDBC_URL = 'jdbc:postgresql://remote.invalid:5432/sharkat'
    $env:FOCUSBUDDY_TEST_JDBC_USERNAME = 'fixture'
    $env:FOCUSBUDDY_TEST_JDBC_PASSWORD = 'fixture-only'
    Assert-Run 'postgres' 2 'BLOCKED'
    $env:FOCUSBUDDY_TEST_JDBC_URL = 'jdbc:postgresql://127.0.0.1:5432/sharkat'
    Assert-Run 'postgres' 0 'PASS'
    Write-Output "[PASS] $checks verification entry-point checks; fixture: $fixture"
} finally {
    foreach ($name in $variableNames) { [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name]) }
}
