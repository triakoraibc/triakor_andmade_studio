function Get-PlatformComposeContext {
    $projectRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot ".."))
    $composeFile = Join-Path $projectRoot "infrastructure\docker\docker-compose.yml"
    $composeProjectDirectory = Split-Path -Parent $composeFile
    $envFile = Join-Path $projectRoot ".env"
    if (-not (Test-Path -LiteralPath $composeFile -PathType Leaf)) {
        throw "Docker Compose file is missing: $composeFile"
    }

    $arguments = @(
        "compose",
        "--project-directory", $composeProjectDirectory,
        "-f", $composeFile
    )
    if (Test-Path -LiteralPath $envFile -PathType Leaf) {
        $arguments += @("--env-file", $envFile)
    }
    $arguments += @("config", "--format", "json")
    $configurationText = & docker @arguments
    if ($LASTEXITCODE -ne 0) {
        throw "Could not read the Docker Compose configuration"
    }
    try {
        $configuration = ($configurationText -join [Environment]::NewLine) | ConvertFrom-Json
    } catch {
        throw "Docker Compose returned invalid configuration JSON: $($_.Exception.Message)"
    }

    $apiService = $configuration.services.'platform-api'
    $storageProvider = [string]$apiService.environment.OBJECT_STORAGE_PROVIDER
    if ([string]::IsNullOrWhiteSpace($storageProvider)) {
        $storageProvider = "local"
    }
    if ($storageProvider -ne "local") {
        throw "These scripts support local object storage only; configured provider is '$storageProvider'."
    }

    $storageVolumes = @($apiService.volumes | Where-Object {
        $_.type -eq "bind" -and $_.target -eq "/app/data/object-storage"
    })
    if ($storageVolumes.Count -ne 1) {
        throw "Expected exactly one local object-storage bind mount in Docker Compose."
    }
    $objectRoot = [IO.Path]::GetFullPath([string]$storageVolumes[0].source)
    Assert-PlatformProjectPath -Path $objectRoot -ProjectRoot $projectRoot -Name "object storage root"

    $databaseUser = [string]$configuration.services.postgres.environment.POSTGRES_USER
    if ([string]::IsNullOrWhiteSpace($databaseUser)) {
        $databaseUser = "humancraft"
    }
    Assert-PlatformDatabaseName -Name $databaseUser
    return [pscustomobject]@{
        ProjectRoot = $projectRoot
        ComposeFile = $composeFile
        ComposeProjectDirectory = $composeProjectDirectory
        EnvFile = if (Test-Path -LiteralPath $envFile -PathType Leaf) { $envFile } else { $null }
        ObjectRoot = $objectRoot
        DatabaseUser = $databaseUser
    }
}

function Invoke-PlatformCompose {
    param(
        [Parameter(Mandatory=$true)]
        [psobject]$Context,
        [Parameter(Mandatory=$true)]
        [string[]]$Arguments
    )

    $dockerArguments = @(
        "compose",
        "--project-directory", $Context.ComposeProjectDirectory,
        "-f", $Context.ComposeFile
    )
    if ($Context.EnvFile) {
        $dockerArguments += @("--env-file", $Context.EnvFile)
    }
    $dockerArguments += $Arguments
    $output = & docker @dockerArguments
    if ($LASTEXITCODE -ne 0) {
        throw "Docker Compose command failed: docker compose $($Arguments -join ' ')"
    }
    return $output
}

function Resolve-PlatformProjectPath {
    param(
        [Parameter(Mandatory=$true)]
        [string]$Path,
        [Parameter(Mandatory=$true)]
        [string]$ProjectRoot,
        [Parameter(Mandatory=$true)]
        [string]$Name
    )

    if ([IO.Path]::IsPathRooted($Path)) {
        $resolved = [IO.Path]::GetFullPath($Path)
    } else {
        $resolved = [IO.Path]::GetFullPath((Join-Path $ProjectRoot $Path))
    }
    Assert-PlatformProjectPath -Path $resolved -ProjectRoot $ProjectRoot -Name $Name
    return $resolved
}

