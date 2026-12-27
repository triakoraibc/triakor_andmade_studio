param(
    [Parameter(Mandatory=$true)]
    [string]$BackupDirectory,
    [Parameter(Mandatory=$true)]
    [string]$RestoreDatabaseName,
    [Parameter(Mandatory=$true)]
    [string]$RestoreObjectRoot
)

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "PlatformBackup.Common.ps1")

$context = Get-PlatformComposeContext
$backupPath = Resolve-PlatformProjectPath `
    -Path $BackupDirectory -ProjectRoot $context.ProjectRoot -Name "backup directory"
$restoreObjectPath = Resolve-PlatformProjectPath `
    -Path $RestoreObjectRoot -ProjectRoot $context.ProjectRoot -Name "restore object destination"
if ($RestoreDatabaseName -notmatch '^humancraft_restore_[A-Za-z0-9_]{1,45}$') {
    throw "RestoreDatabaseName must use the isolated humancraft_restore_ prefix."
}
Assert-PlatformDatabaseName -Name $RestoreDatabaseName
if (-not (Test-Path -LiteralPath $backupPath -PathType Container)) {
    throw "Backup directory does not exist: $backupPath"
}
if ((Test-PlatformPathWithin -Path $restoreObjectPath -Parent $backupPath) -or
    (Test-PlatformPathWithin -Path $backupPath -Parent $restoreObjectPath)) {
    throw "Backup directory and restore object destination must not overlap."
}
if (Test-Path -LiteralPath $restoreObjectPath) {
    throw "Refusing to overwrite existing restore object destination: $restoreObjectPath"
}

$manifestPath = Join-Path $backupPath "manifest.json"
if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
    throw "Backup manifest is missing"
}
$manifestItem = Get-Item -LiteralPath $manifestPath -Force
if (($manifestItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
    throw "Backup manifest cannot be a reparse point."
}
try {
    $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
} catch {
    throw "Backup manifest is invalid JSON: $($_.Exception.Message)"
}
if ($manifest.schemaVersion -ne 1 -or $manifest.storageProvider -ne "local" -or
    $manifest.databaseDump -ne "database.dump" -or $manifest.objectRoot -ne "objects") {
    throw "Backup manifest has unsupported or unsafe paths or storage settings."
}
if ($manifest.databaseSha256 -notmatch '^[0-9a-fA-F]{64}$') {
    throw "Backup manifest has an invalid database checksum."
}
if ($null -eq $manifest.objectFiles) {
    throw "Backup manifest is missing its object file list."
}

$dumpPath = Resolve-PlatformObjectPath -Root $backupPath -RelativePath $manifest.databaseDump
$objectSource = Resolve-PlatformObjectPath -Root $backupPath -RelativePath $manifest.objectRoot
if (-not (Test-Path -LiteralPath $dumpPath -PathType Leaf) -or
    -not (Test-Path -LiteralPath $objectSource -PathType Container)) {
    throw "Backup dump or object directory is missing."
}
$dumpItem = Get-Item -LiteralPath $dumpPath -Force
if (($dumpItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
    throw "Database backup dump cannot be a reparse point."
}
$actualDatabaseHash = (Get-FileHash -LiteralPath $dumpPath -Algorithm SHA256).Hash
if ($actualDatabaseHash -ne $manifest.databaseSha256) {
    throw "Database backup checksum mismatch"
}

$expectedFiles = @{}
foreach ($entry in $manifest.objectFiles.PSObject.Properties) {
    $relative = [string]$entry.Name
    $expectedHash = [string]$entry.Value
    if ($expectedHash -notmatch '^[0-9a-fA-F]{64}$' -or $expectedFiles.ContainsKey($relative)) {
        throw "Backup manifest contains an invalid object entry: $relative"
    }
    $tenantSegment = $relative.Split("/")[0]
    if ($tenantSegment -notmatch '^[0-9a-fA-F-]{36}$') {
        throw "Backup object file is outside a tenant directory: $relative"
    }
    $null = [Guid]::Parse($tenantSegment)
    $source = Resolve-PlatformObjectPath -Root $objectSource -RelativePath $relative
    if (-not (Test-Path -LiteralPath $source -PathType Leaf)) {
        throw "Missing object file from backup: $relative"
    }
    $item = Get-Item -LiteralPath $source -Force
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Backup object file is a reparse point: $relative"
    }
    $actual = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash
    if ($actual -ne $expectedHash) {
        throw "Object checksum mismatch: $relative"
    }
    $expectedFiles[$relative] = $true
}

$actualFiles = @{}
foreach ($item in Get-ChildItem -LiteralPath $objectSource -Force -Recurse) {
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Backup object tree contains a reparse point: $($item.FullName)"
    }
    if (-not $item.PSIsContainer) {
        $relative = Get-PlatformRelativeObjectPath -Root $objectSource -FullPath $item.FullName
        $actualFiles[$relative] = $true
    }
}
if ($actualFiles.Count -ne $expectedFiles.Count) {
    throw "Backup object tree does not match the manifest file list."
}
foreach ($relative in $actualFiles.Keys) {
    if (-not $expectedFiles.ContainsKey($relative)) {
        throw "Unexpected object file in backup: $relative"
    }
}

