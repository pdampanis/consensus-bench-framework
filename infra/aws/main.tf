# infra/aws/main.tf — the entire thesis cluster on AWS (D54; ../main.tf is the
# Hetzner one, not used any more).
#
#   terraform apply   -> everything exists, identically, every time
#   terraform destroy -> everything gone, billing stops
#
# One cloud shape (D21): 7 consensus nodes + loadgen + obs, one zone, the same
# private IPs and the same deploy/inventory.env as before, so the goldens and
# the scripts do not change. Every server has the tags campaign=thesis,
# role=<node|loadgen|obs> and expires=<expires_at>; the dead-man switch (D25)
# works by them.
#
# Prereqs on the laptop: terraform >= 1.7, `aws login --profile thesis` (AWS
# CLI >= 2.32), export AWS_PROFILE=thesis, and the key ~/.ssh/aws_thesis.
# Local acceptance, no login, no billing: terraform init && terraform validate
#   && terraform test
# Apply (the author only, after G2):
#   terraform apply -var expires_at=$(date -d '+12 hours' +%s)

terraform {
  required_version = ">= 1.7" # tests/ use mock_provider
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.23" # reads an `aws login` profile by itself
    }
    local = {
      source  = "hashicorp/local"
      version = "~> 2.5"
    }
  }
}

variable "location" {
  type    = string
  default = "eu-north-1c" # one availability zone
}

# Pinned by id, not by "most recent": every apply boots the same image.
variable "ami_id" {
  type    = string
  default = "ami-032e9b26bf92f71cf" # Canonical, Ubuntu 24.04 amd64, 20261218, eu-north-1
  validation {
    condition     = can(regex("^ami-[0-9a-f]{8,17}$", var.ami_id))
    error_message = "ami_id must be an AMI id (Canonical's list: cloud-images.ubuntu.com/locator/ec2)."
  }
}

variable "ssh_public_key_path" {
  type    = string
  default = "~/.ssh/aws_thesis.pub"
}

variable "consensus_node_count" {
  type    = number
  default = 7 # D21: one shape for every cell
  validation {
    condition     = var.consensus_node_count >= 1 && var.consensus_node_count <= 7
    error_message = "consensus_node_count must be 1..7 (D8 ceiling; IPs 10.0.0.11-17; an AWS spread group holds 7)."
  }
}

# Dead-man deadline (D25): whole epoch seconds, in the future at plan time and
# at most 72 h ahead, so a typo ('+12 days') cannot keep the VMs billing.
variable "expires_at" {
  type = number
  validation {
    condition = (floor(var.expires_at) == var.expires_at && var.expires_at < 10000000000
      ? (timecmp(timeadd("1970-01-01T00:00:00Z", "${var.expires_at}s"), plantimestamp()) > 0
      && timecmp(timeadd("1970-01-01T00:00:00Z", "${var.expires_at}s"), timeadd(plantimestamp(), "72h")) <= 0)
    : false)
    error_message = "expires_at must be whole epoch SECONDS, in the future and at most 72 h ahead, e.g. $(date -d '+12 hours' +%s)."
  }
}

variable "consensus_node_type" {
  type    = string
  default = "m8id.large" # 1 core, 2 threads, fixed performance, local NVMe; D54: every node
}

variable "loadgen_type" {
  type    = string
  default = "m8id.2xlarge" # D11: not on burstable CPUs; D60: 8 vCPUs, so the instrument is not the limit
}

variable "obs_type" {
  type    = string
  default = "t3.medium" # burstable is fine: Prometheus/Grafana are not measured
}

provider "aws" {
  region = "eu-north-1" # fixed: scripts/zero_aws.sh looks only there
}

