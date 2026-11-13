$ErrorActionPreference = 'Stop'
$service = Get-Service -Name 'postgresql-x64-16'
if ($service.Status -ne 'Stopped') {
    Stop-Service -InputObject $service
    $service.WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
}
Write-Output 'PostgreSQL service postgresql-x64-16 is stopped.'
