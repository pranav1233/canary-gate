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
