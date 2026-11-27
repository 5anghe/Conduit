#Requires -Version 7.0
[CmdletBinding(DefaultParameterSetName = 'Signed')]
param(
    [Parameter(ParameterSetName = 'Unsigned', Mandatory)][switch] $Unsigned,
    [Parameter(ParameterSetName = 'Signed')]
    [string] $PreviousApk,
    [Parameter(ParameterSetName = 'PinnedSigner', Mandatory)]
    [ValidatePattern('^[0-9a-fA-F]{64}$')][string] $SignerSha256,
    [string] $OutputDirectory
)

$ErrorActionPreference = 'Stop'
$android = Split-Path -Parent $PSScriptRoot
$release = Join-Path $android 'app/build/outputs/apk/release'
$metadata = Get-Content -Raw -LiteralPath (Join-Path $release 'output-metadata.json') | ConvertFrom-Json
if (@($metadata.elements).Count -ne 2) { throw 'Expected exactly two release APKs, one for each ABI.' }
$sdk = $env:ANDROID_HOME
if (!$sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (!$sdk) { throw 'Set ANDROID_HOME to the Android SDK.' }
$buildTools = Join-Path $sdk 'build-tools/36.0.0'
$aapt = Join-Path $buildTools $(if ($IsWindows) { 'aapt2.exe' } else { 'aapt2' })
$signer = Join-Path $buildTools $(if ($IsWindows) { 'apksigner.bat' } else { 'apksigner' })
$zipalign = Join-Path $buildTools $(if ($IsWindows) { 'zipalign.exe' } else { 'zipalign' })
$ndk = Join-Path $sdk 'ndk/28.2.13676358/toolchains/llvm/prebuilt'
$hostTools = @(Get-ChildItem -LiteralPath $ndk -Directory)
if ($hostTools.Count -ne 1) { throw 'Expected one host toolchain in the Android NDK.' }
$llvm = Join-Path $hostTools[0].FullName 'bin'
$readelf = Join-Path $llvm $(if ($IsWindows) { 'llvm-readelf.exe' } else { 'llvm-readelf' })
$strip = Join-Path $llvm $(if ($IsWindows) { 'llvm-strip.exe' } else { 'llvm-strip' })

function Read-SignerDigest([string] $Apk) {
    $certificates = & $signer verify --print-certs $Apk
    if ($LASTEXITCODE) { throw "Invalid APK signature in $Apk." }
    $digest = @($certificates | Select-String '^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})$')
    if ($digest.Count -ne 1) { throw "Expected one signer in $Apk." }
    $digest[0].Matches[0].Groups[1].Value
}

$expectedSigner = if ($PreviousApk) { Read-SignerDigest (Resolve-Path -LiteralPath $PreviousApk).Path } else { $SignerSha256 }
$architectures = [ordered]@{
    'arm64-v8a' = @{ Machine = 'AArch64'; Edition = '手机平板版' }
    'x86_64' = @{ Machine = 'Advanced Micro Devices X86-64'; Edition = '模拟器版' }
}
$requiredLibraries = @('libapp.so', 'libflutter.so', 'libconcord.so', 'libconcord_jni.so')
$requiredAssets = @(
    'flutter_assets/NOTICES.Z',
    'flutter_assets/packages/prism_ui/shaders/ink_sparkle.frag',
    'flutter_assets/packages/prism_ui/shaders/liquid_glass.frag',
    'GPL-3.0.txt',
    'SOURCES.md',
    'prism-ui/NOTICE.txt',
    'smali-dexlib2/LICENSE.txt',
    'snakeyaml-engine/LICENSE.txt'
)
$artifacts = foreach ($abi in $architectures.Keys) {
    $output = @($metadata.elements | Where-Object { $_.filters.filterType -contains 'ABI' -and $_.filters.value -contains $abi })
    if ($output.Count -ne 1) { throw "Expected one release APK for $abi." }
    $apk = Join-Path $release $output[0].outputFile
    if ($Unsigned) {
        if (!$output[0].outputFile.EndsWith('-unsigned.apk')) { throw "Expected an unsigned Gradle output for $abi." }
    } else {
        $signerDigest = Read-SignerDigest $apk
        if ($expectedSigner -and $signerDigest -ine $expectedSigner) { throw "Unexpected signer in $apk." }
        $expectedSigner = $signerDigest
    }

    & $zipalign -c -P 16 4 $apk
    if ($LASTEXITCODE) { throw "16 KiB ZIP alignment failed for $apk." }
    $badging = & $aapt dump badging $apk
    $package = "package: name='$($metadata.applicationId)' versionCode='$($output[0].versionCode)' versionName='$($output[0].versionName)'"
    if ($LASTEXITCODE -or !($badging | Where-Object { $_.StartsWith($package) }) -or
        "native-code: '$abi'" -cnotin $badging -or 'application-debuggable' -in $badging -or
        "minSdkVersion:'26'" -cnotin $badging -or "targetSdkVersion:'36'" -cnotin $badging) {
        throw "Unexpected package, version, ABI, Android SDK or debuggable flag in $apk."
    }

    $archive = [IO.Compression.ZipFile]::OpenRead($apk)
    $temp = New-TemporaryFile
    $strippedCore = New-TemporaryFile
    try {
        $entries = @($archive.Entries | Where-Object FullName -Like 'lib/*.so')
        if ($entries | Where-Object FullName -NotLike "lib/$abi/*.so") { throw "Unexpected ABI library in $apk." }
        foreach ($library in $requiredLibraries) {
            if (!$archive.GetEntry("lib/$abi/$library")) { throw "Missing $library in $apk." }
        }
        foreach ($asset in $requiredAssets) {
            if (!$archive.GetEntry("assets/$asset")) { throw "Missing asset $asset in $apk." }
        }
        foreach ($entry in $entries) {
            if ($entry.CompressedLength -ne $entry.Length) { throw "Compressed library $($entry.FullName) in $apk." }
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $temp.FullName, $true)
            $elf = & $readelf --file-header --program-headers --wide $temp.FullName
            $segments = @($elf -match '^\s*LOAD\s+')
            if ($LASTEXITCODE -or !($elf -match '^\s*Type:\s+DYN\b') -or
                !($elf -match '^\s*Class:\s+ELF64\b') -or !($elf -match '^\s*Data:.*little endian') -or
                !($elf -match "^\s*Machine:\s+$([regex]::Escape($architectures[$abi].Machine))\s*$") -or !$segments) {
                throw "Invalid shared library $($entry.FullName) in $apk."
            }
            foreach ($segment in $segments) {
                $columns = $segment.Trim() -split '\s+'
                $offset = [Convert]::ToUInt64($columns[1], 16)
                $address = [Convert]::ToUInt64($columns[2], 16)
                $alignment = [Convert]::ToUInt64($columns[-1], 16)
                if ($alignment -lt 16384 -or $offset % $alignment -ne $address % $alignment) {
                    throw "Unaligned segment in $($entry.FullName) in $apk."
                }
            }
            if ($entry.Name -ceq 'libconcord.so') {
                $core = Join-Path $android "app/src/main/jniLibs/$abi/libconcord.so"
                & $strip --strip-unneeded -o $strippedCore.FullName $core
                if ($LASTEXITCODE -or (Get-FileHash $temp.FullName).Hash -cne (Get-FileHash $strippedCore.FullName).Hash) {
                    throw "The packaged core in $apk does not match the current Rust library for $abi."
                }
            }
        }
    } finally {
        $archive.Dispose()
        Remove-Item -LiteralPath $temp.FullName, $strippedCore.FullName
    }

    [pscustomobject]@{ Abi = $abi; Path = $apk; Version = $output[0].versionName; Code = $output[0].versionCode }
}

if ($artifacts[0].Version -cne $artifacts[1].Version -or $artifacts[0].Code -ne $artifacts[1].Code) {
    throw 'The release APK versions differ.'
}
$version = $artifacts[0].Version
$suffix = if ($Unsigned) { '-unsigned' } else { '' }
if (!$OutputDirectory) { $OutputDirectory = Join-Path $android "build/distributions/$version$suffix" }
$directory = New-Item -ItemType Directory -Force -Path $OutputDirectory
$checksums = foreach ($artifact in $artifacts) {
    $name = "Conduit-$version-$($architectures[$artifact.Abi].Edition)-$($artifact.Abi)$suffix.apk"
    $destination = Join-Path $directory.FullName $name
    Copy-Item -LiteralPath $artifact.Path -Destination $destination
    $hash = (Get-FileHash -LiteralPath $destination -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $name"
}
$checksumText = ($checksums -join "`n") + "`n"
[IO.File]::WriteAllText((Join-Path $directory.FullName 'SHA256SUMS'), $checksumText)
Write-Output "Archived both release APKs in $($directory.FullName)."
if ($expectedSigner) { Write-Output "Signer SHA-256 $expectedSigner" }