$containerDumpPath = "/tmp/humancraft-platform-restore-$([Guid]::NewGuid().ToString('N')).dump"
try {
    Invoke-PlatformCompose -Context $context -Arguments @(
        "cp", $dumpPath, "postgres:$containerDumpPath") | Out-Null
    Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "pg_restore", "--list", $containerDumpPath) | Out-Null

    $existing = Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "psql", "-U", $context.DatabaseUser, "-d", "postgres",
        "-Atc", "SELECT 1 FROM pg_database WHERE datname = '$RestoreDatabaseName'")
    if (($existing -join "").Trim() -eq "1") {
        throw "Refusing to overwrite existing restore database: $RestoreDatabaseName"
    }

    Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "createdb", "-U", $context.DatabaseUser, $RestoreDatabaseName) | Out-Null
    Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "pg_restore", "--exit-on-error", "-U", $context.DatabaseUser,
        "-d", $RestoreDatabaseName, $containerDumpPath) | Out-Null
    if (Test-Path -LiteralPath $restoreObjectPath) {
        throw "Refusing to overwrite restore object destination created during this operation: $restoreObjectPath"
    }
    Copy-Item -LiteralPath $objectSource -Destination $restoreObjectPath -Recurse

    $storageReferences = Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "psql", "-U", $context.DatabaseUser, "-d", $RestoreDatabaseName,
        "-Atc", "SELECT tenant_id::text || '|' || storage_key || '|' || trim(sha256) FROM assets UNION ALL SELECT tenant_id::text || '|' || storage_key || '|' || trim(sha256) FROM processing_results")
    $resolved = 0
    foreach ($reference in $storageReferences) {
        if ([string]::IsNullOrWhiteSpace($reference)) { continue }
        $parts = $reference.Split("|")
        if ($parts.Count -ne 3 -or $parts[0] -notmatch '^[0-9a-fA-F-]{36}$' -or
            $parts[2] -notmatch '^[0-9a-fA-F]{64}$') {
            throw "Restored database contains an invalid object reference."
        }
        $null = [Guid]::Parse($parts[0])
        $relative = "$($parts[0])/$($parts[1])"
        $restoredFile = Resolve-PlatformObjectPath -Root $restoreObjectPath -RelativePath $relative
        if (-not (Test-Path -LiteralPath $restoredFile -PathType Leaf)) {
            throw "Restored database storage reference does not resolve: $relative"
        }
        $actual = (Get-FileHash -LiteralPath $restoredFile -Algorithm SHA256).Hash
        if ($actual -ne $parts[2]) {
            throw "Restored database object checksum mismatch: $relative"
        }
        $resolved++
    }

    foreach ($tenantDirectory in Get-ChildItem -LiteralPath $restoreObjectPath -Directory) {
        if ($tenantDirectory.Name -notmatch '^[0-9a-fA-F-]{36}$') {
            throw "Unexpected tenant storage directory: $($tenantDirectory.Name)"
        }
        $null = [Guid]::Parse($tenantDirectory.Name)
    }
} finally {
    try {
        Invoke-PlatformCompose -Context $context -Arguments @(
            "exec", "-T", "postgres", "rm", "-f", $containerDumpPath) | Out-Null
    } catch {
        Write-Warning "Could not remove the temporary database dump from the Postgres container."
    }
}

Write-Output "RESTORE_DATABASE=$RestoreDatabaseName"
Write-Output "RESTORE_OBJECT_ROOT=$restoreObjectPath"
Write-Output "RESOLVED_STORAGE_REFERENCES=$resolved"
