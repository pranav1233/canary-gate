<#
.SYNOPSIS
Runs the evaluation as a Cloud Run Job, so that it does not depend on your laptop being awake.
Needs setup.ps1 -WithEval first.

.DESCRIPTION
start   begins the run (about 6 to 7 hours for the 50 releases). It resumes from the results already
        in the bucket, so starting again after a crash continues instead of repeating.
status  shows the latest execution and how many releases have finished.
fetch   copies everything the run wrote (results.csv, report.md and one folder per release with the
        request log, rollout and decisions) into -Out, default eval/ in this repository.

.EXAMPLE
./scripts/eval.ps1 start -Project my-canary-gate-project
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory, Position = 0)][ValidateSet('start', 'status', 'fetch')][string]$Action,
    [string]$Project = $env:PROJECT_ID,
    [string]$Region = $(if ($env:REGION) { $env:REGION } else { 'us-central1' }),
    [string]$Out,
    [switch]$Yes,
    [switch]$DryRun
)

. (Join-Path $PSScriptRoot 'lib.ps1')
$script:Project = $Project
$script:Yes = [bool]$Yes
$script:DryRun = [bool]$DryRun
Resolve-Project
$Project = $script:Project
if (-not $Out) { $Out = Join-Path $script:RepoRoot 'eval' }

Assert-Tool 'gcloud' 'Install the Google Cloud CLI.'
Assert-Tool 'terraform' 'Install Terraform.'

if ($DryRun) {
    $job = 'canary-gate-eval'
    $bucket = 'example-eval-bucket'
}
else {
    try {
        $job = Get-TerraformOutput $script:MainDir 'eval_job'
        $bucket = Get-TerraformOutput $script:MainDir 'eval_bucket'
    }
    catch {
        Exit-WithError "no evaluation Job in this deployment. Create it with: scripts/setup.ps1 -Project $Project -WithEval"
    }
}

switch ($Action) {
    'start' {
        Write-Host @"

About to start the evaluation Job $job in project $Project.

  - 50 releases (20 healthy, 30 with an injected fault), 3 at a time, 10 requests/s to each target.
  - About 6 to 7 hours. About 0.6 million requests. Nothing needs your computer after this starts.
  - Expected cost: `$0 on the free tiers. Worst case, with no free tier, about `$2 (an estimate: the
    run is billed by Cloud Run, not by this script). The budget alert only notifies, it does not stop.
  - Releases already finished in gs://$bucket/evaluation are kept and not repeated.

"@
        Confirm-Step 'Start the evaluation?'
        Invoke-Run 'gcloud' @('run', 'jobs', 'execute', $job, '--project', $Project, '--region', $Region, '--async')
        Write-Host "Watch it:  scripts/eval.ps1 status -Project $Project"
    }
    'status' {
        if ($DryRun) { Write-Host "[dry-run] would show the latest execution of $job and how many releases have finished"; return }
        Write-Step 'Latest execution'
        & gcloud run jobs executions list --job $job --project $Project --region $Region --limit 1 `
            '--format=table(name,status.runningCount:label=RUNNING,status.succeededCount:label=SUCCEEDED,status.failedCount:label=FAILED,status.completionTime:label=COMPLETED)'
        $rows = @(& gcloud storage cat "gs://$bucket/evaluation/results.csv" 2>$null | Select-Object -Skip 1 | Where-Object { $_ })
        Write-Step "Finished releases: $($rows.Count) of 50"
    }
    'fetch' {
        Write-Step "Copying gs://$bucket/evaluation to $Out"
        if (-not $DryRun) { New-Item -ItemType Directory -Force -Path $Out | Out-Null }
        Invoke-Run 'gcloud' @('storage', 'rsync', '--recursive', "gs://$bucket/evaluation", $Out)
        Write-Host "Done. The summary is $(Join-Path $Out 'report.md'); rebuild it any time with:"
        Write-Host "  java -jar loadgen/target/loadgen.jar report --dir $Out"
    }
}
