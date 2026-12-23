<#
.SYNOPSIS
Checks the deployed system: authentication is enforced, the services answer, the controller's API works.

.DESCRIPTION
-Full also releases a deliberately faulty version through the controller under load and checks that
it is rolled back. That takes about ten minutes and needs Java 21.
#>
[CmdletBinding()]
param(
    [string]$Project = $env:PROJECT_ID,
    [switch]$Full,
    [switch]$DryRun
)

. (Join-Path $PSScriptRoot 'lib.ps1')
$script:Project = $Project
$script:Yes = $true
$script:DryRun = [bool]$DryRun

Assert-Tool 'terraform' 'Install Terraform.'
Assert-Tool 'gcloud' 'Install the Google Cloud CLI.'

$script:Failed = $false
function Write-Pass([string]$Message) { Write-Host "PASS  $Message" }
function Write-Fail([string]$Message) { Write-Host "FAIL  $Message"; $script:Failed = $true }

$controllerUrl = if ($DryRun) { 'https://controller.example' } else { Get-TerraformOutput $script:MainDir 'controller_url' }
$targetName = if ($DryRun) { 'demo-target' } else { Get-TerraformOutput $script:MainDir 'first_target_name' }
$targetUrl = if ($DryRun) { 'https://target.example' } else { Get-TerraformOutput $script:MainDir 'first_target_url' }
$token = Get-Capture 'dry-run-token' 'gcloud' @('auth', 'print-identity-token')

# The HTTP status of a GET, with or without a token. 4xx and 5xx must not throw here.
function Get-Status([string]$Url, [bool]$WithToken) {
    $headers = @{}
    if ($WithToken) { $headers['Authorization'] = "Bearer $token" }
    try {
        $response = Invoke-WebRequest -Uri $Url -Headers $headers -UseBasicParsing -ErrorAction Stop
        return [int]$response.StatusCode
    }
    catch {
        if ($_.Exception.Response) { return [int]$_.Exception.Response.StatusCode }
        throw
    }
}

# Not /healthz: Google's front end answers that path on *.run.app itself, with its own 404 page,
# before authentication and before the application (measured, docs/measurements.md).
$controllerProbe = "$controllerUrl/api/v1/rollouts"
$targetProbe = "$targetUrl/api/orders/ord-1"

Write-Step 'Authentication is enforced'
foreach ($url in @($controllerProbe, $targetProbe)) {
    if ($DryRun) { Write-Host "[dry-run] would check that GET $url without a token is refused (401 or 403)"; continue }
    $code = Get-Status $url $false
    if ($code -eq 401 -or $code -eq 403) { Write-Pass "no token -> $code  ($url)" }
    else { Write-Fail "no token -> $code, expected 401 or 403  ($url)" }
}

Write-Step 'Authenticated requests are served'
foreach ($url in @($controllerProbe, $targetProbe, "$targetUrl/info")) {
    if ($DryRun) { Write-Host "[dry-run] would check that GET $url with a token returns 200"; continue }
    $code = Get-Status $url $true
    if ($code -eq 200) { Write-Pass "token -> 200  ($url)" } else { Write-Fail "token -> $code, expected 200  ($url)" }
}

Write-Step 'The target reports its revision and fault settings'
if ($DryRun) {
    Write-Host "[dry-run] would GET $targetUrl/info and $targetUrl/api/orders/ord-1 with a token"
}
else {
    $headers = @{ Authorization = "Bearer $token" }
    $info = Invoke-RestMethod -Uri "$targetUrl/info" -Headers $headers
    if ($info.faults.errorRate -eq 0) { Write-Pass '/info shows no injected faults on the stable revision' }
    else { Write-Fail "/info shows errorRate $($info.faults.errorRate)" }
    $order = Invoke-WebRequest -Uri "$targetUrl/api/orders/ord-1" -Headers $headers -UseBasicParsing
    $revision = $order.Headers['X-Revision']
    if ($revision) { Write-Pass "X-Revision header present ($revision)" } else { Write-Fail 'no X-Revision header' }
}

if ($Full) {
    Write-Step 'Full check: release a faulty version and expect a rollback (about ten minutes)'
    Assert-Tool 'java' 'Install Java 21 to run the load generator.'
    $jar = Join-Path $script:RepoRoot 'loadgen/target/loadgen.jar'
    if (-not $DryRun -and -not (Test-Path $jar)) {
        Exit-WithError "$jar is missing. Build it first: mvn -pl loadgen -am package -DskipTests"
    }
    $out = Join-Path ([System.IO.Path]::GetTempPath()) "canary-gate-smoke-$([guid]::NewGuid().ToString('N'))"
    $image = if ($DryRun) { 'image' } else { Get-TerraformOutput $script:MainDir 'target_image' }
    $loadgenSa = if ($DryRun) { 'sa' } else { Get-TerraformOutput $script:MainDir 'loadgen_service_account' }
    Invoke-Run 'java' @('-jar', $jar, 'eval', '--controller', $controllerUrl, '--targets', "$targetName=$targetUrl",
        '--image', $image, '--out', $out, '--impersonate', $loadgenSa,
        '--healthy', '0', '--hard', '1', '--statistical', '0', '--subtle', '0')
    if (-not $DryRun) {
        if (Select-String -Path (Join-Path $out 'results.csv') -Pattern ',ROLLED_BACK,' -Quiet) { Write-Pass 'the faulty release was rolled back' }
        else { Write-Fail "the faulty release was not rolled back; see $out" }
    }
}

if ($DryRun) { Write-Step 'Dry run: nothing was checked and nothing was changed.'; exit 0 }
if ($script:Failed) { Exit-WithError 'some checks failed' }
Write-Step 'All checks passed'
