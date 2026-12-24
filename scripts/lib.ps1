# Shared helpers for setup.ps1, smoke.ps1 and teardown.ps1. Dot-source it; do not run it.
# Works in Windows PowerShell 5.1 and PowerShell 7+.

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$script:RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$script:BootstrapDir = Join-Path $script:RepoRoot 'infra/bootstrap'
$script:MainDir = Join-Path $script:RepoRoot 'infra/main'

function Write-Step([string]$Message) { Write-Host "==> $Message" }

function Exit-WithError([string]$Message) {
    [Console]::Error.WriteLine("ERROR: $Message")
    exit 1
}

# Runs a native command, or only prints it under -DryRun. Native commands do not throw on failure in
# PowerShell, so the exit code is checked here.
function Invoke-Run {
    param([string]$Exe, [string[]]$Arguments)
    if ($script:DryRun) {
        Write-Host "[dry-run] $Exe $($Arguments -join ' ')"
        return
    }
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe exited with code $LASTEXITCODE" }
}

# Output of a native command as a trimmed string; the fallback under -DryRun; empty if it fails.
function Get-Capture {
    param([string]$Fallback, [string]$Exe, [string[]]$Arguments)
    if ($script:DryRun) { return $Fallback }
    $output = & $Exe @Arguments 2>$null
    if ($LASTEXITCODE -ne 0 -or $null -eq $output) { return '' }
    return (($output | Out-String).Trim())
}

function Assert-Tool([string]$Name, [string]$Hint) {
    if ($script:DryRun) { return }
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) {
        Exit-WithError "$Name is not installed. $Hint"
    }
}

# Asks for the word "yes" unless -Yes was given.
function Confirm-Step([string]$Question) {
    if ($script:Yes -or $script:DryRun) { return }
    $answer = Read-Host "$Question Type `"yes`" to continue"
    if ($answer -ne 'yes') { Exit-WithError 'stopped; nothing further was changed.' }
}

function Resolve-Project {
    if (-not $script:Project -and -not $script:DryRun) {
        $script:Project = Get-Capture '' 'gcloud' @('config', 'get-value', 'project')
    }
    if (-not $script:Project -and $script:DryRun) { $script:Project = 'example-project' }
    if (-not $script:Project) {
        Exit-WithError 'no project. Pass -Project PROJECT_ID (a dedicated project, with billing linked).'
    }
}

function Get-TerraformOutput([string]$Dir, [string]$Name) {
    $value = & terraform "-chdir=$Dir" output -raw $Name
    if ($LASTEXITCODE -ne 0) { throw "terraform output $Name failed" }
    return $value
}

# The account the operator is logged in as, in IAM member form.
function Get-OperatorMember {
    $account = Get-Capture '' 'gcloud' @('config', 'get-value', 'account')
    if (-not $account) { Exit-WithError 'gcloud has no active account. Run: gcloud auth login' }
    if ($account -like '*.gserviceaccount.com') { return "serviceAccount:$account" }
    return "user:$account"
}

# The billing account ID linked to the project (like 012345-6789AB-CDEF01). The Cloud Billing API
# rate-limits, and a blank answer handed to Terraform would replace the budget with a blank account:
# the old budget is deleted and the new one cannot be created. So ask again a few times, check the
# shape of the answer, and stop before anything is changed if it is wrong.
function Get-BillingAccount([string]$ProjectId) {
    if ($script:DryRun) { return '000000-000000-000000' }
    for ($attempt = 1; $attempt -le 6; $attempt++) {
        $name = (Get-Capture '' 'gcloud' @('billing', 'projects', 'describe', $ProjectId, '--format=value(billingAccountName)')) -replace '^billingAccounts/', ''
        if ($name -match '^[0-9A-Fa-f]{6}-[0-9A-Fa-f]{6}-[0-9A-Fa-f]{6}$') { return $name }
        Start-Sleep -Seconds ($attempt * 10)
    }
    Exit-WithError "could not read the billing account of project $ProjectId (rate limited, or no access). Nothing was changed; try again in a minute."
}
