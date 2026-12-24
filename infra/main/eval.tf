# The evaluation runs as a Cloud Run Job so that it does not depend on a laptop staying awake: while
# measuring from one, its sleep froze the load generator and shifted every timestamp (docs/
# measurements.md). The job is the same `loadgen eval` that runs locally. It authenticates as its own
# service account (no keys), and writes straight into a bucket mounted at /results.
#
# Everything here is off unless enable_eval_job = true.

locals {
  eval_enabled = var.enable_eval_job
}

resource "google_storage_bucket" "eval" {
  count = local.eval_enabled ? 1 : 0

  name                        = "${var.project_id}-eval-${local.suffix}"
  location                    = var.region
  storage_class               = "STANDARD"
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"

  # The results are copied out and committed; teardown must be able to remove the bucket with them.
  force_destroy = true

  depends_on = [terraform_data.eval_inputs]
}

# Fails the plan early, with a readable message, instead of failing inside the Cloud Run API.
resource "terraform_data" "eval_inputs" {
  lifecycle {
    precondition {
      condition     = !local.eval_enabled || var.loadgen_image != ""
      error_message = "enable_eval_job needs loadgen_image: build and push loadgen/Dockerfile first."
    }
  }
}

# The job's identity may write results to this bucket, and nothing else in storage.
resource "google_storage_bucket_iam_member" "loadgen_writes_results" {
  count = local.eval_enabled ? 1 : 0

  bucket = google_storage_bucket.eval[0].name
  role   = "roles/storage.objectAdmin"
  member = "serviceAccount:${google_service_account.loadgen.email}"
}

# The evaluation starts and inspects rollouts through the controller's API, so it needs to call it.
resource "google_cloud_run_v2_service_iam_member" "loadgen_invokes_controller" {
  count = local.eval_enabled ? 1 : 0

  project  = var.project_id
  location = var.region
  name     = google_cloud_run_v2_service.controller.name
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.loadgen.email}"
}

resource "google_cloud_run_v2_job" "eval" {
  count = local.eval_enabled ? 1 : 0

  name                = "canary-gate-eval"
  location            = var.region
  deletion_protection = false

  template {
    task_count  = 1 # one runner, which itself drives one worker per target service
    parallelism = 1

    template {
      service_account       = google_service_account.loadgen.email
      max_retries           = 0 # a failed run is looked at, then resumed by hand from results.csv
      timeout               = "${var.eval_timeout_hours * 3600}s"
      execution_environment = "EXECUTION_ENVIRONMENT_GEN2"

      containers {
        image = var.loadgen_image
        args = [
          "eval", "--adc",
          "--controller", google_cloud_run_v2_service.controller.uri,
          "--targets", join(",", [for name, s in google_cloud_run_v2_service.target : "${name}=${s.uri}"]),
          "--image", var.target_image,
          "--out", "/results/evaluation",
          "--seed", "42",
        ]

        resources {
          limits = {
            cpu    = "1"
            memory = "1Gi"
          }
        }

        volume_mounts {
          name       = "results"
          mount_path = "/results"
        }
      }

      volumes {
        name = "results"
        gcs {
          bucket    = google_storage_bucket.eval[0].name
          read_only = false
        }
      }
    }
  }

  lifecycle {
    ignore_changes = [client, client_version]
  }

  depends_on = [
    google_storage_bucket_iam_member.loadgen_writes_results,
    google_cloud_run_v2_service_iam_member.loadgen_invokes_controller,
  ]
}
