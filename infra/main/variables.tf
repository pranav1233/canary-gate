variable "project_id" {
  description = "The dedicated project that infra/bootstrap was applied to."
  type        = string
}

variable "region" {
  type    = string
  default = "us-central1"
}

variable "target_image" {
  description = "Image of the demo target, REGION-docker.pkg.dev/PROJECT/canary-gate/demo-target:TAG. Only used to create the first revision; the controller owns the image afterwards."
  type        = string
}

variable "controller_image" {
  description = "Image of the controller. CI replaces it on each deploy."
  type        = string
}

variable "demo_target_count" {
  description = "How many demo target services to create. 1 for the demo; the evaluation can use more to run rollouts in parallel."
  type        = number
  default     = 1

  validation {
    condition     = var.demo_target_count >= 1 && var.demo_target_count <= 5
    error_message = "demo_target_count must be between 1 and 5."
  }
}

variable "operator_member" {
  description = "IAM member for the person operating the system, like user:name@example.com. Gets run.invoker on every service and may impersonate the load generator's identity. Put it in terraform.tfvars, which is git-ignored."
  type        = string
}

variable "firestore_location" {
  description = "Firestore location. The free quota applies to the (default) database in any location."
  type        = string
  default     = "us-central1"
}

variable "registry_repository_id" {
  description = "The Artifact Registry repository created by infra/bootstrap."
  type        = string
  default     = "canary-gate"
}

variable "enable_github_wif" {
  description = "Create Workload Identity Federation for GitHub Actions (milestone 4). No keys are ever created."
  type        = bool
  default     = false
}

variable "github_repository" {
  description = "owner/name of the repository allowed to deploy, for example pranav1233/canary-gate."
  type        = string
  default     = ""
}

variable "github_repository_id" {
  description = "The repository's numeric id (gh api repos/OWNER/NAME --jq .id). The pool trusts the id, not the name, because names can be re-registered by someone else."
  type        = string
  default     = ""
}
