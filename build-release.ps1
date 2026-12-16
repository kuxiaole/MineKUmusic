param([switch]$Offline, [switch]$PackageOnly, [switch]$IncludeLegacy)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$root = $PSScriptRoot
$version = (ConvertFrom-StringData (Get-Content -LiteralPath "$root/version.properties" -Raw -Encoding UTF8)).version
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'Invalid version.properties' }
$dist = Join-Path $root 'dist'
$release = Join-Path $dist "release-v$version"
$utf8 = [Text.UTF8Encoding]::new($false)

function Resolve-BuildJdk([int]$major) {
    $override = [Environment]::GetEnvironmentVariable("DANGO_JDK$major")
    $candidates = if ($override) { $override } else {
        $env:JAVA_HOME
        Get-Item -Path "$env:ProgramFiles/Java/jdk-$major*", "$env:ProgramFiles/Eclipse Adoptium/jdk-$major*",
            "$env:USERPROFILE/.gradle/jdks/*-$major-*", "$env:USERPROFILE/.gradle/jdks/*/jdk-$major*" `
            -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName
    }
    foreach ($path in $candidates) {
        if ($path -and (Test-Path -LiteralPath "$path/bin/javac.exe") -and
            (Select-String -LiteralPath "$path/release" -Pattern "^JAVA_VERSION=`"(1\.)?$major[.`"]" -Quiet)) { return $path }
    }
    throw "Set DANGO_JDK$major to a JDK $major installation."
}

function Invoke-GradleBuild($wrapper, $project, $major, $tasks) {
    $env:JAVA_HOME = Resolve-BuildJdk $major
    $options = @('-p', "$root/$project", '--console=plain', "-Dorg.gradle.java.home=$env:JAVA_HOME")
    if ($Offline) { $options += '--offline' }
    & "$root/$wrapper/gradlew.bat" @options @tasks
    if ($LASTEXITCODE -ne 0) { throw "$project build failed ($LASTEXITCODE)" }
}

if (!$PackageOnly) {
    $previousJava = $env:JAVA_HOME
    try {
        if ($IncludeLegacy) { Invoke-GradleBuild legacy legacy 8 @('build') }
        Invoke-GradleBuild modern modern 21 @('build')
        Invoke-GradleBuild modern26 modern26 25 @('build')
        Invoke-GradleBuild modern26 server 25 @('build', ':common:sources:test', ':common:core:test', ':common:ui:test')
    } finally { $env:JAVA_HOME = $previousJava }
}

function Read-JarEntry($file, $name) {
    $jar = [IO.Compression.ZipFile]::OpenRead($file)
    try {
        $entry = $jar.GetEntry($name)
        if (!$entry) { throw "Missing $name in $file" }
        $reader = [IO.StreamReader]::new($entry.Open())
        try { return $reader.ReadToEnd() } finally { $reader.Dispose() }
    } finally { $jar.Dispose() }
}

$jars = foreach ($project in 'modern', 'modern26') {
    $targets = Get-ChildItem -LiteralPath "$root/$project/versions" -Directory
    if (!$targets) { throw "No targets for $project" }
    foreach ($target in $targets) {
        $file = "$($target.FullName)/build/libs/MineKUmusic-$version+$($target.Name).jar"
        $meta = ConvertFrom-StringData (Read-JarEntry $file 'dangomusic-build.properties')
        if ($meta.version -ne $version -or $meta.target -ne $target.Name) { throw "Wrong version or target in $file" }
        $file
    }
}
$plugin = "$root/server/build/libs/MineKUmusic-server-$version.jar"
$proxy = "$root/server/build/libs/MineKUmusic-server-$version-velocity.jar"
if ((Read-JarEntry $plugin 'plugin.yml') -notmatch "(?m)^version: '$([regex]::Escape($version))'\s*$") {
    throw "Wrong version in $plugin"
}
if ((Read-JarEntry $proxy 'velocity-plugin.json' | ConvertFrom-Json).version -ne $version) {
    throw "Wrong version in $proxy"
}

# Build the archive from a fresh directory so previous releases and extra files cannot leak into it.
$stage = Join-Path $dist ".release-$version-$([guid]::NewGuid())"
New-Item -Path $stage -ItemType Directory -Force | Out-Null
foreach ($file in @($jars) + @($plugin, $proxy)) { Copy-Item -LiteralPath $file -Destination $stage }
if ($IncludeLegacy) { Copy-Item -LiteralPath "$root/legacy/build/libs/DangoMusic-$version+1.8.9.jar" -Destination $dist }
Copy-Item -LiteralPath "$root/docs/CHANGELOG-MineKUmusic-$version.md" -Destination "$stage/RELEASE-NOTES.md"
$install = [IO.File]::ReadAllText("$root/docs/INSTALL.txt").Replace('@VERSION@', $version)
[IO.File]::WriteAllText("$stage/INSTALL.txt", $install, $utf8)

function Get-ChecksumLine($file) {
    $sha = [Security.Cryptography.SHA256]::Create()
    $stream = [IO.File]::OpenRead($file)
    try { $hash = [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-', '').ToLowerInvariant() }
    finally { $stream.Dispose(); $sha.Dispose() }
    return "$hash  $([IO.Path]::GetFileName($file))"
}
$checksums = Get-ChildItem -LiteralPath $stage -File | Sort-Object Name | ForEach-Object { Get-ChecksumLine $_.FullName }
[IO.File]::WriteAllLines("$stage/SHA256SUMS.txt", [string[]]$checksums, $utf8)
$zip = "$dist/MineKUmusic-$version-all.zip"
[IO.Compression.ZipFile]::CreateFromDirectory($stage, "$stage.zip")
New-Item -Path $release -ItemType Directory -Force | Out-Null
Get-ChildItem -LiteralPath $stage -File | ForEach-Object { Move-Item -LiteralPath $_.FullName -Destination $release -Force }
Remove-Item -LiteralPath $stage
Move-Item -LiteralPath "$stage.zip" -Destination $zip -Force
[IO.File]::WriteAllLines("$dist/SHA256SUMS-v$version.txt", [string[]]($checksums + (Get-ChecksumLine $zip)), $utf8)
Write-Host "Verified $($jars.Count) clients and 2 plugins. Release: $zip"
