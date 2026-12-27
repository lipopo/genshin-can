# Run from repository root after :app:testDebugUnitTest. Use local JDK 17 and cached project dependencies.
$ErrorActionPreference = 'Stop'
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java).Source }
$gradle = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $HOME '.gradle' }
$modules = Join-Path $gradle 'caches/modules-2/files-2.1'
$libs = @(
    'org.jetbrains.kotlin/kotlin-stdlib/2.0.21',
    'org.jetbrains.kotlinx/kotlinx-serialization-core-jvm/1.7.3',
    'org.jetbrains.kotlinx/kotlinx-serialization-json-jvm/1.7.3',
    'org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.9.0'
) | ForEach-Object { Get-ChildItem "$modules/$_/*/*.jar" -File | Select-Object -ExpandProperty FullName }
$classes = 'app/build/tmp/kotlin-classes/debug'
if (!(Test-Path -LiteralPath $classes)) { throw 'Run :app:testDebugUnitTest before executing this probe.' }
$cp = $classes + ';' + ($libs -join ';')
& $java '-Dfile.encoding=UTF-8' -cp $cp "$PSScriptRoot/ReviewReplay.java"
if ($LASTEXITCODE -ne 0) { throw 'Replay probe failed.' }
$results = & $java '-Dfile.encoding=UTF-8' -cp $cp "$PSScriptRoot/ReviewMatrix.java"
if ($LASTEXITCODE -ne 0 -or $results.Count -ne 2143) { throw 'Incomplete benchmark.' }
New-Item -Path 'build/review' -ItemType Directory -Force | Out-Null
$results | Set-Content -Encoding utf8 'build/review/recheck.csv'
$original = Get-Content -LiteralPath "$PSScriptRoot/matrix.csv" -Encoding utf8
$diff = @(Compare-Object -ReferenceObject $original -DifferenceObject $results)
Write-Output "Runs $($results.Count - 1), differing CSV lines $($diff.Count). Current outputs saved to build/review/recheck.csv."
