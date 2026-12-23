variable "project_id" {
  description = "A dedicated Google Cloud project for Canary Gate, with billing already linked. One project makes teardown clean."
  type        = string
}

variable "region" {
  description = "Region for Cloud Run, Cloud Tasks, Cloud Scheduler and Artifact Registry. us-central1 is on Cloud Run's free-tier list."
  type        = string
  default     = "us-central1"
}

variable "billing_account_id" {
  description = "Billing account that pays for the project, like 012345-6789AB-CDEF01. `gcloud billing projects describe PROJECT_ID` shows it."
  type        = string
}

variable "budget_amount" {
  description = "Monthly budget for the project, in the billing account's currency. Alerts at 50%, 90% and 100%. A budget alert only notifies; it does not stop spending."
  type        = number
  default     = 5
}

variable "budget_currency" {
  description = "Must match the billing account's currency."
  type        = string
  default     = "USD"
}

variable "keep_image_versions" {
  description = "How many recent image versions the registry keeps; older ones are deleted so storage stays inside the free 0.5 GiB."
  type        = number
  default     = 3
}
