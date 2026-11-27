#Requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('arm64-v8a', 'x86_64', IgnoreCase = $false)]
    [string[]] $Abi = @('arm64-v8a', 'x86_64'),
    [string] $SdkRoot = $env:ANDROID_SDK_ROOT,
    [string] $NdkRoot = $env:ANDROID_NDK_HOME,
    [string] $CMakeBin,
    [ValidateRange(1, 2147483647)]
    [int] $Jobs,
    [switch] $SourceOnly
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$revision = '382aeab430ba0e1b36334bea96a69831b6d5ea5e'
$sourceUrl = "https://codeload.github.com/chen08209/concord/tar.gz/$revision"
$sourceHash = 'c3817c96226036956130fbb00409e0636b4216a0448760330367234b276cbb9c'
$caName = 'cacert-2026-09-25.pem'
$caUrl = "https://curl.se/ca/$caName"
$caHash = 'a41b5d356aea97a529fe27e0f7316d2f9d946d75927476cf9cf1b90637d00505'
$cacheRoot = Join-Path $repo 'target/android-core'
$cache = Join-Path $cacheRoot $revision

function Get-VerifiedInput([string] $Url, [string] $Path, [string] $Sha256) {
    $inputPath = $Path
    $download = $null
    try {
        if (!(Test-Path -LiteralPath $Path)) {
            $download = "$Path.download"
            $inputPath = $download
            Invoke-WebRequest -Uri $Url -MaximumRedirection 0 -OutFile $download
        }
        if ((Get-FileHash -LiteralPath $inputPath -Algorithm SHA256).Hash -ine $Sha256) {
            throw "SHA-256 mismatch for $Url at $inputPath. Expected $Sha256."
        }
        if ($download) { [IO.File]::Move($download, $Path) }
    } finally {
        if ($download) { [IO.File]::Delete($download) }
    }
    [ordered]@{ url = $Url; sha256 = $Sha256 }
}

function Publish-CoreLibraries($Staged, $Destination, $Backup, $PendingRecord, $Record) {
    $hadLibraries = Test-Path -LiteralPath $Destination
    if ($hadLibraries) { [IO.Directory]::Move($Destination, $Backup) }
    $promoted = $false
    try {
        [IO.Directory]::Move($Staged, $Destination)
        $promoted = $true
        [IO.File]::Move($PendingRecord, $Record)
    } catch {
        if ($promoted) { [IO.Directory]::Move($Destination, $Staged) }
        if ($hadLibraries) { [IO.Directory]::Move($Backup, $Destination) }
        throw
    }
    if ($hadLibraries) { Remove-Item -LiteralPath $Backup -Recurse -Force -ErrorAction Continue }
}