locals {
  consensus_nodes = {
    for i in range(var.consensus_node_count) :
    "node${i + 1}" => { type = var.consensus_node_type, ip = "10.0.0.${11 + i}", role = "node" }
  }
  support = {
    loadgen = { type = var.loadgen_type, ip = "10.0.0.20", role = "loadgen" }
    obs     = { type = var.obs_type, ip = "10.0.0.21", role = "obs" }
  }
  vms = merge(local.consensus_nodes, local.support)
  # A VM without an entry has no placement group (see aws_placement_group.spread).
  spread_group = { node1 = "nodes", node2 = "nodes", node3 = "nodes", node4 = "nodes", loadgen = "support", obs = "support" }

  root_gb = 40

  # USD without VAT, eu-north-1, on-demand Linux (AWS price list, 2026-12-24).
  hourly_usd = {
    "m8id.large"   = 0.1386
    "m8id.2xlarge" = 0.5544 # the loadgen (D60); price of 2026-12-26
    "m5d.large"    = 0.1200 # second choice with a local NVMe disk
    "t3.medium"    = 0.0432
  }
  ipv4_hourly_usd  = 0.005
  gp3_gb_month_usd = 0.0836

  # ../cloud-init.yaml stays the one list of packages, images and Docker
  # settings; AWS adds the root login, the clock source, the dead-man switch
  # and, on the nodes, the local disk. bootcmd runs before cloud-init writes
  # root's key, so the key lands on the mounted /root.
  base = yamldecode(file("${path.module}/../cloud-init.yaml"))
  aws_files = [
    {
      path        = "/etc/chrony/sources.d/amazon-time-sync.sources"
      permissions = "0644"
      content     = "server 169.254.169.123 prefer iburst minpoll 4 maxpoll 4\n"
    },
    {
      path        = "/usr/local/sbin/thesis-deadman"
      permissions = "0755"
      content     = file("${path.module}/deadman.sh")
    },
    {
      path        = "/etc/systemd/system/thesis-deadman.service"
      permissions = "0644"
      content     = file("${path.module}/../deadman/thesis-deadman.service")
    },
    {
      path        = "/etc/systemd/system/thesis-deadman.timer"
      permissions = "0644"
      content     = file("${path.module}/../deadman/thesis-deadman.timer")
    },
  ]
  user_data = {
    for role in ["node", "loadgen", "obs"] : role => join("\n", ["#cloud-config", yamlencode(merge(
      local.base,
      {
        disable_root = false # Ubuntu's EC2 images refuse root by default
        write_files  = concat(local.base.write_files, local.aws_files)
        # First, so that a failed package or pull cannot leave a VM without it.
        runcmd = concat([
          "systemctl daemon-reload && systemctl enable --now thesis-deadman.timer || exit 1",
          # If the image already ran chrony, it has not read the file above.
          "systemctl restart chrony || exit 1",
          # The apt timers are masked in the base file; snapd refreshes too.
          "if command -v snap >/dev/null; then snap refresh --hold || exit 1; fi",
        ], local.base.runcmd)
      },
      role == "node" ? { bootcmd = [file("${path.module}/nvme-mount.sh")] } : {},
    ))])
  }
}

resource "aws_key_pair" "thesis" {
  key_name   = "thesis-key"
  public_key = file(pathexpand(var.ssh_public_key_path))
}

resource "aws_vpc" "thesis" {
  cidr_block = "10.0.0.0/16"
  tags       = { Name = "thesis-net" }
}

resource "aws_subnet" "thesis" {
  vpc_id            = aws_vpc.thesis.id
  cidr_block        = "10.0.0.0/24"
  availability_zone = var.location
  tags              = { Name = "thesis-subnet" }
}

resource "aws_internet_gateway" "thesis" {
  vpc_id = aws_vpc.thesis.id
}

resource "aws_route_table" "thesis" {
  vpc_id = aws_vpc.thesis.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.thesis.id
  }
}

resource "aws_route_table_association" "thesis" {
  subnet_id      = aws_subnet.thesis.id
  route_table_id = aws_route_table.thesis.id
}

# Spread placement: each VM of a group on its own rack. On 26 Dec 2026 AWS had at
# most 4 racks with m8id.large in a zone of eu-north-1 (1a and 1b: 3), so the
# group holds nodes 1 to 4, all nodes of the n = 3 and n = 4 cells; nodes 5 to 7
# have no group and can share a rack or a host (D58). The loadgen and obs have a
# second group; AWS promises nothing between the two groups.
resource "aws_placement_group" "spread" {
  for_each = toset(["nodes", "support"])
  name     = "thesis-spread-${each.key}"
  strategy = "spread"
}

# From outside: SSH and ping only. Unlike Hetzner's firewall, a security group
# also filters the private network, so the VMs need the `self` rule.
resource "aws_security_group" "thesis" {
  name        = "thesis-ssh-only"
  description = "SSH and ping from outside, everything between the thesis VMs"
  vpc_id      = aws_vpc.thesis.id
  ingress {
    description = "SSH"
    protocol    = "tcp"
    from_port   = 22
    to_port     = 22
    cidr_blocks = ["0.0.0.0/0"]
  }
  ingress {
    description = "ping"
    protocol    = "icmp"
    from_port   = -1
    to_port     = -1
    cidr_blocks = ["0.0.0.0/0"]
  }
  ingress {
    description = "between the thesis VMs"
    protocol    = "-1"
    from_port   = 0
    to_port     = 0
    self        = true
    cidr_blocks = []
  }
  egress {
    protocol    = "-1"
    from_port   = 0
    to_port     = 0
    cidr_blocks = ["0.0.0.0/0"]
  }
}

