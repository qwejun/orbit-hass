# Use the project's cached dependencies. Run from any directory after building once.
param([string]$Tools = (Join-Path $PSScriptRoot '../../orbit-tools'))
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$lib = Join-Path $Tools 'gradle-8.2/lib'
$java = Join-Path $Tools 'jdk17.0.21_1/bin/java.exe'
$cache = Join-Path $Tools 'cache/caches/modules-2/files-2.1'
if (!(Test-Path $java)) { $java = Join-Path $env:JAVA_HOME 'bin/java.exe' }
if (!(Test-Path $lib)) { $lib = Join-Path $env:GRADLE_HOME 'lib' }
if (!(Test-Path $cache)) {
    $homeDir = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $HOME '.gradle' }
    $cache = Join-Path $homeDir 'caches/modules-2/files-2.1'
}
function Get-OrbitJar([string]$group,[string]$name,[string]$version) {
    $jar = Get-ChildItem (Join-Path $cache "$group/$name/$version") -Filter "$name-$version.jar" -Recurse | Select-Object -First 1
    if (!$jar) { throw "Missing $name $version. Build the app first." }
    return $jar.FullName
}
$cp = @(
    (Join-Path $lib 'kotlin-stdlib-1.8.20.jar')
    (Get-OrbitJar com.google.code.gson gson 2.10.1)
    (Get-OrbitJar com.squareup.okhttp3 okhttp 4.12.0)
    (Get-OrbitJar com.squareup.okio okio-jvm 3.6.0)
    (Get-OrbitJar org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.7.3)
) -join ';'
$src = Join-Path $root 'app/src/main/java/com/orbit/hass/data'
$files = @((Get-ChildItem $src -Filter '*.kt').FullName) + @((Get-ChildItem $PSScriptRoot -Filter '*.kt').FullName)
$out = Join-Path $root 'app/build/check-orbit.jar'
node "$PSScriptRoot/webconfig.test.cjs"
if ($LASTEXITCODE) { throw 'Web form failed' }
& $java -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath $cp -d $out @files
if ($LASTEXITCODE) { throw 'JVM compilation failed' }
& $java -cp "$cp;$out" CatalogCheckKt
if ($LASTEXITCODE) { throw 'Catalog checks failed' }
node "$PSScriptRoot/loopback.cjs" $java "$cp;$out"
if ($LASTEXITCODE) { throw 'Sync checks failed' }

node "$PSScriptRoot/voice-loopback.cjs" $java "$cp;$out"
if ($LASTEXITCODE) { throw 'Voice checks failed' }
