output "controller_url" {
  value = google_cloud_run_v2_service.controller.uri
}

output "target_urls" {
  value = { for name, s in google_cloud_run_v2_service.target : name => s.uri }
}

output "target_services" {
  value = local.target_names
}

output "queue" {
  value = google_cloud_tasks_queue.wakeups.name
}

output "loadgen_service_account" {
  value = google_service_account.loadgen.email
}

output "image_repository" {
  value = local.registry
}

output "workload_identity_provider" {
  description = "Value for the GitHub Actions auth step (milestone 4)."
  value       = var.enable_github_wif ? google_iam_workload_identity_pool_provider.github[0].name : null
}

output "ci_service_account" {
  value = var.enable_github_wif ? google_service_account.ci[0].email : null
}

output "target_image" {
  description = "The image the first target revision was created from."
  value       = var.target_image
}

output "first_target_name" {
  description = "Convenience for scripts: the first demo target."
  value       = local.target_names[0]
}

output "first_target_url" {
  value = google_cloud_run_v2_service.target[local.target_names[0]].uri
}

# Everything the deploy job in .github/workflows/ci.yml needs. None of it is secret (there is no key
# file anywhere), so these are repository variables, not secrets. Null until enable_github_wif = true.
output "github_actions_variables" {
  description = "Repository variables for the deploy job. The README shows the one-line command that sets them."
  value = var.enable_github_wif ? {
    GCP_PROJECT_ID         = var.project_id
    GCP_REGION             = var.region
    GCP_WIF_PROVIDER       = google_iam_workload_identity_pool_provider.github[0].name
    GCP_CI_SERVICE_ACCOUNT = google_service_account.ci[0].email
    GCP_IMAGE_REPOSITORY   = local.registry
    GCP_CONTROLLER_SERVICE = google_cloud_run_v2_service.controller.name
    GCP_CONTROLLER_URL     = google_cloud_run_v2_service.controller.uri
  } : null
}

output "eval_bucket" {
  description = "Where the evaluation job writes its results (null unless enable_eval_job)."
  value       = local.eval_enabled ? google_storage_bucket.eval[0].name : null
}

output "eval_job" {
  value = local.eval_enabled ? google_cloud_run_v2_job.eval[0].name : null
}
