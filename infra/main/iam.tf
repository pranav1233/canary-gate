# One identity per job, each with the smallest scope that works (design doc section 7).

resource "google_service_account" "target" {
  account_id   = "cg-target"
  display_name = "Canary Gate demo target (runtime, no permissions)"
}

resource "google_service_account" "controller" {
  account_id   = "cg-controller"
  display_name = "Canary Gate controller (runtime)"
}

resource "google_service_account" "tasks" {
  account_id   = "cg-tasks"
  display_name = "Canary Gate task invoker (identity on Cloud Tasks and Scheduler tokens)"
}

resource "google_service_account" "loadgen" {
  account_id   = "cg-loadgen"
  display_name = "Canary Gate load generator (calls the targets)"
}

# ---------------------------------------------------------------------------------- controller

# Creating a revision through the Cloud Run Admin API is refused unless the caller itself may read
# the image (found on the first real rollout: PERMISSION_DENIED on artifactregistry.repositories.
# downloadArtifacts, although Cloud Run pulls the image with its own service agent). Read-only, and
# on this one repository, not the project.
resource "google_artifact_registry_repository_iam_member" "controller_reads_images" {
  project    = var.project_id
  location   = var.region
  repository = var.registry_repository_id
  role       = "roles/artifactregistry.reader"
  member     = "serviceAccount:${google_service_account.controller.email}"
}

# Update the target services' revisions and traffic, and only those services.
resource "google_cloud_run_v2_service_iam_member" "controller_manages_targets" {
  for_each = google_cloud_run_v2_service.target

  project  = var.project_id
  location = var.region
  name     = each.value.name
  role     = "roles/run.developer"
  member   = "serviceAccount:${google_service_account.controller.email}"
}

# A revision runs as the target's identity, so deploying one needs permission to act as it.
resource "google_service_account_iam_member" "controller_acts_as_target" {
  service_account_id = google_service_account.target.name
  role               = "roles/iam.serviceAccountUser"
  member             = "serviceAccount:${google_service_account.controller.email}"
}

# Create tasks, on this queue only.
resource "google_cloud_tasks_queue_iam_member" "controller_enqueues" {
  project  = var.project_id
  location = var.region
  name     = google_cloud_tasks_queue.wakeups.name
  role     = "roles/cloudtasks.enqueuer"
  member   = "serviceAccount:${google_service_account.controller.email}"
}

# Tasks carry an OIDC token for the task identity, so creating one needs permission to act as it.
resource "google_service_account_iam_member" "controller_acts_as_tasks" {
  service_account_id = google_service_account.tasks.name
  role               = "roles/iam.serviceAccountUser"
  member             = "serviceAccount:${google_service_account.controller.email}"
}

# Read metrics and read and write rollout state. Neither can be scoped to one resource; the project
# is dedicated, so these cover only this application's data.
resource "google_project_iam_member" "controller_reads_metrics" {
  project = var.project_id
  role    = "roles/monitoring.viewer"
  member  = "serviceAccount:${google_service_account.controller.email}"
}

resource "google_project_iam_member" "controller_uses_firestore" {
  project = var.project_id
  role    = "roles/datastore.user"
  member  = "serviceAccount:${google_service_account.controller.email}"
}

# ------------------------------------------------------------------------- who may call what

# Cloud Tasks and Cloud Scheduler call the controller as the task identity, and nothing else may.
resource "google_cloud_run_v2_service_iam_member" "tasks_invoke_controller" {
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.controller.name
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.tasks.email}"
}

resource "google_cloud_run_v2_service_iam_member" "operator_invokes_controller" {
  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.controller.name
  role     = "roles/run.invoker"
  member   = var.operator_member
}

resource "google_cloud_run_v2_service_iam_member" "operator_invokes_targets" {
  for_each = google_cloud_run_v2_service.target

  project  = var.project_id
  location = var.region
  name     = each.value.name
  role     = "roles/run.invoker"
  member   = var.operator_member
}

resource "google_cloud_run_v2_service_iam_member" "loadgen_invokes_targets" {
  for_each = google_cloud_run_v2_service.target

  project  = var.project_id
  location = var.region
  name     = each.value.name
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.loadgen.email}"
}

# The operator mints ID tokens for the load generator by impersonating its identity.
resource "google_service_account_iam_member" "operator_impersonates_loadgen" {
  service_account_id = google_service_account.loadgen.name
  role               = "roles/iam.serviceAccountTokenCreator"
  member             = var.operator_member
}
