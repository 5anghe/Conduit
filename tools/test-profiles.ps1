param(
    [Parameter(Mandatory)][string]$JsonJar,
    [Parameter(Mandatory)][string]$SnakeYamlJar,
    [string]$Java = 'java',
    [string]$Kotlinc = 'kotlinc',
    [string]$CompilerClasspath
)

$ErrorActionPreference = 'Stop'
$source = Join-Path $PSScriptRoot '../app/src/main/java/org/concord/android'
$tests = Join-Path $PSScriptRoot '../tests/profiles'
$main = @('ProfileStore', 'ProfileLibrary', 'ProfileProviderPaths', 'ProfileProviderNames', 'ProfileStorage', 'ProfileSubscription',
    'ProfileResources', 'ProfileYaml', 'ScopeStore', 'PanelController', 'LocalPanelServer') | ForEach-Object { Join-Path $source "$_.kt" }
$fixtures = @(Get-ChildItem -LiteralPath $tests -Filter '*.kt' | Select-Object -ExpandProperty FullName)
$classpath = @((Resolve-Path -LiteralPath $JsonJar).Path, (Resolve-Path -LiteralPath $SnakeYamlJar).Path)
$separator = [IO.Path]::PathSeparator
$build = Join-Path ([IO.Path]::GetTempPath()) ('concord-profiles-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $build | Out-Null
try {
    $jar = Join-Path $build 'profiles.jar'
    if ($CompilerClasspath) {
        $stdlib = $CompilerClasspath.Split($separator) | Where-Object { [IO.Path]::GetFileName($_) -like 'kotlin-stdlib-*' } | Select-Object -First 1
        if (!$stdlib) { throw 'CompilerClasspath must include kotlin-stdlib.' }
        $classpath += $stdlib
        & $Java -cp $CompilerClasspath org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath ($classpath -join $separator) -d $jar $main $fixtures
    } else {
        & $Kotlinc -classpath ($classpath -join $separator) -include-runtime -d $jar $main $fixtures
    }
    if ($LASTEXITCODE) { throw 'Profile tests did not compile.' }
    & $Java -cp ((@($jar) + $classpath) -join $separator) org.concord.android.ProfileStoreTestKt
    if ($LASTEXITCODE) { throw 'Profile tests failed.' }
} finally {
    Remove-Item -LiteralPath $build -Recurse -Force
}
