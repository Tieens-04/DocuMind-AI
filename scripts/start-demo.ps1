param(
    [switch]$Clean,
    [switch]$SkipChat,
    [switch]$NoBuild
)

$ErrorActionPreference = 'Stop'
$nodeArgs = @((Join-Path $PSScriptRoot 'start-demo.mjs'))
if ($Clean) { $nodeArgs += '--clean' }
if ($SkipChat) { $nodeArgs += '--skip-chat' }
if ($NoBuild) { $nodeArgs += '--no-build' }

& node @nodeArgs
exit $LASTEXITCODE
