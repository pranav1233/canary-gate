# Reading a project uses the Cloud Resource Manager API, which a brand-new project does not have
# enabled yet. This stack is what enables it, so the read has to wait for that.
data "google_project" "this" {
  project_id = var.project_id

  depends_on = [google_project_service.apis]
}

locals {
  # Everything the later stack and the scripts call. Enabling an API costs nothing.
  apis = [
    "billingbudgets.googleapis.com", # the budget below
    "serviceusage.googleapis.com",
    "cloudresourcemanager.googleapis.com",
    "iam.googleapis.com",
    "iamcredentials.googleapis.com", # service account impersonation and ID tokens
    "sts.googleapis.com",            # Workload Identity Federation for CI
    "artifactregistry.googleapis.com",
    "run.googleapis.com",
    "cloudtasks.googleapis.com",
    "cloudscheduler.googleapis.com",
    "firestore.googleapis.com",
    "monitoring.googleapis.com",
    "logging.googleapis.com",
    "storage.googleapis.com", # the evaluation job writes its results to a bucket
  ]
}

resource "google_project_service" "apis" {
  for_each = toset(local.apis)

  project = var.project_id
  service = each.key

  # Leaving APIs enabled on destroy avoids ordering failures; an enabled API has no cost.
  disable_on_destroy = false
}

# The budget comes first: nothing billable is created by this repository before it exists.
resource "google_billing_budget" "this" {
  billing_account = var.billing_account_id
  display_name    = "canary-gate (${var.project_id})"

  budget_filter {
    projects        = ["projects/${data.google_project.this.number}"]
    calendar_period = "MONTH"
  }

  amount {
    specified_amount {
      currency_code = var.budget_currency
      units         = tostring(var.budget_amount)
    }
  }

  threshold_rules {
    threshold_percent = 0.5
  }
  threshold_rules {
    threshold_percent = 0.9
  }
  threshold_rules {
    threshold_percent = 1.0
  }

  depends_on = [google_project_service.apis]
}

resource "google_artifact_registry_repository" "images" {
  location      = var.region
  repository_id = "canary-gate"
  description   = "Container images for the demo target and the controller"
  format        = "DOCKER"

  # Keep the newest few versions and delete the rest, so the registry stays inside its free tier.
  cleanup_policy_dry_run = false

  cleanup_policies {
    id     = "keep-recent"
    action = "KEEP"
    most_recent_versions {
      keep_count = var.keep_image_versions
    }
  }
  cleanup_policies {
    id     = "delete-the-rest"
    action = "DELETE"
    condition {
      tag_state = "ANY"
    }
  }

  depends_on = [google_project_service.apis]
}