function Assert-PlatformProjectPath {
    param(
        [Parameter(Mandatory=$true)]
        [string]$Path,
        [Parameter(Mandatory=$true)]
        [string]$ProjectRoot,
        [Parameter(Mandatory=$true)]
        [string]$Name
    )

    $resolved = [IO.Path]::GetFullPath($Path)
    $root = [IO.Path]::GetFullPath($ProjectRoot).TrimEnd([IO.Path]::DirectorySeparatorChar)
    $prefix = $root + [IO.Path]::DirectorySeparatorChar
    if (-not $resolved.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        throw "$Name must be inside the project directory on E:."
    }

    $currentPath = $root
    $projectItem = Get-Item -LiteralPath $currentPath -Force
    if (($projectItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Project directory cannot be a reparse point."
    }
    $relativePath = $resolved.Substring($prefix.Length)
    foreach ($segment in $relativePath.Split([IO.Path]::DirectorySeparatorChar)) {
        $currentPath = Join-Path $currentPath $segment
        if (Test-Path -LiteralPath $currentPath) {
            $item = Get-Item -LiteralPath $currentPath -Force
            if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw "$Name cannot traverse a reparse point: $currentPath"
            }
        }
    }
}

function Test-PlatformPathWithin {
    param(
        [Parameter(Mandatory=$true)]
        [string]$Path,
        [Parameter(Mandatory=$true)]
        [string]$Parent
    )

    $resolvedPath = [IO.Path]::GetFullPath($Path)
    $resolvedParent = [IO.Path]::GetFullPath($Parent).TrimEnd([IO.Path]::DirectorySeparatorChar)
    if ($resolvedPath.Equals($resolvedParent, [StringComparison]::OrdinalIgnoreCase)) {
        return $true
    }
    return $resolvedPath.StartsWith(
        ($resolvedParent + [IO.Path]::DirectorySeparatorChar),
        [StringComparison]::OrdinalIgnoreCase)
}

function Assert-PlatformDatabaseName {
    param(
        [Parameter(Mandatory=$true)]
        [string]$Name
    )

    if ($Name -notmatch '^[A-Za-z_][A-Za-z0-9_]{0,62}$') {
        throw "Database names must contain only ASCII letters, digits, and underscores, and begin with a letter or underscore."
    }
}

function Resolve-PlatformObjectPath {
    param(
        [Parameter(Mandatory=$true)]
        [string]$Root,
        [Parameter(Mandatory=$true)]
        [string]$RelativePath
    )

    if ([string]::IsNullOrWhiteSpace($RelativePath) -or
        $RelativePath.Contains("\") -or
        $RelativePath.Contains(":") -or
        $RelativePath.StartsWith("/") -or
        $RelativePath -match '(^|/)(\.|\.\.)(/|$)') {
        throw "Invalid relative object path in backup: $RelativePath"
    }
    $segments = $RelativePath.Split("/")
    if ($segments | Where-Object { [string]::IsNullOrWhiteSpace($_) }) {
        throw "Invalid relative object path in backup: $RelativePath"
    }
    $resolved = [IO.Path]::GetFullPath((Join-Path $Root ($RelativePath.Replace("/", [IO.Path]::DirectorySeparatorChar))))
    if (-not (Test-PlatformPathWithin -Path $resolved -Parent $Root)) {
        throw "Object path escapes its storage root: $RelativePath"
    }
    return $resolved
}

function Get-PlatformRelativeObjectPath {
    param(
        [Parameter(Mandatory=$true)]
        [string]$Root,
        [Parameter(Mandatory=$true)]
        [string]$FullPath
    )

    if (-not (Test-PlatformPathWithin -Path $FullPath -Parent $Root)) {
        throw "Object path is outside its storage root: $FullPath"
    }
    return $FullPath.Substring($Root.Length).TrimStart("\", "/").Replace("\", "/")
}
