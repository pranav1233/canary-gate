output "project_number" {
  value = data.google_project.this.number
}

output "image_repository" {
  description = "Where setup pushes images, as REGION-docker.pkg.dev/PROJECT/REPO."
  value       = "${var.region}-docker.pkg.dev/${var.project_id}/${google_artifact_registry_repository.images.repository_id}"
}

output "budget_name" {
  value = google_billing_budget.this.name
}