resource "aws_instance" "vm" {
  for_each                             = local.vms
  ami                                  = var.ami_id
  instance_type                        = each.value.type
  subnet_id                            = aws_subnet.thesis.id
  private_ip                           = each.value.ip
  associate_public_ip_address          = true
  vpc_security_group_ids               = [aws_security_group.thesis.id]
  key_name                             = aws_key_pair.thesis.key_name
  placement_group                      = try(aws_placement_group.spread[local.spread_group[each.key]].name, null)
  instance_initiated_shutdown_behavior = "terminate" # poweroff on the VM deletes it (D25)
  user_data                            = local.user_data[each.value.role]

  metadata_options {
    http_tokens            = "required"
    instance_metadata_tags = "enabled" # deadman.sh reads the VM's own tags
  }

  root_block_device {
    volume_type           = "gp3"
    volume_size           = local.root_gb
    delete_on_termination = true
  }

  tags = {
    Name     = "thesis-${each.key}"
    campaign = "thesis"
    role     = each.value.role
    expires  = tostring(var.expires_at)
  }

  # Without this, a second apply (a new expires_at) after any edit of the
  # cloud-init, the key or the image would replace or stop the VMs, with the
  # uncollected results on them. To roll out such a change: destroy and apply.
  lifecycle {
    ignore_changes = [user_data, key_name, ami]
  }

  depends_on = [aws_route_table_association.thesis]
}

# ---------------------------------------------------------------------------
# The dead-man switch (D25). Layer 1 is deadman.sh on every VM. Layer 2, for a
# VM that hangs: AWS terminates each VM 15 min after its own deadline. No VM
# holds a credential.
# ---------------------------------------------------------------------------
resource "aws_iam_role" "deadman" {
  name = "thesis-deadman"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "scheduler.amazonaws.com" }
    }]
  })
}

resource "aws_iam_role_policy" "deadman" {
  name = "terminate-thesis"
  role = aws_iam_role.deadman.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "ec2:TerminateInstances"
      Resource  = "arn:aws:ec2:*:*:instance/*"
      Condition = { StringEquals = { "aws:ResourceTag/campaign" = "thesis" } }
    }]
  })
}

resource "aws_scheduler_schedule" "deadman" {
  for_each = local.vms
  name     = "thesis-deadman-${each.key}"
  # UTC. Nodes at expires, loadgen and obs one day later: they hold the only
  # uncollected results and the TSDB.
  schedule_expression = format("at(%s)", formatdate("YYYY-MM-DD'T'hh:mm:ss",
  timeadd("1970-01-01T00:00:00Z", "${var.expires_at + (each.value.role == "node" ? 0 : 86400) + 900}s")))
  schedule_expression_timezone = "UTC"
  flexible_time_window {
    mode = "OFF"
  }
  target {
    arn      = "arn:aws:scheduler:::aws-sdk:ec2:terminateInstances"
    role_arn = aws_iam_role.deadman.arn
    input    = jsonencode({ InstanceIds = [aws_instance.vm[each.key].id] })
  }
  depends_on = [aws_iam_role_policy.deadman]
}

# The inventory is an OUTPUT of the infrastructure, written on every apply.
# Public IPs for laptop->VM admin; private IPs for everything inter-node.
resource "local_file" "inventory" {
  filename        = "${path.module}/../../deploy/inventory.env"
  file_permission = "0644"
  content         = <<-EOT
    # GENERATED by terraform apply — do not edit by hand.
    # Public IPs: laptop -> VM (SSH admin). Private IPs: inter-node only.
    ${join("\n", [for k, v in aws_instance.vm : "PUBLIC_${upper(k)}=${v.public_ip}"])}

    ${join("\n", [for k, v in local.vms : "PRIVATE_${upper(k)}=${v.ip}"])}

    CONSENSUS_NODE_COUNT=${var.consensus_node_count}
    CONSENSUS_NODE_TYPE=${var.consensus_node_type}
    SSH_KEY=${replace(trimsuffix(var.ssh_public_key_path, ".pub"), pathexpand("~"), "~")}
    LOCATION=${var.location}
    ENVIRONMENT=aws
  EOT
}

output "ssh_loadgen" {
  value = "ssh -F /dev/null -o UserKnownHostsFile=${abspath("${path.module}/../../deploy/inventory.known_hosts")} -o IdentitiesOnly=yes -o IdentityAgent=none -i ${trimsuffix(var.ssh_public_key_path, ".pub")} root@${aws_instance.vm["loadgen"].public_ip}"
}

output "hourly_cost_estimate_usd" {
  # Fail closed: an unpriced type must never silently cost 0 in the estimate.
  precondition {
    condition     = length(setsubtract(toset([for v in local.vms : v.type]), toset(keys(local.hourly_usd)))) == 0
    error_message = "unpriced instance type: add it to local.hourly_usd with its price from the AWS price list before planning."
  }
  value = format("$%.3f/hour while up, without VAT (%d VMs, %d public IPv4, %d GB gp3; prices of 2026-12-24); $0 after destroy",
    sum([for v in local.vms : local.hourly_usd[v.type]]) + length(local.vms) * (local.ipv4_hourly_usd + local.root_gb * local.gp3_gb_month_usd / 730),
  length(local.vms), length(local.vms), length(local.vms) * local.root_gb)
}
