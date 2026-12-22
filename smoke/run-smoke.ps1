param(
    [ValidateSet("legacy", "stable-4.0", "stable-4.1", "stable-4.2", "stable-4.3", "stable", "preview", "all")]
    [string]$Profile = "all"
)

$ErrorActionPreference = "Stop"
$repository = Split-Path -Parent $PSScriptRoot
$wrapper = Join-Path $repository "mvnw.cmd"

Push-Location $repository
try {
    & $wrapper verify -Psystem-tests "-Dvelocity.system.profiles=$Profile"
    if ($LASTEXITCODE -ne 0) {
        exit $LASTEXITCODE
    }
}
finally {
    Pop-Location
}
