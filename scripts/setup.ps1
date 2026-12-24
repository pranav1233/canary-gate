<#
.SYNOPSIS
Creates Canary Gate in one dedicated Google Cloud project.

.DESCRIPTION
Order matters for cost: the budget alert is created first, then the images, then everything else.
You run the logins and link billing yourself; this script checks they are done and stops if not.

-WithEval also creates what the evaluation needs: two more demo targets, a Cloud Run Job that runs
the load generator, and one private Cloud Storage bucket for its results (see scripts/eval.ps1).

.EXAMPLE
./scripts/setup.ps1 -Project my-canary-gate-project
#>
[CmdletBinding()]
param(
    [string]$Project = $env:PROJECT_ID,
    [string]$Region = $(if ($env:REGION) { $env:REGION } else { 'us-central1' }),
    [switch]$Yes,
    [switch]$WithEval,
    [switch]$DryRun
)

. (Join-Path $PSScriptRoot 'lib.ps1')
$script:Project = $Project
$script:Yes = [bool]$Yes
$script:DryRun = [bool]$DryRun
Resolve-Project
$Project = $script:Project

Write-Step 'Checking tools'
Assert-Tool 'terraform' 'Install it from https://developer.hashicorp.com/terraform/install'
Assert-Tool 'docker' 'Install Docker Desktop and start it.'
Assert-Tool 'gcloud' 'Install the Google Cloud CLI: https://cloud.google.com/sdk/docs/install'
Assert-Tool 'git' 'Install git.'

if (-not $DryRun) {
    & docker info *> $null
    if ($LASTEXITCODE -ne 0) { Exit-WithError 'the Docker daemon is not running.' }

    Write-Step 'Checking your Google Cloud login'
    if (-not (Get-Capture '' 'gcloud' @('auth', 'list', '--filter=status:ACTIVE', '--format=value(account)'))) {
        Exit-WithError 'you are not logged in. Run: gcloud auth login'
    }
    if (-not (Get-Capture '' 'gcloud' @('auth', 'application-default', 'print-access-token'))) {
        Exit-WithError 'Terraform needs application default credentials. Run: gcloud auth application-default login'
    }

    Write-Step "Checking project $Project"
    if (-not (Get-Capture '' 'gcloud' @('projects', 'describe', $Project, '--format=value(projectId)'))) {
        Exit-WithError "project $Project does not exist or you cannot see it. Create a new dedicated project first."
    }
    if ((Get-Capture '' 'gcloud' @('billing', 'projects', 'describe', $Project, '--format=value(billingEnabled)')) -ne 'True') {
        Exit-WithError "project $Project has no billing account. Link one yourself (this script will not): https://console.cloud.google.com/billing/linkedaccount?project=$Project"
    }
}

$billingAccount = Get-BillingAccount $Project

$evalNote = ''
if ($WithEval) {
    $evalNote = @"

  4. For the evaluation: two more demo targets (max 3 instances each), a Cloud Run Job that runs the
     load generator (a third image), and one private Cloud Storage bucket for its results.
"@
}

Write-Host @"

