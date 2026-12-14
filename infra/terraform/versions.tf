# why: pinning Terraform and the AWS provider versions makes `terraform plan`
# reproducible for anyone re-running this (interview demo, new lab session).
terraform {
  required_version = ">= 1.6.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.40"
    }
  }
}
