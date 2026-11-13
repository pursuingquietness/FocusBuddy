#Requires -Version 7.0
# No Pester dependency. All writes stay inside this disposable Git fixture.
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$fixture = Join-Path (Split-Path -Parent $PSScriptRoot) ('tmp/release-self-test/' + [guid]::NewGuid().ToString('N'))
$repo = Join-Path $fixture 'repo'
$feature = Join-Path $fixture 'feature worktree'
$frontend = Join-Path $repo 'client'
$checker = Join-Path $repo 'scripts/check-release.ps1'
$checks = 0
New-Item -ItemType Directory -Path (Split-Path -Parent $checker), $frontend, (Join-Path $repo 'server'), (Join-Path $fixture 'no-hooks') -Force | Out-Null
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'check-release.ps1') -Destination $checker

function Invoke-FixtureGit([string[]]$Arguments, [string]$Directory = $repo) {
    $output = & git --no-optional-locks -C $Directory @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "Fixture Git failed: $($Arguments -join ' ')`n$($output -join "`n")" }
    $output
}

function Get-FixtureState {
    $common = @(
        Invoke-FixtureGit @('for-each-ref', '--format=%(refname) %(objectname)')
        Invoke-FixtureGit @('worktree', 'list', '--porcelain')
    )
    foreach ($directory in @($repo, $feature)) {
        $index = Invoke-FixtureGit @('rev-parse', '--path-format=absolute', '--git-path', 'index') $directory
        $common += (Get-FileHash -LiteralPath $index).Hash
        $common += @(Invoke-FixtureGit @('status', '--porcelain=v1', '--untracked-files=all') $directory)
    }
    $common -join "`n"
}

function Assert-Check([string]$Name, [int]$ExitCode, [string[]]$Patterns,
                      [string]$PreviousTag = 'v0.4.0', [string[]]$RequiredRefs = @()) {
    $before = Get-FixtureState
    $output = @(& $checker -PreviousTag $PreviousTag -RequiredRefs $RequiredRefs)
    $actualExit = $LASTEXITCODE
    $combined = $output -join "`n"
    if ($actualExit -ne $ExitCode) { throw "Unexpected exit for $Name ($actualExit).`n$combined" }
    foreach ($pattern in $Patterns) {
        if ($combined -notmatch $pattern) { throw "Missing '$pattern' for $Name.`n$combined" }
    }
    if ((Get-FixtureState) -cne $before) { throw "Checker changed Git state for $Name." }
    $script:checks++
    Write-Output "[PASS] $Name"
}

Invoke-FixtureGit @('init', '--initial-branch=integration') | Out-Null
Invoke-FixtureGit @('config', 'user.name', 'FocusBuddy Release Fixture')
Invoke-FixtureGit @('config', 'user.email', 'fixture@example.invalid')
Invoke-FixtureGit @('config', 'commit.gpgsign', 'false')
Invoke-FixtureGit @('config', 'core.autocrlf', 'false')
Invoke-FixtureGit @('config', 'core.hooksPath', (Join-Path $fixture 'no-hooks'))
'<project><version>0.4.1-SNAPSHOT</version></project>' | Set-Content -LiteralPath (Join-Path $repo 'server/pom.xml')
'{"version":"0.4.1"}' | Set-Content -LiteralPath (Join-Path $frontend 'package.json')
$lockPath = Join-Path $frontend 'package-lock.json'
$lock = '{"version":"0.4.1","packages":{"":{"version":"0.4.1"}}}'
$lock | Set-Content -LiteralPath $lockPath
Invoke-FixtureGit @('add', '--', 'server/pom.xml', 'scripts/check-release.ps1', 'client')
Invoke-FixtureGit @('commit', '-m', 'Fixture baseline') | Out-Null
Invoke-FixtureGit @('tag', '-a', 'v0.4.0', '-m', 'Previous fixture release')
Invoke-FixtureGit @('worktree', 'add', '-b', 'feature/pending', $feature) | Out-Null
Assert-Check 'clean release and required ancestor' 0 @('\[PASS\] v0.4.1', "required 'integration' is an ancestor", 'feature worktree is clean') -RequiredRefs 'integration'
Assert-Check 'missing previous tag' 1 @('v0.3.8 is missing') -PreviousTag 'v0.3.8'
Assert-Check 'unknown required ref' 1 @('cannot be resolved') -RequiredRefs 'feature/unknown'

