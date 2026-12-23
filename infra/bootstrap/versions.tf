terraform {
  required_version = ">= 1.6"

  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 8.12"
    }
  }
}

provider "google" {
  project = var.project_id
  region  = var.region

  # The Billing Budgets API is called as the project, not as a Google-owned project, so it needs the
  # project as the quota project.
  user_project_override = true
  billing_project       = var.project_id
}
