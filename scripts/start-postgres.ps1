$ErrorActionPreference = 'Stop'
$service = Get-Service -Name 'postgresql-x64-16'
if ($service.Status -ne 'Running') {
    Start-Service -InputObject $service
    $service.WaitForStatus('Running', [TimeSpan]::FromSeconds(30))
}
Write-Output 'PostgreSQL service postgresql-x64-16 is running.'
