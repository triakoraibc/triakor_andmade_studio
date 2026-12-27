param(
    [Parameter(Mandatory=$true)]
    [string]$BackupDirectory,
    [string]$DatabaseName = "humancraft",
    [string]$ObjectRoot = "E:\Triakor_andmade_studio\backend\platform-api\data\object-storage"
)

$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "PlatformBackup.Common.ps1")

$context = Get-PlatformComposeContext
Assert-PlatformDatabaseName -Name $DatabaseName
$backupPath = Resolve-PlatformProjectPath `
    -Path $BackupDirectory -ProjectRoot $context.ProjectRoot -Name "backup destination"
$objectSource = Resolve-PlatformProjectPath `
    -Path $ObjectRoot -ProjectRoot $context.ProjectRoot -Name "object storage root"
if (-not $objectSource.Equals($context.ObjectRoot, [StringComparison]::OrdinalIgnoreCase)) {
    throw "ObjectRoot must match the local object-storage bind mount configured in Docker Compose."
}
if (-not (Test-Path -LiteralPath $objectSource -PathType Container)) {
    throw "Object storage root does not exist: $objectSource"
}
if ((Test-PlatformPathWithin -Path $backupPath -Parent $objectSource) -or
    (Test-PlatformPathWithin -Path $objectSource -Parent $backupPath)) {
    throw "Backup destination and object storage root must not overlap."
}
if (Test-Path -LiteralPath $backupPath) {
    throw "Refusing to overwrite existing backup destination: $backupPath"
}
$objectRootItem = Get-Item -LiteralPath $objectSource -Force
if (($objectRootItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
    throw "Object storage root is a reparse point; backup aborted."
}
$sourceItems = @(Get-ChildItem -LiteralPath $objectSource -Force -Recurse)
foreach ($item in $sourceItems) {
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Object storage contains a reparse point; backup aborted: $($item.FullName)"
    }
}

$backupParent = Split-Path -Parent $backupPath
if (-not (Test-Path -LiteralPath $backupParent -PathType Container)) {
    New-Item -ItemType Directory -Path $backupParent -Force | Out-Null
}
$stagePath = "$backupPath.partial-$([Guid]::NewGuid().ToString('N'))"
if (Test-Path -LiteralPath $stagePath) {
    throw "Refusing to use an existing backup staging directory: $stagePath"
}
New-Item -ItemType Directory -Path $stagePath | Out-Null
$containerDumpPath = "/tmp/humancraft-platform-backup-$([Guid]::NewGuid().ToString('N')).dump"
$dumpPath = Join-Path $stagePath "database.dump"
$objectDestination = Join-Path $stagePath "objects"
$manifestPath = Join-Path $stagePath "manifest.json"
$runningServices = @(Invoke-PlatformCompose -Context $context -Arguments @(
    "ps", "--services", "--filter", "status=running"))
$servicesToRestart = @($runningServices | Where-Object { $_ -in @("platform-api", "image-worker") })
$failure = $null

