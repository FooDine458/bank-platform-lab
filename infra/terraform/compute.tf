data "aws_ami" "ubuntu" {
  most_recent = true
  # why: Canonical's official AWS account ID — the only owner trusted for an
  # Ubuntu image; never accept an AMI from an unknown owner.
  owners = ["099720109477"]

  filter {
    name   = "name"
    values = ["ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-amd64-server-*"]
  }

  filter {
    name   = "virtualization-type"
    values = ["hvm"]
  }
  # why: 24.04 LTS — five years of security updates, and the AMI lookup means
  # no hard-coded AMI id that rots when the region publishes a new patch.
}

resource "aws_key_pair" "node" {
  key_name   = "bpl-node"
  public_key = file(pathexpand(var.ssh_public_key_path))
  # why: pathexpand() because Terraform does not expand "~" itself; the key pair
  # is how the first SSH login (and every Ansible run) authenticates — key-only,
  # no passwords anywhere.
}

resource "aws_instance" "node" {
  ami                         = data.aws_ami.ubuntu.id
  instance_type               = var.instance_type
  key_name                    = aws_key_pair.node.key_name
  subnet_id                   = data.aws_subnet.first.id
  vpc_security_group_ids      = [aws_security_group.node.id]
  associate_public_ip_address = true
  # why: a public IP is mandatory — the default VPC has no NAT gateway, and
  # every step (apt, GHCR pull, get.k3s.io) needs outbound internet. It is
  # auto-assigned rather than an Elastic IP to avoid EIP quota/credit usage in
  # Learner Lab; the trade-off is documented in infra/README.md: the IP changes
  # on stop/start, and `terraform output` re-derives it.

  root_block_device {
    volume_size = 20
    volume_type = "gp3"
    # why: the 8 GiB default is too small for container images plus a week of
    # pg_dump backups; 20 GiB gp3 costs only a few cents of lab credit.
    encrypted = true
    # why: encrypting the root volume is free and answers the standard audit
    # question "is data at rest encrypted?" before it is asked.
  }

  tags = {
    Name    = "bpl-node"
    Project = "bank-platform-lab"
  }
}