About to create resources in project $Project ($Region):

  1. A `$5/month budget with alerts at 50%, 90% and 100%.   (alerts only; they do not stop spending)
  2. An Artifact Registry repository, then two container images pushed to it.
  3. Cloud Run services: one demo target (max 3 instances) and the controller (max 2 instances),
     both scaling to zero, both requiring authentication. Firestore, a Cloud Tasks queue and a
     Cloud Scheduler job.$evalNote

Expected cost: `$0 on the free tiers. Nothing here runs when idle. Worst case for the evaluation
run, with no free tier at all, is about `$2. Remove everything with scripts/teardown.ps1.

"@
Confirm-Step 'Create these resources?'

# 1. Budget and registry first.
Write-Step 'Applying infra/bootstrap (budget alert, APIs, registry)'
Invoke-Run 'terraform' @("-chdir=$script:BootstrapDir", 'init', '-input=false')
Invoke-Run 'terraform' @("-chdir=$script:BootstrapDir", 'apply', '-input=false', '-auto-approve',
    '-var', "project_id=$Project", '-var', "region=$Region", '-var', "billing_account_id=$billingAccount")

$repo = if ($DryRun) { "$Region-docker.pkg.dev/$Project/canary-gate" } else { Get-TerraformOutput $script:BootstrapDir 'image_repository' }

# 2. Images. Cloud Run runs linux/amd64, whatever machine this is.
$sha = Get-Capture 'dev' 'git' @('-C', $script:RepoRoot, 'rev-parse', '--short', 'HEAD')
if (-not $sha) { $sha = 'dev' }
$tag = "$sha-$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds())"
$targetImage = "$repo/demo-target:$tag"
$controllerImage = "$repo/controller:$tag"
Write-Step "Building and pushing images ($tag)"
Invoke-Run 'gcloud' @('auth', 'configure-docker', "$Region-docker.pkg.dev", '--quiet')
Invoke-Run 'docker' @('build', '--platform', 'linux/amd64', '-f', (Join-Path $script:RepoRoot 'target-service/Dockerfile'), '-t', $targetImage, $script:RepoRoot)
Invoke-Run 'docker' @('build', '--platform', 'linux/amd64', '-f', (Join-Path $script:RepoRoot 'controller/Dockerfile'), '-t', $controllerImage, $script:RepoRoot)
Invoke-Run 'docker' @('push', $targetImage)
Invoke-Run 'docker' @('push', $controllerImage)

$loadgenRef = ''
if ($WithEval) {
    $loadgenImage = "$repo/loadgen:$tag"
    Invoke-Run 'docker' @('build', '--platform', 'linux/amd64', '-f', (Join-Path $script:RepoRoot 'loadgen/Dockerfile'), '-t', $loadgenImage, $script:RepoRoot)
    Invoke-Run 'docker' @('push', $loadgenImage)
    # Pin the Job to the pushed bytes, not to a tag that could be moved.
    $loadgenRef = Get-Capture "$repo/loadgen@sha256:0000000000000000000000000000000000000000000000000000000000000000" 'docker' @('inspect', '--format', '{{index .RepoDigests 0}}', $loadgenImage)
    if (-not $loadgenRef) { Exit-WithError 'could not read the digest of the pushed loadgen image.' }
}

# 3. The rest. The tfvars file holds your account name, so it is git-ignored.
$operator = if ($DryRun) { 'user:you@example.com' } else { Get-OperatorMember }
Write-Step 'Writing infra/main/terraform.tfvars'
if (-not $DryRun) {
    $tfvars = @"
project_id       = "$Project"
region           = "$Region"
target_image     = "$targetImage"
controller_image = "$controllerImage"
operator_member  = "$operator"
"@
    Set-Content -Path (Join-Path $script:MainDir 'terraform.tfvars') -Value $tfvars -Encoding ascii
}

# Without -WithEval an existing eval.auto.tfvars is left alone: removing it would make Terraform
# delete the evaluation bucket and the results in it.
if ($WithEval) {
    Write-Step 'Writing infra/main/eval.auto.tfvars'
    if (-not $DryRun) {
        $evalVars = @"
enable_eval_job   = true
demo_target_count = 3
loadgen_image     = "$loadgenRef"
"@
        Set-Content -Path (Join-Path $script:MainDir 'eval.auto.tfvars') -Value $evalVars -Encoding ascii
    }
}

Write-Step 'Applying infra/main'
Invoke-Run 'terraform' @("-chdir=$script:MainDir", 'init', '-input=false')
Invoke-Run 'terraform' @("-chdir=$script:MainDir", 'apply', '-input=false', '-auto-approve')

Write-Step 'Done.'
Write-Host "Next:  scripts/smoke.ps1 -Project $Project"
if ($WithEval) { Write-Host "Eval:  scripts/eval.ps1 start -Project $Project    (it takes hours; read scripts/eval.ps1 first)" }
Write-Host "Undo:  scripts/teardown.ps1 -Project $Project"
