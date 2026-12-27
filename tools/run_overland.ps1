# Run a bounded, movement-only field session without installing or replacing the user's app.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Serial,
    [ValidateRange(1,2000)][int]$Steps = 120,
    [ValidateSet('OFF','SHADOW','ACTIVE')][string]$WaypointMode = 'OFF',
    [switch]$Heatmap,
    [switch]$Run
)
$ErrorActionPreference = 'Stop'
$mode = $WaypointMode.ToUpperInvariant()
if ($Heatmap -and $mode -eq 'OFF') { throw 'Heatmap requires SHADOW or ACTIVE.' }
$source = if ($Heatmap) { 'heatmap' } else { 'sectors' }
$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root 'app/build/outputs/apk/debug/app-debug.apk'

function Invoke-GameDevice {
    & adb -s $Serial @args
    if ($LASTEXITCODE -ne 0) { throw "adb failed ($LASTEXITCODE)" }
}

if (-not (Test-Path -LiteralPath $apk)) { throw 'Build :app:assembleDebug first.' }
$activity = Invoke-GameDevice shell 'dumpsys activity activities | grep topResumedActivity | head -1'
if ($activity -notmatch ' com\.miHoYo\.Yuanshen/') { throw 'Open the game first.' }
if (-not $Run) {
    Write-Output "Ready for $Steps steps. Stop other controllers and use -Run to start."
    return
}
$id = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
$remote = "/data/local/tmp/jev_walk_$id"
$output = Join-Path $root "build/overland/$id"
New-Item -ItemType Directory -Force -Path $output | Out-Null
Invoke-GameDevice shell "mkdir -m 700 $remote"
Write-Output "Stop from a second terminal with adb -s $Serial shell touch $remote/stop"
Write-Output "Local log folder $output"
Invoke-GameDevice push $apk "$remote/runner.apk"
Invoke-GameDevice shell "chmod 400 $remote/runner.apk"
# CLASSPATH is intentionally a single debug APK. It provides the app code and the map/model assets.
try {
    Invoke-GameDevice shell "CLASSPATH=$remote/runner.apk app_process /system/bin com.teyvat.companion.core.shizuku.OverlandRun $Steps $remote $mode $source" |
        Tee-Object -FilePath (Join-Path $output 'run.log')
} finally {
    Invoke-GameDevice shell "touch $remote/stop"
    if ((Invoke-GameDevice shell "if test -f $remote/trace.jsonl; then echo yes; fi") -eq 'yes') {
        Invoke-GameDevice pull "$remote/trace.jsonl" (Join-Path $output 'trace.jsonl')
    }
    if ((Invoke-GameDevice shell "if test -f $remote/waypoints.jsonl; then echo yes; fi") -eq 'yes') {
        Invoke-GameDevice pull "$remote/waypoints.jsonl" (Join-Path $output 'waypoints.jsonl')
    }
    # Only remove the exact files created for this run. Never remove installed app files.
    if ($remote -match '^/data/local/tmp/jev_walk_[0-9]+$') {
        Invoke-GameDevice shell "rm -f $remote/runner.apk $remote/trace.jsonl $remote/waypoints.jsonl"
    }
}
