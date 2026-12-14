# AWS Academy Learner Lab: credentials rotate every session, so nothing in this
# directory may contain an access key. They come from the environment:
#
#   aws configure export-credentials --profile learner --format env
#
# and are read by the AWS provider automatically.

provider "aws" {
  region = var.aws_region
  # why: no access_key / secret_key here — Learner Lab issues temporary
  # credentials per session. Hard-coding them would break on rotation and risk
  # committing a secret (AGENTS.md section 5 forbids that).
}

data "aws_vpc" "default" {
  default = true
  # why: reuse the account's default VPC instead of building a new one —
  # Learner Lab quotas are small and a single-node lab gains nothing from its
  # own VPC, subnets or NAT gateway.
}

data "aws_subnets" "default" {
  filter {
    name   = "vpc-id"
    values = [data.aws_vpc.default.id]
  }
  filter {
    name   = "default-for-az"
    values = ["true"]
  }
  # why: the default VPC pre-creates one public subnet per AZ; listing them
  # (rather than taking one data source directly) avoids the "multiple subnets
  # found" error and lets us pick deterministically below.
}

data "aws_subnet" "first" {
  id = sort(data.aws_subnets.default.ids)[0]
  # why: sorted first subnet = stable, reproducible choice across runs, so
  # `terraform plan` stays clean.
}
