output "public_ip" {
  description = "Public IPv4 of the k3s node. Feeds the Ansible inventory (see infra/README.md step 3)."
  value       = aws_instance.node.public_ip
}

output "ssh_command" {
  description = "Login as the initial AMI user before the playbook creates the admin user."
  value       = "ssh -i ~/.ssh/bpl-infra ubuntu@${aws_instance.node.public_ip}"
}

output "app_url" {
  description = "HTTPS URL behind the self-signed certificate (add payments.staging.local to /etc/hosts or use curl --resolve)."
  value       = "https://${aws_instance.node.public_ip}"
}
