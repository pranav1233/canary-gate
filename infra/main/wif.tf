# Workload Identity Federation for GitHub Actions (milestone 4). GitHub proves who it is with a
# short-lived OIDC token; Google exchanges it for access to one service account. No key file exists
# anywhere.

resource "google_service_account" "ci" {
  count        = var.enable_github_wif ? 1 : 0
  account_id   = "cg-deployer"
  display_name = "Canary Gate CI (deploys from GitHub Actions through Workload Identity Federation)"
}

resource "google_iam_workload_identity_pool" "github" {
  count                     = var.enable_github_wif ? 1 : 0
  workload_identity_pool_id = "gh-${local.suffix}"
  display_name              = "GitHub Actions"
}

resource "google_iam_workload_identity_pool_provider" "github" {
  count                              = var.enable_github_wif ? 1 : 0
  workload_identity_pool_id          = google_iam_workload_identity_pool.github[0].workload_identity_pool_id
  workload_identity_pool_provider_id = "github"
  display_name                       = "GitHub OIDC"

  attribute_mapping = {
    "google.subject"          = "assertion.sub"
    "attribute.repository"    = "assertion.repository"
    "attribute.repository_id" = "assertion.repository_id"
    "attribute.ref"           = "assertion.ref"
  }

  # Only this repository (by its numeric id, which cannot be re-registered by someone else) and only
  # the main branch can get in at all.
  attribute_condition = "assertion.repository_id == '${var.github_repository_id}' && assertion.ref == 'refs/heads/main'"

  oidc {
    issuer_uri = "https://token.actions.githubusercontent.com"
  }

  lifecycle {
    precondition {
      condition     = can(regex("^[0-9]+$", var.github_repository_id))
      error_message = "github_repository_id must be the repository's numeric id: gh api repos/OWNER/NAME --jq .id"
    }
  }
}

# Let that repository act as the CI identity.
resource "google_service_account_iam_member" "github_acts_as_ci" {
  count              = var.enable_github_wif ? 1 : 0
  service_account_id = google_service_account.ci[0].name
  role               = "roles/iam.workloadIdentityUser"
  member             = "principalSet://iam.googleapis.com/${google_iam_workload_identity_pool.github[0].name}/attribute.repository_id/${var.github_repository_id}"
}

# What CI may do: push images, deploy the controller, and ask the controller to release the target.
# It does not run Terraform and has no project-level role.
resource "google_artifact_registry_repository_iam_member" "ci_pushes_images" {
  count      = var.enable_github_wif ? 1 : 0
  project    = var.project_id
  location   = var.region
  repository = var.registry_repository_id
  role       = "roles/artifactregistry.writer"
  member     = "serviceAccount:${google_service_account.ci[0].email}"
}

resource "google_cloud_run_v2_service_iam_member" "ci_deploys_controller" {
  count    = var.enable_github_wif ? 1 : 0
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.controller.name
  role     = "roles/run.developer"
  member   = "serviceAccount:${google_service_account.ci[0].email}"
}

resource "google_cloud_run_v2_service_iam_member" "ci_invokes_controller" {
  count    = var.enable_github_wif ? 1 : 0
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.controller.name
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.ci[0].email}"
}

resource "google_service_account_iam_member" "ci_acts_as_controller" {
  count              = var.enable_github_wif ? 1 : 0
  service_account_id = google_service_account.controller.name
  role               = "roles/iam.serviceAccountUser"
  member             = "serviceAccount:${google_service_account.ci[0].email}"
}
