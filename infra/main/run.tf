# The controller owns each target service's image, environment, revisions and traffic once it exists.
# Terraform creates the service and owns everything else, so it must not fight the controller.

resource "google_cloud_run_v2_service" "target" {
  for_each = toset(local.target_names)

  name                = each.key
  location            = var.region
  deletion_protection = false
  ingress             = "INGRESS_TRAFFIC_ALL" # reachable, but every request needs an ID token (no allUsers invoker)

  template {
    service_account                  = google_service_account.target.email
    max_instance_request_concurrency = 80
    timeout                          = "30s"

    scaling {
      min_instance_count = 0 # idle costs nothing
      max_instance_count = 3 # the cap on a runaway
    }

    containers {
      image = var.target_image

      resources {
        limits = {
          cpu    = "1"
          memory = "512Mi"
        }
        cpu_idle          = true # request-based billing
        startup_cpu_boost = true
      }

      env {
        name  = "APP_VERSION"
        value = "1"
      }
      env {
        name  = "FAULT_ERROR_RATE"
        value = "0"
      }
      env {
        name  = "FAULT_LATENCY_MS"
        value = "0"
      }

      startup_probe {
        http_get {
          path = "/healthz"
        }
        period_seconds    = 3
        timeout_seconds   = 2
        failure_threshold = 20
      }
    }
  }

  lifecycle {
    ignore_changes = [
      template[0].containers[0].image,
      template[0].containers[0].env,
      template[0].revision,
      traffic,
      client,
      client_version,
    ]
  }
}

resource "google_cloud_run_v2_service" "controller" {
  name                = local.controller_name
  location            = var.region
  deletion_protection = false
  ingress             = "INGRESS_TRAFFIC_ALL"

  template {
    service_account                  = google_service_account.controller.email
    max_instance_request_concurrency = 40
    timeout                          = "300s" # a Cloud Tasks delivery may wait on Cloud Run and Monitoring

    scaling {
      min_instance_count = 0
      max_instance_count = 2
    }

    containers {
      image = var.controller_image

      resources {
        limits = {
          cpu    = "1"
          memory = "1Gi"
        }
        cpu_idle          = true
        startup_cpu_boost = true
      }

      env {
        name  = "SPRING_PROFILES_ACTIVE"
        value = "gcp"
      }
      env {
        name  = "GOOGLE_CLOUD_PROJECT"
        value = var.project_id
      }
      env {
        name  = "CANARYGATE_LOCATION"
        value = var.region
      }
      env {
        name  = "CANARYGATE_SERVICES"
        value = join(",", local.target_names)
      }
      env {
        name  = "CANARYGATE_TASKS_QUEUE"
        value = google_cloud_tasks_queue.wakeups.name
      }
      env {
        name  = "CANARYGATE_TASKS_INVOKER"
        value = google_service_account.tasks.email
      }
      env {
        name  = "CONTROLLER_URL"
        value = local.controller_url
      }

      startup_probe {
        http_get {
          path = "/healthz"
        }
        period_seconds    = 3
        timeout_seconds   = 2
        failure_threshold = 40
      }
    }
  }

  lifecycle {
    # CI deploys new controller images; Terraform must not roll them back.
    ignore_changes = [
      template[0].containers[0].image,
      template[0].revision,
      client,
      client_version,
    ]
  }

  depends_on = [
    google_firestore_database.default,
    google_cloud_tasks_queue.wakeups,
  ]
}

# The deterministic URL is documented behaviour, but it is what the controller is told about itself,
# so this says so loudly if it ever stops being true.
# Cloud Run serves a service at more than one URL, and `uri` reports only one of them. The controller
# is told the deterministic one (service-PROJECTNUMBER.REGION.run.app), so that is the one that has
# to be among the URLs Cloud Run really serves; otherwise Cloud Tasks callbacks would go nowhere.
check "controller_url_is_served" {
  assert {
    condition     = contains(google_cloud_run_v2_service.controller.urls, local.controller_url)
    error_message = "Cloud Run serves the controller at ${join(", ", google_cloud_run_v2_service.controller.urls)} but the controller was told ${local.controller_url}. Cloud Tasks callbacks will fail until CONTROLLER_URL is one of them."
  }
}
