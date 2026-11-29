param(
    [string]$ExpJar = (Join-Path (Split-Path $PSScriptRoot -Parent) 'exp/target/exp-0.1.0-Snapshot.jar'),
    [string]$ExpRuntimeDirectory = (Join-Path (Split-Path $PSScriptRoot -Parent) 'exp/target/runtime'),
    [string]$RunDirectory = (Join-Path $PSScriptRoot 'run'),
    [int]$Port = 0,
    [string[]]$AppArgs = @(),
    [string[]]$JvmArgs = @()
)

$launcherJar = Join-Path $PSScriptRoot 'target/exp-fabric-0.1.0-Snapshot.jar'
$testModJar = Join-Path (Split-Path $PSScriptRoot -Parent) 'exp-fabric-testmod/target/exp-fabric-testmod-0.1.0-Snapshot.jar'
$libraryDirectory = Join-Path $PSScriptRoot 'target/lib'
$expRuntimeDirectory = [System.IO.Path]::GetFullPath($ExpRuntimeDirectory)
$expRuntimeLibraryDirectory = Join-Path $expRuntimeDirectory 'lib'
$loggingConfiguration = Join-Path $expRuntimeDirectory 'log4j2.xml'

foreach ($requiredFile in @($ExpJar, $launcherJar, $testModJar)) {
    if (-not (Test-Path -LiteralPath $requiredFile -PathType Leaf)) {
        throw "Required artifact not found: $requiredFile"
    }
}

if (-not (Test-Path -LiteralPath $loggingConfiguration -PathType Leaf)) {
    throw "Exp runtime logging configuration not found: $loggingConfiguration"
}

foreach ($libraryPattern in @('slf4j-api-*.jar', 'log4j-api-*.jar', 'log4j-core-*.jar', 'log4j-slf4j-impl-*.jar')) {
    if (-not (Get-ChildItem -LiteralPath $expRuntimeLibraryDirectory -Filter $libraryPattern -File -ErrorAction SilentlyContinue)) {
        throw "Exp runtime dependency is missing: $libraryPattern in $expRuntimeLibraryDirectory"
    }
}

$RunDirectory = [System.IO.Path]::GetFullPath($RunDirectory)
$modsDirectory = Join-Path $RunDirectory 'mods'
New-Item -ItemType Directory -Force -Path $modsDirectory | Out-Null
Copy-Item -LiteralPath $testModJar -Destination $modsDirectory -Force

$libraries = Get-ChildItem -LiteralPath $libraryDirectory -Filter '*.jar' -File |
    Where-Object { $_.Name -notmatch '^(slf4j-api|log4j-api|log4j-core|log4j-slf4j-impl)-' } |
    Sort-Object Name
if (-not $libraries) {
    throw "Fabric runtime dependencies are missing. Build exp-fabric first."
}
$expRuntimeLibraries = Get-ChildItem -LiteralPath $expRuntimeLibraryDirectory -Filter '*.jar' -File | Sort-Object Name

$classPathEntries = @($launcherJar) + @($libraries | ForEach-Object FullName) + @($expRuntimeLibraries | ForEach-Object FullName)
$classPath = $classPathEntries -join [System.IO.Path]::PathSeparator
$javaArguments = @($JvmArgs) + @(
    "-Dexp.fabric.jar=$([System.IO.Path]::GetFullPath($ExpJar))",
    "-Dexp.fabric.runtimeDir=$expRuntimeDirectory",
    "-Dexp.fabric.runDir=$RunDirectory"
)
if (-not ($JvmArgs | Where-Object { $_ -like '-Dlog4j2.configurationFile=*' })) {
    $javaArguments += "-Dlog4j2.configurationFile=$loggingConfiguration"
}
$javaArguments += @('-cp', $classPath, 'love.crysh.exp.fabric.Launcher')
if ($Port -gt 0) {
    $javaArguments = @("-Dexp.port=$Port") + $javaArguments
}
$javaArguments += $AppArgs

& java @javaArguments
exit $LASTEXITCODE
