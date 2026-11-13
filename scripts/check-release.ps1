#Requires -Version 7.0
<#
.SYNOPSIS
Checks the local FocusBuddy release candidate without changing Git or its worktrees.
.EXAMPLE
.\scripts\check-release.ps1 -PreviousTag v0.4.0 -RequiredRefs 'codex/focusbuddy-frontend-security','07360ff'
#>
[CmdletBinding()]
param(
    [string]$PreviousTag,
    [string[]]$RequiredRefs = @()
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = Split-Path -Parent $PSScriptRoot
$versionPattern = '(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)'
$blockers = [System.Collections.Generic.List[string]]::new()

function Invoke-ReleaseGit([string[]]$Arguments, [string]$Worktree = $root) {
    $lines = @(& git --no-optional-locks -c core.fsmonitor=false -C $Worktree @Arguments 2>$null)
    [pscustomobject]@{ Code = $LASTEXITCODE; Lines = $lines }
}

function Resolve-Commit([string]$Ref) {
    $result = Invoke-ReleaseGit @('rev-parse', '--verify', '--quiet', '--end-of-options', "${Ref}^{commit}")
    if ($result.Code -eq 0) { $result.Lines[0] }
}

function Test-Ancestor([string]$Commit, [string]$Head) {
    $result = Invoke-ReleaseGit @('merge-base', '--is-ancestor', $Commit, $Head)
    if ($result.Code -notin 0, 1) { throw "Git could not compare $Commit and $Head." }
    $result.Code -eq 0
}

function Get-StatusCounts($Status) {
    $untracked = @($Status.Lines | Where-Object { $_.StartsWith('?? ') }).Count
    "tracked=$($Status.Lines.Count - $untracked), untracked=$untracked"
}

function Read-ProjectVersion {
    [xml]$pom = Get-Content -LiteralPath (Join-Path $root 'server/pom.xml') -Raw
    $frontend = Join-Path $root 'client'
    $manifest = Get-Content -LiteralPath (Join-Path $frontend 'package.json') -Raw | ConvertFrom-Json -AsHashtable
    $lock = Get-Content -LiteralPath (Join-Path $frontend 'package-lock.json') -Raw | ConvertFrom-Json -AsHashtable
    [pscustomobject]@{
        Backend = [string]$pom.project.version
        Frontend = $manifest.version
        Lock = $lock.version
        LockRoot = $lock.packages?['']?.version
    }
}

try {
    $head = Resolve-Commit 'HEAD'
    if (-not $head) { throw 'Cannot identify the current Git HEAD.' }
    $branch = Invoke-ReleaseGit @('symbolic-ref', '--quiet', '--short', 'HEAD')
    if ($branch.Code -eq 0) {
        Write-Output "[INFO] branch=$($branch.Lines[0]) HEAD=$head"
    } else {
        Write-Output "[INFO] detached HEAD=$head"
        $blockers.Add('Check out the designated integration branch before release.')
    }

    $statusArgs = @('status', '--porcelain=v1', '--untracked-files=normal', '--ignore-submodules=none')
    $status = Invoke-ReleaseGit $statusArgs
    if ($status.Code -ne 0) { throw 'Cannot read current worktree status.' }
    if ($status.Lines.Count) { $blockers.Add("Current worktree is dirty ($(Get-StatusCounts $status)).") }
    $gitState = Invoke-ReleaseGit @('rev-parse', '--path-format=absolute',
        '--git-path', 'MERGE_HEAD', '--git-path', 'CHERRY_PICK_HEAD', '--git-path', 'REVERT_HEAD',
        '--git-path', 'rebase-merge', '--git-path', 'rebase-apply', '--git-path', 'BISECT_START',
        '--git-path', 'sequencer')
    if ($gitState.Code -ne 0) { throw 'Cannot inspect in-progress Git operations.' }
    foreach ($path in $gitState.Lines) {
        if (Test-Path -LiteralPath $path) { $blockers.Add("Git operation in progress: $(Split-Path -Leaf $path).") }
    }

    try {
        $versions = Read-ProjectVersion
        if ($versions.Frontend -isnot [string] -or $versions.Frontend -cnotmatch "^$versionPattern$" -or
            $versions.Backend -cnotmatch "^$versionPattern(?:-SNAPSHOT)?$" -or
            ($versions.Backend -creplace '-SNAPSHOT$', '') -cne $versions.Frontend -or
            $versions.Lock -cne $versions.Frontend -or $versions.LockRoot -cne $versions.Frontend) {
            $blockers.Add('Version mismatch or invalid version in server/pom.xml, client/package.json or client/package-lock.json (top level and packages[""]).')
        }
        if ($versions.Frontend -is [string] -and $versions.Frontend -cmatch "^$versionPattern$") {
            $target = [version]$versions.Frontend
            $targetTag = "v$target"
            Write-Output "[INFO] candidate=$targetTag"
            $tagExists = Invoke-ReleaseGit @('show-ref', '--verify', '--quiet', "refs/tags/$targetTag")
            if ($tagExists.Code -eq 0) { $blockers.Add("Target tag $targetTag already exists.") }
            elseif ($tagExists.Code -ne 1) { throw 'Cannot check for the target tag.' }
        }
    } catch {
        $blockers.Add('Cannot validate project version files or the target tag.')
    }

    if ($PreviousTag -cnotmatch "^v$versionPattern$") {
        $blockers.Add('Specify the previous release tag with -PreviousTag vX.Y.Z.')
    } else {
        $previousCommit = Resolve-Commit "refs/tags/$PreviousTag"
        if (-not $previousCommit) { $blockers.Add("Previous release tag $PreviousTag is missing or does not point to a commit.") }
        elseif (-not (Test-Ancestor $previousCommit $head)) { $blockers.Add("Previous release tag $PreviousTag is not an ancestor of HEAD.") }
        if ($target -and [version]($PreviousTag.Substring(1)) -ge $target) {
            $blockers.Add("Previous release tag $PreviousTag must be older than $targetTag.")
        }
    }

    $branches = Invoke-ReleaseGit @('for-each-ref', '--format=%(refname)', 'refs/heads/')
    if ($branches.Code -ne 0) { throw 'Cannot enumerate local branches.' }
    foreach ($ref in ($RequiredRefs | Select-Object -Unique)) {
        $branchRef = if ($ref.StartsWith('refs/heads/')) { $ref } else { "refs/heads/$ref" }
        $isBranch = $branches.Lines -ccontains $branchRef
        $commit = if ($isBranch) { Resolve-Commit $branchRef }
                  elseif ($ref -cmatch '^[0-9a-f]{7,64}$') { Resolve-Commit $ref }
        if (-not $commit) {
            $blockers.Add("Required ref '$ref' cannot be resolved to a local branch or commit.")
            continue
        }
        if (Test-Ancestor $commit $head) { Write-Output "[INFO] required '$ref' is an ancestor."; continue }

        # git cherry omits merge and empty commits. Require positive proof for each needed commit.
        $cherry = Invoke-ReleaseGit @('cherry', $head, $commit)
        $needed = if ($isBranch) { Invoke-ReleaseGit @('rev-list', "$head..$commit") }
                  else { [pscustomobject]@{ Code = 0; Lines = @($commit) } }
        $equivalent = @($cherry.Lines | Where-Object { $_.StartsWith('- ') } | ForEach-Object { $_.Substring(2) })
        $unproven = @($needed.Lines | Where-Object { $_ -cnotin $equivalent })
        if ($cherry.Code -eq 0 -and $needed.Code -eq 0 -and $needed.Lines.Count -gt 0 -and -not $unproven.Count) {
            Write-Output "[INFO] required '$ref' is covered by equivalent patches."
        } else {
            $blockers.Add("Required ref '$ref' lacks proven coverage; review missing or changed patches manually.")
        }
    }
    if (-not $RequiredRefs.Count) { Write-Output '[INFO] No required refs supplied; confirm this matches the release plan.' }

    $unmerged = Invoke-ReleaseGit @('for-each-ref', "--no-merged=$head", '--format=%(refname:short)', 'refs/heads/')
    if ($unmerged.Code -ne 0) { throw 'Cannot enumerate unmerged local branches.' }
    foreach ($name in $unmerged.Lines) { Write-Output "[REVIEW] Local branch outside HEAD ancestry: $name" }

    $worktrees = Invoke-ReleaseGit @('worktree', 'list', '--porcelain', '-z')
    if ($worktrees.Code -ne 0) { throw 'Cannot enumerate Git worktrees.' }
    foreach ($record in (($worktrees.Lines -join "`n") -split '\x00\x00')) {
        if (-not $record.StartsWith('worktree ')) { continue }
        $entry = $record -split '\x00'
        $path = $entry[0].Substring(9)
        $label = @($entry | Where-Object { $_ -like 'branch *' }) -replace '^branch refs/heads/', ''
        $worktreeHead = @($entry | Where-Object { $_ -like 'HEAD *' }) -replace '^HEAD ', ''
        if (-not $label) { $label = if ($worktreeHead) { "detached $worktreeHead" } else { 'bare' } }
        if ($entry -contains 'bare' -or @($entry | Where-Object { $_ -match '^prunable(?: |$)' }).Count) {
            Write-Output "[REVIEW] Worktree $label at $path is bare or prunable."
            continue
        }
        $otherStatus = Invoke-ReleaseGit $statusArgs $path
        if ($otherStatus.Code -ne 0) {
            Write-Output "[REVIEW] Worktree $label at $path is inaccessible; verify local changes manually."
        } elseif ($otherStatus.Lines.Count) {
            Write-Output "[REVIEW] Worktree $label at $path is dirty ($(Get-StatusCounts $otherStatus))."
        } else {
            Write-Output "[INFO] Worktree $label at $path is clean."
        }
        if ($label -like 'detached *' -and -not (Test-Ancestor $worktreeHead[0] $head)) {
            Write-Output "[REVIEW] Detached worktree commit is outside HEAD ancestry: $worktreeHead"
        }
    }
} catch {
    $blockers.Add($_.Exception.Message)
}

if ($blockers.Count) {
    foreach ($reason in $blockers) { Write-Output "[BLOCKED] $reason" }
    exit 1
}
Write-Output "[PASS] $targetTag local Git and version checks passed."
exit 0
