param(
    [Parameter(Mandatory=$true)]
    [string]$BackupDirectory,
    [string]$DatabaseName = "humancraft",
    [string]$ObjectRoot = "E:\Triakor_andmade_studio\backend\platform-api\data\object-storage"
)

$ErrorActionPreference = "Stop"
$backupPath = [IO.Path]::GetFullPath($BackupDirectory)
if (Test-Path -LiteralPath $backupPath) {
    throw "Refusing to overwrite existing backup destination: $backupPath"
}
New-Item -ItemType Directory -Force -Path $backupPath | Out-Null

$dumpPath = Join-Path $backupPath "database.dump"
$objectDestination = Join-Path $backupPath "objects"

docker exec -u postgres humancraft-studio-postgres-1 pg_dump -Fc "-U" humancraft "-d" $DatabaseName "-f" "/tmp/humancraft-platform-backup.dump"
docker cp humancraft-studio-postgres-1:/tmp/humancraft-platform-backup.dump $dumpPath
Copy-Item -LiteralPath $ObjectRoot -Destination $objectDestination -Recurse

$databaseHash = (Get-FileHash -LiteralPath $dumpPath -Algorithm SHA256).Hash
$objectFiles = @{}
Get-ChildItem -LiteralPath $objectDestination -File -Recurse | ForEach-Object {
    $relative = $_.FullName.Substring($objectDestination.Length).TrimStart('\', '/').Replace('\', '/')
    $objectFiles[$relative] = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
}

$manifest = [ordered]@{
    createdAt = (Get-Date).ToUniversalTime().ToString("o")
    databaseName = $DatabaseName
    databaseDump = "database.dump"
    databaseSha256 = $databaseHash
    objectRoot = "objects"
    objectFiles = $objectFiles
}
$manifestPath = Join-Path $backupPath "manifest.json"
[IO.File]::WriteAllText(
    $manifestPath,
    ($manifest | ConvertTo-Json -Depth 8),
    [Text.UTF8Encoding]::new($false)
)

Write-Output "BACKUP_PATH=$backupPath"
Write-Output "DATABASE_SHA256=$databaseHash"
Write-Output "OBJECT_FILE_COUNT=$($objectFiles.Count)"
