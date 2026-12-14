variable "aws_region" {
  # why: AWS Academy Learner Lab only offers a few regions; ap-southeast-1
  # (Singapore) is the usual pick for Cambodia and keeps latency low.
  description = "Region for the k3s node."
  type        = string
  default     = "ap-southeast-1"
}

variable "instance_type" {
  # why: t2.micro (free tier) has 1 GiB of RAM — too small for k3s + Spring Boot
  # + PostgreSQL together (the app alone peaks at 352 MiB). t2.small (2 GiB) is
  # the smallest size that runs the whole lab without swapping; Learner Lab
  # credit covers it.
  description = "EC2 size for the single k3s node."
  type        = string
  default     = "t2.small"
}

variable "admin_cidr" {
  # why: 0.0.0.0/0 keeps the lab usable from any network (Learner Lab IPs change
  # every session). For anything long-lived, tighten this to "x.x.x.x/32" — the
  # Security Group is the outer firewall, UFW is the inner one.
  description = "CIDR allowed to reach the node over SSH (port 22)."
  type        = string
  default     = "0.0.0.0/0"
}

variable "ssh_public_key_path" {
  # why: a dedicated key pair for this lab, never your personal key; the private
  # half (~/.ssh/bpl-infra) is also what ansible.cfg points at, so one key is
  # used for both provisioning and configuration.
  description = "Path to the SSH public key installed on the node."
  type        = string
  default     = "~/.ssh/bpl-infra.pub"
}
