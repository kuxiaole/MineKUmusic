param([switch]$Offline, [switch]$PackageOnly, [switch]$Preview)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$root = $PSScriptRoot
$version = (ConvertFrom-StringData (Get-Content -LiteralPath "$root/version.properties" -Raw -Encoding UTF8)).version
if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'Invalid version.properties' }
$dist = Join-Path $root 'dist'
if ($Preview) { $dist = Join-Path $dist 'preview' }
$release = Join-Path $dist "release-v$version"
$utf8 = [Text.UTF8Encoding]::new($false)
$targets = @(Get-Content -LiteralPath "$root/modern26/targets.txt" -Encoding UTF8 | ForEach-Object { $_.Trim() } | Where-Object { $_ })
if (!$targets.Count -or ($targets | Group-Object | Where-Object Count -gt 1)) { throw 'Empty or duplicate client targets' }
foreach ($target in $targets) {
    if ($target -cnotmatch '^26\.\d+(\.\d+)?-(fabric|neoforge)$') { throw "Unsupported channel target: $target" }
}

# Do not merge a new build into a previous release containing discontinued clients.
if (Test-Path -LiteralPath $release) {
    $expected = @($targets | ForEach-Object { "MineKUmusic-$version+$_.jar" }) +
        @("MineKUmusic-server-$version.jar", "MineKUmusic-server-$version-velocity.jar",
          "MineKUmusic-server-$version+26.4.1-fabric.jar")
    $extra = Get-ChildItem -LiteralPath $release -File -Filter '*.jar' | Where-Object { $_.Name -notin $expected }
    if ($extra) { throw "Unrelated JARs in $release. Use -Preview or a new release version." }
}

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

function Invoke-GradleBuild($project, $tasks) {
    $options = @('-p', "$root/$project", '--console=plain', "-Dorg.gradle.java.home=$env:JAVA_HOME")
    if ($Offline) { $options += '--offline' }
    & "$root/modern26/gradlew.bat" @options @tasks
    if ($LASTEXITCODE -ne 0) { throw "$project build failed ($LASTEXITCODE)" }
}

if (!$PackageOnly) {
    $previousJava = $env:JAVA_HOME
    try {
        $env:JAVA_HOME = Resolve-BuildJdk 25
        Invoke-GradleBuild modern26 @('build')
        Invoke-GradleBuild server @('build', ':common:sources:test', ':common:core:test', ':common:ui:test')
    } finally { $env:JAVA_HOME = $previousJava }
}

function Read-JarEntry($file, $name, $requiredClass) {
    $jar = [IO.Compression.ZipFile]::OpenRead($file)
    try {
        if ($requiredClass -and !$jar.GetEntry($requiredClass)) { throw "Missing $requiredClass in $file" }
        $entry = $jar.GetEntry($name)
        if (!$entry) { throw "Missing $name in $file" }
        $reader = [IO.StreamReader]::new($entry.Open())
        try { return $reader.ReadToEnd() } finally { $reader.Dispose() }
    } finally { $jar.Dispose() }
}

$jars = foreach ($target in $targets) {
    $file = "$root/modern26/versions/$target/build/libs/MineKUmusic-$version+$target.jar"
    $loader = $target.Split('-')[1]
    $payload = "me/sorihiko/dango/$loader/ServerMusicPayload.class"
    $meta = ConvertFrom-StringData (Read-JarEntry $file 'dangomusic-build.properties' $payload)
    if ($meta.version -ne $version -or $meta.target -ne $target) { throw "Wrong version or target in $file" }
    if ($loader -eq 'fabric') {
        # Loader checks the declared game range, which may span several patches (26.1.x).
        $props = ConvertFrom-StringData (Get-Content -LiteralPath "$root/modern26/versions/$target/gradle.properties" -Raw -Encoding UTF8)
        $mod = Read-JarEntry $file 'fabric.mod.json' | ConvertFrom-Json
        if ($mod.version -ne $version -or $mod.depends.minecraft -ne $props.minecraft_range) {
            throw "Wrong mod version or Minecraft range in $file (fabric.mod.json)"
        }
    }
    $file
}
$plugin = "$root/server/build/libs/MineKUmusic-server-$version.jar"
$proxy = "$root/server/build/libs/MineKUmusic-server-$version-velocity.jar"
$fabricServer = "$root/server/build/libs/MineKUmusic-server-$version+26.4.1-fabric.jar"
if ((Read-JarEntry $plugin 'plugin.yml') -notmatch "(?m)^version: '$([regex]::Escape($version))'\s*$") {
    throw "Wrong version in $plugin"
}
if ((Read-JarEntry $proxy 'velocity-plugin.json' | ConvertFrom-Json).version -ne $version) {
    throw "Wrong version in $proxy"
}
$fabricMod = Read-JarEntry $fabricServer 'fabric.mod.json' | ConvertFrom-Json
if ($fabricMod.id -ne 'minekumusic' -or $fabricMod.version -ne $version) {
    throw "Wrong mod id or version in $fabricServer"
}

# Build the archive from a fresh directory so previous releases and extra files cannot leak into it.
$stage = Join-Path $dist ".release-$version-$([guid]::NewGuid())"
New-Item -Path $stage -ItemType Directory -Force | Out-Null
foreach ($file in @($jars) + @($plugin, $proxy, $fabricServer)) { Copy-Item -LiteralPath $file -Destination $stage }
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
Write-Host "Verified $($jars.Count) clients, 2 plugins and 1 Fabric server mod. Release: $zip"
