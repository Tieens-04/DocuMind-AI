# Recommended Docker Compose env when running against profile `loadtest` (`application-loadtest.yml` sets `1500ms` Redis & `90s` SSE automatically):
#   $env:SPRING_PROFILES_ACTIVE="dev,loadtest"
param(
    [ValidateSet("mixed", "live")]
    [string]$Mode = "mixed",
    [string]$BaseUrl = "",
    [int]$LiveVus = 4,
    [string]$SummaryOut = "",
    [switch]$CachedOnly,
    [int]$CachedUsers = 40
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$scriptName = if ($Mode -eq "mixed") { "k6-mixed-load.js" } else { "k6-live-ttft.js" }
$runId = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds().ToString()
$cachedOnlyValue = if ($CachedOnly) { "true" } else { "false" }

$localK6 = Get-Command k6 -ErrorAction SilentlyContinue
if ($localK6) {
    $effectiveBaseUrl = if ($BaseUrl) { $BaseUrl } else { "http://localhost:8081" }
    $k6Args = @(
        "run",
        "--env", "BASE_URL=$effectiveBaseUrl",
        "--env", "K6_RUN_ID=$runId",
        "--env", "K6_LIVE_VUS=$LiveVus",
        "--env", "K6_CACHED_ONLY=$cachedOnlyValue",
        "--env", "K6_CACHED_USERS=$CachedUsers"
    )
    if ($SummaryOut) {
        $k6Args += @("--summary-export", $SummaryOut)
    }
    $k6Args += (Join-Path $scriptDir $scriptName)
    & $localK6.Source @k6Args
    exit $LASTEXITCODE
}

$effectiveBaseUrl = if ($BaseUrl) { $BaseUrl } else { "http://host.docker.internal:8081" }
$mountSpec = "${scriptDir}:/scripts"
$dockerArgs = @(
    "run", "--rm",
    "--add-host=host.docker.internal:host-gateway",
    "-v", $mountSpec,
    "-e", "BASE_URL=$effectiveBaseUrl",
    "-e", "K6_RUN_ID=$runId",
    "-e", "K6_LIVE_VUS=$LiveVus",
    "-e", "K6_CACHED_ONLY=$cachedOnlyValue",
    "-e", "K6_CACHED_USERS=$CachedUsers",
    "grafana/k6:latest", "run"
)
if ($SummaryOut) {
    $summaryFileName = Split-Path -Leaf $SummaryOut
    $dockerArgs += @("--summary-export", "/scripts/$summaryFileName")
}
$dockerArgs += "/scripts/$scriptName"
& docker @dockerArgs
exit $LASTEXITCODE