New-Item -ItemType Directory -Path $cache -Force | Out-Null
$lock = [IO.File]::Open((Join-Path $cacheRoot 'build.lock'), 'OpenOrCreate', 'ReadWrite', 'None')
try {
    $sourceArchive = Join-Path $cache 'concord.tar.gz'
    $caBundle = Join-Path $cache $caName
    $provenance = [ordered]@{
        repository = 'https://github.com/chen08209/concord'
        commit = $revision
        source = Get-VerifiedInput $sourceUrl $sourceArchive $sourceHash
        caBundle = Get-VerifiedInput $caUrl $caBundle $caHash
    }
    if ($SourceOnly) {
        $provenance | ConvertTo-Json -Depth 4
        return
    }

    if (!$Abi) { throw 'Select at least one Android ABI.' }
    if (!$SdkRoot) { $SdkRoot = $env:ANDROID_HOME }
    if (!$NdkRoot -and $SdkRoot) { $NdkRoot = Join-Path $SdkRoot 'ndk/28.2.13676358' }
    if (!$NdkRoot) { throw 'Set ANDROID_SDK_ROOT or pass -NdkRoot.' }
    $NdkRoot = (Resolve-Path -LiteralPath $NdkRoot).Path
    if (!$CMakeBin -and $SdkRoot) { $CMakeBin = Join-Path $SdkRoot 'cmake/3.22.1/bin' }
    if ($CMakeBin) { $CMakeBin = (Resolve-Path -LiteralPath $CMakeBin).Path }

    $installedHosts = @(Get-ChildItem -LiteralPath (Join-Path $NdkRoot 'toolchains/llvm/prebuilt') -Directory)
    if ($installedHosts.Count -ne 1) { throw 'Expected one host toolchain in the Android NDK.' }
    $hostTools = $installedHosts[0]
    $expectedHost = if ($IsWindows) { 'windows' } elseif ($IsMacOS) { 'darwin' } else { 'linux' }
    if (!$hostTools.Name.StartsWith("$expectedHost-")) { throw "NDK toolchain $($hostTools.Name) cannot run on this host." }

    $bin = Join-Path $hostTools.FullName 'bin'
    $exe = if ($IsWindows) { '.exe' } else { '' }
    $wrapper = if ($IsWindows) { '.cmd' } else { '' }
    $sysroot = (Join-Path $hostTools.FullName 'sysroot').Replace('\', '/')
    $cmakeToolchain = (Join-Path $NdkRoot 'build/cmake/android.toolchain.cmake').Replace('\', '/')
    $api = 24
    $toolPath = @($bin, $env:PATH)
    if ($CMakeBin) { $toolPath = @($CMakeBin) + $toolPath }
    $cargoHome = if ($env:CARGO_HOME) { $env:CARGO_HOME } else { Join-Path $HOME '.cargo' }
    $cargoBin = Join-Path $cargoHome 'bin'
    if (Test-Path -LiteralPath $cargoBin) { $toolPath = @($cargoBin) + $toolPath }
    $targets = @{'arm64-v8a' = 'aarch64-linux-android'; 'x86_64' = 'x86_64-linux-android'}
    $machines = @{'arm64-v8a' = 'AArch64'; 'x86_64' = 'Advanced Micro Devices X86-64'}
    $exports = @(
        'concord_start', 'concord_set_platform_host', 'concord_init_dart_api', 'concord_open',
        'concord_open_callback', 'concord_send', 'concord_close', 'concord_adopt_fd'
    )

    $runId = [IO.Path]::GetRandomFileName()
    $run = Join-Path $cache $runId
    $source = Join-Path $run 'src'
    $targetDir = Join-Path $run 'target'
    $staged = Join-Path $run 'jniLibs'
    $destination = Join-Path $repo 'app/src/main/jniLibs'
    $backup = Join-Path $cache "jniLibs-$runId.previous"
    # Cargo searches parent directories for configuration.
    $cargoDirectory = Join-Path ([IO.Path]::GetTempPath()) "concord-android-$runId"
    $relativeCargoDirectory = [IO.Path]::GetRelativePath($repo, $cargoDirectory)
    if (![IO.Path]::IsPathRooted($relativeCargoDirectory) -and
        !$relativeCargoDirectory.StartsWith("..$([IO.Path]::DirectorySeparatorChar)")) {
        throw 'Use a system temporary directory outside this checkout to isolate Cargo configuration.'
    }
    New-Item -ItemType Directory -Path $run | Out-Null
    $createdCargoDirectory = $false
    try {
        New-Item -ItemType Directory -Path $source, $cargoDirectory | Out-Null
        $createdCargoDirectory = $true
        & tar -xf $sourceArchive -C $source --strip-components 1
        if ($LASTEXITCODE) { throw 'Could not extract the verified Concord source.' }
        [IO.File]::Copy($caBundle, (Join-Path $source 'assets/ca-certificates.crt'), $true)
        $toolchainSpec = Get-Content -LiteralPath (Join-Path $source 'rust-toolchain.toml') -Raw
        if ($toolchainSpec -notmatch '(?m)^channel\s*=\s*"([^"]+)"\s*$') {
            throw 'The pinned source does not specify a Rust toolchain channel.'
        }
        $rustChannel = $Matches[1]
        $manifest = Join-Path $source 'Cargo.toml'
        $cargoConfig = Join-Path $source '.cargo/config.toml'
        $provenance.rustToolchain = $rustChannel
        $provenance.libraries = [ordered]@{}

        if (Test-Path -LiteralPath $destination) {
            Copy-Item -LiteralPath $destination -Destination $staged -Recurse -Force
        }
        Push-Location -LiteralPath $cargoDirectory
        try {
            foreach ($architecture in ($Abi | Select-Object -Unique)) {
                $target = $targets[$architecture]
                $lower = $target.Replace('-', '_')
                $upper = $lower.ToUpperInvariant()
                $clangTarget = "$target$api"
                $toolchain = Join-Path $run "$architecture.cmake"
                $toolchainContent = @"
set(ANDROID_ABI "$architecture")
set(ANDROID_PLATFORM "android-$api")
include("$cmakeToolchain")
"@
                [IO.File]::WriteAllText($toolchain, $toolchainContent)

                $settings = @{
                    PATH = $toolPath -join [IO.Path]::PathSeparator
                    ANDROID_NDK_HOME = $NdkRoot
                    "CC_$lower" = Join-Path $bin "$clangTarget-clang$wrapper"
                    "CXX_$lower" = Join-Path $bin "$clangTarget-clang++$wrapper"
                    "AR_$lower" = Join-Path $bin "llvm-ar$exe"
                    "CFLAGS_$lower" = '-DNDEBUG'
                    "CXXFLAGS_$lower" = '-DNDEBUG'
                    "CMAKE_GENERATOR_$lower" = 'Ninja'
                    "CMAKE_TOOLCHAIN_FILE_$lower" = $toolchain
                    "BINDGEN_EXTRA_CLANG_ARGS_$lower" = "--sysroot=`"$sysroot`" --target=$clangTarget"
                    BORING_BSSL_RUST_CPPLIB = 'c++_static'
                    # Rust needs a real executable as the linker on Windows.
                    "CARGO_TARGET_${upper}_LINKER" = Join-Path $bin "clang$exe"
                    "CARGO_TARGET_${upper}_RUSTFLAGS" = "-C link-arg=--target=$clangTarget"
                    RUSTFLAGS = [NullString]::Value
                    CARGO_ENCODED_RUSTFLAGS = [NullString]::Value
                }
                $previous = @{}
                try {
                    foreach ($name in $settings.Keys) {
                        $previous[$name] = [Environment]::GetEnvironmentVariable($name) ?? [NullString]::Value
                        [Environment]::SetEnvironmentVariable($name, $settings[$name])
                    }
                    $cargoArgs = @("+$rustChannel", 'build', '--locked', '--release', '--target', $target,
                        '--target-dir', $targetDir, '--manifest-path', $manifest, '--config', $cargoConfig,
                        '-p', 'concord-android')
                    if ($Jobs) { $cargoArgs += @('--jobs', $Jobs) }
                    & cargo @cargoArgs
                    if ($LASTEXITCODE) { throw "Cargo failed for $architecture (exit $LASTEXITCODE)." }
                } finally {
                    foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $previous[$name]) }
                }

                $library = Join-Path $targetDir "$target/release/libconcord.so"
                if (!(Test-Path -LiteralPath $library -PathType Leaf)) {
                    throw "Cargo produced no libconcord.so for $architecture."
                }
                $elf = & (Join-Path $bin "llvm-readelf$exe") --file-header --dynamic $library
                if ($LASTEXITCODE -or !($elf -match '^\s*Type:\s+DYN\b') -or
                    !($elf -match "^\s*Machine:\s+$([regex]::Escape($machines[$architecture]))\s*$")) {
                    throw "Unexpected ELF type or machine for $architecture."
                }
                if ($elf -match '\(NEEDED\).*\[libc\+\+_shared\.so\]') {
                    throw "$architecture dynamically links the NDK C++ runtime."
                }
                $symbols = & (Join-Path $bin "llvm-nm$exe") --dynamic --defined-only --extern-only --format=just-symbols $library
                if ($LASTEXITCODE) { throw "Could not read the dynamic exports for $architecture." }
                $missing = $exports | Where-Object { $_ -cnotin $symbols }
                if ($missing) { throw "Missing exports for $architecture`: $($missing -join ', ')" }

                $stagedAbi = Join-Path $staged $architecture
                New-Item -ItemType Directory -Path $stagedAbi -Force | Out-Null
                $stagedLibrary = Join-Path $stagedAbi 'libconcord.so'
                [IO.File]::Copy($library, $stagedLibrary, $true)
                $stripped = Join-Path $run "$architecture.so"
                & (Join-Path $bin "llvm-strip$exe") --strip-unneeded -o $stripped $stagedLibrary
                if ($LASTEXITCODE) { throw "Could not strip the staged library for $architecture." }
                $provenance.libraries[$architecture] = [ordered]@{
                    jniLibsSha256 = (Get-FileHash -LiteralPath $stagedLibrary).Hash.ToLowerInvariant()
                    apkEntrySha256 = (Get-FileHash -LiteralPath $stripped).Hash.ToLowerInvariant()
                }
            }
        } finally {
            Pop-Location
        }

        $record = Join-Path $cache "core-$runId.json"
        $pendingRecord = Join-Path $run 'core.json'
        $provenance | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $pendingRecord -Encoding utf8
        Publish-CoreLibraries $staged $destination $backup $pendingRecord $record
        Write-Output "Core provenance: $record"
    } finally {
        if ($createdCargoDirectory) { Remove-Item -LiteralPath $cargoDirectory -Recurse -Force }
        Remove-Item -LiteralPath $run -Recurse -Force
    }
} finally {
    $lock.Dispose()
}
