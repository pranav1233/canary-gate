# Core Terraform rules only (the plugin ships inside tflint, so CI needs no download).
plugin "terraform" {
  enabled = true
  preset  = "recommended"
}
