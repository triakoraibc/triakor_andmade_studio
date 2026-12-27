param(
    [Parameter(Mandatory=$true)]
    [string]$BackupDirectory,
    [Parameter(Mandatory=$true)]
    [string]$RestoreDatabaseName,
    [Parameter(Mandatory=$true)]
    [string]$RestoreObjectRoot
)

$ErrorActionPreference = "Stop"
$backupPath = [IO.Path]::GetFullPath($BackupDirectory)
$restoreObjectPath = [IO.Path]::GetFullPath($RestoreObjectRoot)
if (-not (Test-Path -LiteralPath (Join-Path $backupPath "manifest.json"))) {
    throw "Backup manifest is missing"
}
if (Test-Path -LiteralPath $restoreObjectPath) {
    throw "Refusing to overwrite existing restore object destination: $restoreObjectPath"
}

$manifest = Get-Content -LiteralPath (Join-Path $backupPath "manifest.json") -Raw | ConvertFrom-Json
$dumpPath = Join-Path $backupPath $manifest.databaseDump
$actualDatabaseHash = (Get-FileHash -LiteralPath $dumpPath -Algorithm SHA256).Hash
if ($actualDatabaseHash -ne $manifest.databaseSha256) {
    throw "Database backup checksum mismatch"
}

$objectSource = Join-Path $backupPath $manifest.objectRoot
foreach ($entry in $manifest.objectFiles.PSObject.Properties) {
    $relative = $entry.Name
    $source = Join-Path $objectSource ($relative.Replace('/', '\'))
    if (-not (Test-Path -LiteralPath $source)) {
        throw "Missing object file from backup: $relative"
    }
    $actual = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash
    if ($actual -ne $entry.Value) {
        throw "Object checksum mismatch: $relative"
    }
}

$existing = docker exec humancraft-studio-postgres-1 psql -U humancraft -d postgres -Atc "select 1 from pg_database where datname='$RestoreDatabaseName'"
if ($existing -and $existing.Trim() -eq "1") {
    throw "Refusing to overwrite existing restore database: $RestoreDatabaseName"
}

docker exec humancraft-studio-postgres-1 createdb -U humancraft $RestoreDatabaseName
docker cp $dumpPath humancraft-studio-postgres-1:/tmp/humancraft-platform-restore.dump
docker exec humancraft-studio-postgres-1 pg_restore --exit-on-error -U humancraft "-d" $RestoreDatabaseName "/tmp/humancraft-platform-restore.dump"
Copy-Item -LiteralPath $objectSource -Destination $restoreObjectPath -Recurse

$storageReferences = docker exec humancraft-studio-postgres-1 psql -U humancraft "-d" $RestoreDatabaseName -Atc "select tenant_id||'|'||storage_key from assets union all select tenant_id||'|'||storage_key from processing_results"
$resolved = 0
foreach ($reference in $storageReferences) {
    if ([string]::IsNullOrWhiteSpace($reference)) { continue }
    $parts = $reference.Split('|', 2)
    $tenantId = $parts[0]
    $storageKey = $parts[1].Replace('/', '\')
    $restoredFile = Join-Path $restoreObjectPath (Join-Path $tenantId $storageKey)
    if (-not (Test-Path -LiteralPath $restoredFile)) {
        throw "Restored database storage reference does not resolve: $reference"
    }
    $resolved++
}

$tenantKeys = Get-ChildItem -LiteralPath $restoreObjectPath -Directory
foreach ($tenantDirectory in $tenantKeys) {
    if (-not $tenantDirectory.Name -match "^[0-9a-fA-F-]{36}$") {
        throw "Unexpected tenant storage directory: $($tenantDirectory.Name)"
    }
}

Write-Output "RESTORE_DATABASE=$RestoreDatabaseName"
Write-Output "RESTORE_OBJECT_ROOT=$restoreObjectPath"
Write-Output "RESOLVED_STORAGE_REFERENCES=$resolved"
