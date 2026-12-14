# why: two firewalls protect this box on purpose. The Security Group is the
# cloud perimeter (stateful, deny-by-default, survives OS compromise), and UFW
# — configured by the Ansible lane — is the host-level firewall. An interviewer
# will ask "what stops an attacker if one layer fails?"; the answer is the
# other one.

resource "aws_security_group" "node" {
  name        = "bpl-node"
  description = "Single k3s node: SSH admin path plus HTTP/HTTPS for the Nginx front end."
  vpc_id      = data.aws_vpc.default.id

  ingress {
    description = "SSH is the only admin path into the box."
    from_port   = 22
    to_port     = 22
    protocol    = "tcp"
    cidr_blocks = [var.admin_cidr]
  }

  # why: port 6443 (Kubernetes API) is deliberately NOT opened — kubectl runs
  # over an SSH tunnel to localhost, so the control plane is never exposed to
  # the internet. Exposing 6443 is one of the most common k3s on AWS mistakes.
  ingress {
    description = "HTTP, redirected to HTTPS by Nginx."
    from_port   = 80
    to_port     = 80
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }

  ingress {
    description = "HTTPS: Nginx terminates TLS and proxies to the app."
    from_port   = 443
    to_port     = 443
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }

  # why: 9100 (node_exporter) is intentionally absent from the Security Group.
  # Prometheus runs as a pod on the same node, so the scrape never crosses the
  # ENI and the SG never sees it; UFW still gates it to the pod CIDR.
  egress {
    description = "All outbound: apt, GHCR image pulls, get.k3s.io installer."
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  tags = {
    Name    = "bpl-node"
    Project = "bank-platform-lab"
  }
}
