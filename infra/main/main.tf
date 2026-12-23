data "google_project" "this" {
  project_id = var.project_id
}

# Names that cannot be reused for a while after deletion (Cloud Tasks queues, scheduler jobs, WIF pools)
# carry a random suffix, so a teardown followed by a setup never collides with a deleted name.
resource "random_id" "suffix" {
  byte_length = 3
}

locals {
  suffix = random_id.suffix.hex

  target_names = [for i in range(var.demo_target_count) : i == 0 ? "demo-target" : "demo-target-${i + 1}"]

  controller_name = "canary-gate-controller"

  # Cloud Run's deterministic URL. Known before the service exists, which lets the controller be told
  # its own address (for Cloud Tasks callbacks) without a circular reference. The check below
  # compares it with the real URL after apply.
  controller_url = "https://${local.controller_name}-${data.google_project.this.number}.${var.region}.run.app"

  registry = "${var.region}-docker.pkg.dev/${var.project_id}/${var.registry_repository_id}"
}

# ----------------------------------------------------------------------------------- Firestore

resource "google_firestore_database" "default" {
  name        = "(default)"
  location_id = var.firestore_location
  type        = "FIRESTORE_NATIVE"

  # So that `terraform destroy` really removes it.
  deletion_policy         = "DELETE"
  delete_protection_state = "DELETE_PROTECTION_DISABLED"
}

# --------------------------------------------------------------------------------- Cloud Tasks

resource "google_cloud_tasks_queue" "wakeups" {
  name     = "rollout-wakeups-${local.suffix}"
  location = var.region

  retry_config {
    max_attempts  = 100 # early deliveries are answered 503 and retried until their state is committed
    min_backoff   = "5s"
    max_backoff   = "60s"
    max_doublings = 3
  }

  rate_limits {
    max_dispatches_per_second = 5
    max_concurrent_dispatches = 5
  }
}

# ------------------------------------------------------------------------------ Cloud Scheduler

# The safety net for lost tasks: wakes the controller's sweeper every five minutes.
resource "google_cloud_scheduler_job" "sweeper" {
  name             = "canary-gate-sweeper-${local.suffix}"
  region           = var.region
  schedule         = "*/5 * * * *"
  time_zone        = "Etc/UTC"
  attempt_deadline = "120s"

  retry_config {
    retry_count = 1
  }

  http_target {
    http_method = "POST"
    uri         = "${local.controller_url}/internal/sweep"

    oidc_token {
      service_account_email = google_service_account.tasks.email
      audience              = local.controller_url
    }
  }

  depends_on = [google_cloud_run_v2_service.controller]
}