try {
    if ($servicesToRestart.Count -gt 0) {
        Invoke-PlatformCompose -Context $context -Arguments (@(
            "stop", "--timeout", "60") + $servicesToRestart) | Out-Null
    }

    $openConnections = Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "psql", "-U", $context.DatabaseUser, "-d", "postgres",
        "-Atc", "SELECT count(*) FROM pg_stat_activity WHERE datname = '$DatabaseName' AND pid <> pg_backend_pid()")
    if (($openConnections -join "").Trim() -ne "0") {
        throw "Database still has open client sessions; backup aborted to avoid an inconsistent snapshot."
    }

    Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "pg_dump", "-Fc", "-U", $context.DatabaseUser,
        "-d", $DatabaseName, "-f", $containerDumpPath) | Out-Null
    Invoke-PlatformCompose -Context $context -Arguments @(
        "cp", "postgres:$containerDumpPath", $dumpPath) | Out-Null
    Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "pg_restore", "--list", $containerDumpPath) | Out-Null
    Copy-Item -LiteralPath $objectSource -Destination $objectDestination -Recurse

    $sourceReferences = Invoke-PlatformCompose -Context $context -Arguments @(
        "exec", "-T", "postgres", "psql", "-U", $context.DatabaseUser, "-d", $DatabaseName,
        "-Atc", "SELECT tenant_id::text || '|' || storage_key || '|' || trim(sha256) FROM assets UNION ALL SELECT tenant_id::text || '|' || storage_key || '|' || trim(sha256) FROM processing_results")
    foreach ($reference in $sourceReferences) {
        if ([string]::IsNullOrWhiteSpace($reference)) { continue }
        $parts = $reference.Split("|")
        if ($parts.Count -ne 3 -or $parts[0] -notmatch '^[0-9a-fA-F-]{36}$' -or
            $parts[2] -notmatch '^[0-9a-fA-F]{64}$') {
            throw "Database contains an invalid object reference; backup aborted."
        }
        $null = [Guid]::Parse($parts[0])
        $relative = "$($parts[0])/$($parts[1])"
        $sourceFile = Resolve-PlatformObjectPath -Root $objectDestination -RelativePath $relative
        if (-not (Test-Path -LiteralPath $sourceFile -PathType Leaf)) {
            throw "Database references an object missing from the snapshot: $relative"
        }
        $actualHash = (Get-FileHash -LiteralPath $sourceFile -Algorithm SHA256).Hash
        if ($actualHash -ne $parts[2]) {
            throw "Database object checksum does not match the snapshot: $relative"
        }
    }

    $objectFiles = [ordered]@{}
    $snapshotItems = @(Get-ChildItem -LiteralPath $objectDestination -Force -Recurse)
    foreach ($item in $snapshotItems) {
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Object storage contains a reparse point; backup aborted: $($item.FullName)"
        }
        if (-not $item.PSIsContainer) {
            $relative = Get-PlatformRelativeObjectPath -Root $objectDestination -FullPath $item.FullName
            $tenantSegment = $relative.Split("/")[0]
            if ($tenantSegment -notmatch '^[0-9a-fA-F-]{36}$') {
                throw "Object storage contains a file outside a tenant directory: $relative"
            }
            $null = [Guid]::Parse($tenantSegment)
            $objectFiles[$relative] = (Get-FileHash -LiteralPath $item.FullName -Algorithm SHA256).Hash
        }
    }

    $databaseHash = (Get-FileHash -LiteralPath $dumpPath -Algorithm SHA256).Hash
    $manifest = [ordered]@{
        schemaVersion = 1
        createdAt = (Get-Date).ToUniversalTime().ToString("o")
        databaseName = $DatabaseName
        databaseDump = "database.dump"
        databaseSha256 = $databaseHash
        storageProvider = "local"
        objectRoot = "objects"
        objectFiles = $objectFiles
    }
    [IO.File]::WriteAllText(
        $manifestPath,
        ($manifest | ConvertTo-Json -Depth 8),
        [Text.UTF8Encoding]::new($false)
    )
    if (Test-Path -LiteralPath $backupPath) {
        throw "Refusing to overwrite a backup destination created during this operation: $backupPath"
    }
    [IO.Directory]::Move($stagePath, $backupPath)
} catch {
    $failure = $_
    if (Test-Path -LiteralPath $stagePath) {
        try {
            Remove-Item -LiteralPath $stagePath -Recurse -Force
        } catch {
            Write-Warning "Could not remove this run's incomplete backup staging directory: $stagePath"
        }
    }
    throw
} finally {
    try {
        Invoke-PlatformCompose -Context $context -Arguments @(
            "exec", "-T", "postgres", "rm", "-f", $containerDumpPath) | Out-Null
    } catch {
        Write-Warning "Could not remove the temporary database dump from the Postgres container."
    }
    if ($servicesToRestart.Count -gt 0) {
        try {
            Invoke-PlatformCompose -Context $context -Arguments (@(
                "start") + $servicesToRestart) | Out-Null
        } catch {
            if ($null -ne $failure) {
                Write-Warning "Could not restart all services that were running before backup."
            } else {
                throw
            }
        }
    }
}

$finalManifest = Get-Content -LiteralPath (Join-Path $backupPath "manifest.json") -Raw | ConvertFrom-Json
Write-Output "BACKUP_PATH=$backupPath"
Write-Output "DATABASE_SHA256=$($finalManifest.databaseSha256)"
Write-Output "OBJECT_FILE_COUNT=$($finalManifest.objectFiles.PSObject.Properties.Count)"
