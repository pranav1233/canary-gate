<#
.SYNOPSIS
Removes everything setup.ps1 created, then CHECKS that it is gone by listing what is left in the
project, instead of trusting Terraform's say-so.

.DESCRIPTION
-DeleteProject also deletes the whole Google Cloud project (recoverable for 30 days).
-DiscardResults is required if the evaluation bucket still holds results, because they are deleted
with it and cannot be brought back. Copy them first with scripts/eval.ps1 fetch.
#>
[CmdletBinding()]
param(
    [string]$Project = $env:PROJECT_ID,
    [string]$Region = $(if ($env:REGION) { $env:REGION } else { 'us-central1' }),
    [switch]$Yes,
    [switch]$DeleteProject,
    [switch]$DiscardResults,
    [switch]$DryRun
)

. (Join-Path $PSScriptRoot 'lib.ps1')
$script:Project = $Project
$script:Yes = [bool]$Yes
$script:DryRun = [bool]$DryRun
Resolve-Project
$Project = $script:Project

Assert-Tool 'terraform' 'Install Terraform.'
Assert-Tool 'gcloud' 'Install the Google Cloud CLI.'

Confirm-Step "This destroys every Canary Gate resource in project $Project."

$billingAccount = Get-BillingAccount $Project

# The results bucket is removed with everything else, contents included. Not even -Yes may do that
# by accident: with results in it, teardown stops unless -DiscardResults was given.
if (-not $DryRun) {
    $evalBucket = (& terraform "-chdir=$script:MainDir" output -raw eval_bucket 2>$null | Out-String).Trim()
    if ($LASTEXITCODE -ne 0) { $evalBucket = '' }
    if ($evalBucket) {
        $held = @(& gcloud storage ls "gs://$evalBucket" 2>$null)
        if ($held.Count -gt 0) {
            if ($DiscardResults) { Write-Warning "deleting the evaluation results in gs://$evalBucket, as -DiscardResults says." }
            else { Exit-WithError "gs://$evalBucket still holds evaluation results and teardown would delete them. Copy them with: scripts/eval.ps1 fetch -Project $Project   then repeat with -DiscardResults. Nothing was changed." }
        }
    }
}

# The variables only need to exist for a destroy; their values are not used.
Write-Step 'Destroying infra/main'
Invoke-Run 'terraform' @("-chdir=$script:MainDir", 'init', '-input=false')
Invoke-Run 'terraform' @("-chdir=$script:MainDir", 'destroy', '-input=false', '-auto-approve',
    '-var', "project_id=$Project", '-var', "region=$Region",
    '-var', 'target_image=unused', '-var', 'controller_image=unused', '-var', 'operator_member=user:unused@example.com')

Write-Step 'Destroying infra/bootstrap (the budget goes last)'
Invoke-Run 'terraform' @("-chdir=$script:BootstrapDir", 'init', '-input=false')
Invoke-Run 'terraform' @("-chdir=$script:BootstrapDir", 'destroy', '-input=false', '-auto-approve',
    '-var', "project_id=$Project", '-var', "region=$Region", '-var', "billing_account_id=$billingAccount")

# ---------------------------------------------------------------------------- verification

$script:Failed = $false

# PASS if the command prints nothing.
function Test-Empty([string]$Label, [string]$Exe, [string[]]$Arguments) {
    if ($script:DryRun) { Write-Host "[dry-run] would check: $Label"; return }
    $left = (& $Exe @Arguments 2>&1 | Out-String).Trim()
    if (-not $left) { Write-Host "PASS  $Label" }
    else { Write-Host "FAIL  $Label still has:`n$left"; $script:Failed = $true }
}

Write-Step "Verifying that nothing is left in $Project"
Test-Empty 'Cloud Run services' 'gcloud' @('run', 'services', 'list', '--project', $Project, '--region', $Region, '--format=value(name)')
Test-Empty 'Cloud Run jobs' 'gcloud' @('run', 'jobs', 'list', '--project', $Project, '--region', $Region, '--format=value(name)')
Test-Empty 'Cloud Storage buckets' 'gcloud' @('storage', 'buckets', 'list', '--project', $Project, '--format=value(name)')
Test-Empty 'Cloud Tasks queues' 'gcloud' @('tasks', 'queues', 'list', '--project', $Project, '--location', $Region, '--format=value(name)')
Test-Empty 'Cloud Scheduler jobs' 'gcloud' @('scheduler', 'jobs', 'list', '--project', $Project, '--location', $Region, '--format=value(name)')
Test-Empty 'Firestore databases' 'gcloud' @('firestore', 'databases', 'list', '--project', $Project, '--format=value(name)')
Test-Empty 'Artifact Registry repositories' 'gcloud' @('artifacts', 'repositories', 'list', '--project', $Project, '--location', $Region, '--format=value(name)')
Test-Empty 'Service accounts (cg-*)' 'gcloud' @('iam', 'service-accounts', 'list', '--project', $Project, '--filter=email~^cg-', '--format=value(email)')
Test-Empty 'Workload Identity pools' 'gcloud' @('iam', 'workload-identity-pools', 'list', '--project', $Project, '--location', 'global', '--format=value(name)')
Test-Empty 'Budgets' 'gcloud' @('billing', 'budgets', 'list', "--billing-account=$billingAccount", "--billing-project=$Project", "--filter=displayName~canary-gate.*$Project", '--format=value(name)')

if (-not $DryRun) {
    Write-Host 'Note: Cloud Logging entries age out under the project''s retention rules at no cost, and enabled'
    Write-Host 'APIs are left enabled. Neither is billable. Deleted queue and pool names stay reserved for a'
    Write-Host 'while; setup.ps1 uses fresh random names, so that never blocks a new setup.'
}

if ($script:Failed) { Exit-WithError 'teardown INCOMPLETE: see the FAIL lines above.' }

if ($DeleteProject) {
    Confirm-Step "Also delete the whole project $Project?"
    Invoke-Run 'gcloud' @('projects', 'delete', $Project, '--quiet')
}
if ($DryRun) { Write-Step 'Dry run: nothing was destroyed and nothing was verified.' }
else { Write-Step 'Teardown verified: nothing from Canary Gate is left.' }