'feature' | Set-Content -LiteralPath (Join-Path $feature 'feature.txt')
Invoke-FixtureGit @('add', '--', 'feature.txt') $feature
Invoke-FixtureGit @('commit', '-m', 'Feature patch') $feature | Out-Null
$featureCommit = Invoke-FixtureGit @('rev-parse', 'HEAD') $feature
Invoke-FixtureGit @('tag', 'v0.3.9') $feature
'local only' | Set-Content -LiteralPath (Join-Path $feature 'draft.txt')
Assert-Check 'optional unmerged branch and dirty linked worktree' 0 @('\[PASS\]', 'outside HEAD ancestry: feature/pending', 'feature worktree is dirty .*untracked=1')
Assert-Check 'previous tag outside HEAD ancestry' 1 @('v0.3.9 is not an ancestor') -PreviousTag 'v0.3.9'
Assert-Check 'required branch missing' 1 @("required ref 'feature/pending' lacks proven coverage") -RequiredRefs 'feature/pending'

'integration' | Set-Content -LiteralPath (Join-Path $repo 'integration.txt')
Invoke-FixtureGit @('add', '--', 'integration.txt')
Invoke-FixtureGit @('commit', '-m', 'Integration-only patch') | Out-Null
Invoke-FixtureGit @('cherry-pick', $featureCommit) | Out-Null
if ((Invoke-FixtureGit @('rev-parse', 'HEAD')) -eq $featureCommit) { throw 'Cherry-pick fixture must have a different hash.' }
Assert-Check 'equivalent cherry-pick by branch and commit' 0 @("required 'feature/pending' is covered", "required '$featureCommit' is covered") -RequiredRefs 'feature/pending', $featureCommit

'additional work' | Set-Content -LiteralPath (Join-Path $feature 'later.txt')
Invoke-FixtureGit @('add', '--', 'later.txt') $feature
Invoke-FixtureGit @('commit', '-m', 'Additional feature patch') $feature | Out-Null
Assert-Check 'only requested commit is covered' 0 @("required '$featureCommit' is covered") -RequiredRefs $featureCommit
Assert-Check 'partially cherry-picked branch blocks release' 1 @('lacks proven coverage') -RequiredRefs 'feature/pending'

'{"version":"0.4.1","packages":{"":{"version":"0.4.2"}}}' | Set-Content -LiteralPath $lockPath
Assert-Check 'inconsistent lock root and modified candidate' 1 @('Version mismatch', 'Current worktree is dirty .*tracked=1')
$lock | Set-Content -LiteralPath $lockPath
'draft' | Set-Content -LiteralPath (Join-Path $repo 'draft.txt')
Assert-Check 'untracked candidate file' 1 @('Current worktree is dirty .*untracked=1')
Invoke-FixtureGit @('add', '--', 'draft.txt')
Invoke-FixtureGit @('commit', '-m', 'Record fixture draft') | Out-Null

Invoke-FixtureGit @('tag', 'v0.4.1')
Assert-Check 'duplicate target tag' 1 @('Target tag v0.4.1 already exists')
Invoke-FixtureGit @('merge', '--no-ff', '--no-commit', 'feature/pending') | Out-Null
Assert-Check 'in-progress merge blocks release' 1 @('Git operation in progress: MERGE_HEAD')

Write-Output "[PASS] $checks release-check scenarios; fixture: $fixture"
