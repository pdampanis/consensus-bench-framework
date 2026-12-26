# tests/main.tftest.hcl — offline acceptance for infra/aws/main.tf (D54).
#
# Both providers are mocked: no AWS call, no credentials, no
# deploy/inventory.env on disk, also in the `command = apply` runs. This
# proves the wiring and the numbers; it does not prove that AWS accepts them.
#
# RUN IT:  cd infra/aws && terraform init && terraform test

mock_provider "local" {}

mock_provider "aws" {
  mock_resource "aws_instance" {
    defaults = { id = "i-0123456789abcdef0", public_ip = "198.51.100.7" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::000000000000:role/thesis-deadman" }
  }
}

variables {
  ssh_public_key_path = "../tests/fixtures/id_test.pub"
  # Now + 12 h in epoch seconds (the same expression as ../tests).
  expires_at = [for p in [[for v in split(" ", formatdate("YYYY M D h m s", timeadd(timestamp(), "12h"))) : tonumber(v)]] :
    ((p[0] - 1970) * 365 + floor((p[0] - 1969) / 4) + [0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334][p[1] - 1]
  + (p[1] > 2 && p[0] % 4 == 0 ? 1 : 0) + p[2] - 1) * 86400 + p[3] * 3600 + p[4] * 60 + p[5]][0]
}

run "nine_servers_of_the_right_types" {
  command = plan

  assert {
    condition     = length(aws_instance.vm) == 9
    error_message = "7 nodes + loadgen + obs"
  }
  assert {
    condition = alltrue([
      for k in ["node1", "node2", "node3", "node4", "node5", "node6", "node7"] :
      aws_instance.vm[k].instance_type == "m8id.large"
    ]) && aws_instance.vm["obs"].instance_type == "t3.medium"
    error_message = "the nodes are m8id.large (D54), obs is t3.medium"
  }
  # Pilot, 26 Dec: with 2 vCPUs the loadgen, not the system, stopped the etcd,
  # Paxos and EPaxos ladders (D60).
  assert {
    condition     = aws_instance.vm["loadgen"].instance_type == "m8id.2xlarge"
    error_message = "the loadgen is m8id.2xlarge: fixed performance (D11), 8 vCPUs (D60)"
  }
  assert {
    condition = alltrue([
      aws_instance.vm["node1"].private_ip == "10.0.0.11",
      aws_instance.vm["node7"].private_ip == "10.0.0.17",
      aws_instance.vm["loadgen"].private_ip == "10.0.0.20",
      aws_instance.vm["obs"].private_ip == "10.0.0.21",
    ]) && length(distinct([for v in aws_instance.vm : v.private_ip])) == 9
    error_message = "the private IPs are the ones of the goldens"
  }
  assert {
    condition     = length(distinct([for v in aws_instance.vm : v.ami])) == 1 && aws_subnet.thesis.availability_zone == var.location
    error_message = "one pinned image, one zone"
  }
  # 26 Dec: AWS had at most 4 racks with m8id.large in a zone, so nodes 1 to 4 (all of
  # the n = 3 and n = 4 cells) are spread; nodes 5 to 7 have no group (D58).
  assert {
    condition = (alltrue([for k in ["node1", "node2", "node3", "node4"] : aws_instance.vm[k].placement_group == "thesis-spread-nodes"])
      && alltrue([for k in ["loadgen", "obs"] : aws_instance.vm[k].placement_group == "thesis-spread-support"])
      && join(",", sort(keys(local.spread_group))) == "loadgen,node1,node2,node3,node4,obs"
    && alltrue([for g in aws_placement_group.spread : g.strategy == "spread"]))
    error_message = "nodes 1 to 4 in one spread group, loadgen and obs in the other, nodes 5 to 7 in none"
  }
}

run "only_ssh_and_ping_from_outside" {
  command = plan

  assert {
    condition     = toset([for r in aws_security_group.thesis.ingress : "${r.protocol}/${r.from_port}" if contains(r.cidr_blocks, "0.0.0.0/0")]) == toset(["tcp/22", "icmp/-1"])
    error_message = "from outside: TCP 22 and ping, nothing else"
  }
  # AWS filters private traffic too: without this rule no node reaches another.
  assert {
    condition     = length([for r in aws_security_group.thesis.ingress : r if r.self && r.protocol == "-1"]) == 1
    error_message = "the thesis servers must reach each other on every port"
  }
}

run "the_dead_man_switch" {
  command = apply

  assert {
    condition = alltrue([for k, v in aws_instance.vm :
      v.tags["campaign"] == "thesis" && v.tags["expires"] == tostring(var.expires_at)
    && v.tags["role"] == (startswith(k, "node") ? "node" : k)])
    error_message = "the switch reads campaign, role and expires from the tags"
  }
  # Layer 1: poweroff on the VM must end the bill, disk included.
  assert {
    condition = alltrue([for v in aws_instance.vm :
      v.instance_initiated_shutdown_behavior == "terminate" && v.root_block_device[0].delete_on_termination
    && v.metadata_options[0].instance_metadata_tags == "enabled"])
    error_message = "poweroff must terminate, delete the disk, and the VM must read its own tags"
  }
  assert {
    condition = alltrue([for r in ["node", "loadgen", "obs"] :
      strcontains(local.user_data[r], "/usr/local/sbin/thesis-deadman")
    && strcontains(yamldecode(local.user_data[r]).runcmd[0], "thesis-deadman.timer")])
    error_message = "every VM installs the switch, first thing in runcmd"
  }
  # Layer 2: one schedule per VM, 15 min after its own deadline.
  assert {
    condition = (length(aws_scheduler_schedule.deadman) == 9
      && strcontains(aws_scheduler_schedule.deadman["node1"].target[0].input, "i-0123456789abcdef0")
      && aws_scheduler_schedule.deadman["node1"].schedule_expression == format("at(%s)", formatdate("YYYY-MM-DD'T'hh:mm:ss", timeadd("1970-01-01T00:00:00Z", "${var.expires_at + 900}s")))
    && alltrue([for v in ["loadgen", "obs"] : aws_scheduler_schedule.deadman[v].schedule_expression == format("at(%s)", formatdate("YYYY-MM-DD'T'hh:mm:ss", timeadd("1970-01-01T00:00:00Z", "${var.expires_at + 87300}s")))]))
    error_message = "nodes at expires + 15 min, loadgen and obs 24 h later"
  }
  # `at()` has no zone of its own; a stopped server would still bill its disk.
  assert {
    condition = alltrue([for s in aws_scheduler_schedule.deadman :
    s.schedule_expression_timezone == "UTC" && s.target[0].arn == "arn:aws:scheduler:::aws-sdk:ec2:terminateInstances"])
    error_message = "the schedules must terminate (not stop), at a UTC time"
  }
  assert {
    condition = (jsondecode(aws_iam_role_policy.deadman.policy).Statement[0].Action == "ec2:TerminateInstances"
    && strcontains(aws_iam_role_policy.deadman.policy, "aws:ResourceTag/campaign") && !strcontains(aws_iam_role_policy.deadman.policy, "\"*\""))
    error_message = "the role may only terminate servers tagged campaign=thesis"
  }
}

run "first_boot" {
  command = plan

  # Ubuntu's EC2 images refuse root over SSH; every script logs in as root.
  assert {
    condition     = alltrue([for u in local.user_data : startswith(u, "#cloud-config\n") && yamldecode(u).disable_root == false])
    error_message = "cloud-config with disable_root: false"
  }
  # One list of packages, images and Docker settings for both clouds.
  assert {
    condition = alltrue([for u in local.user_data :
      yamldecode(u).packages == yamldecode(file("../cloud-init.yaml")).packages
      && slice(yamldecode(u).runcmd, 3, length(yamldecode(u).runcmd)) == yamldecode(file("../cloud-init.yaml")).runcmd
    && contains(yamldecode(u).write_files[*].path, "/etc/docker/daemon.json")])
    error_message = "infra/cloud-init.yaml stays the one source"
  }
  # A chrony that the image started before the file was written does not read
  # it; snapd refreshes by itself, in the middle of a run.
  assert {
    condition = alltrue([for u in local.user_data :
    startswith(yamldecode(u).runcmd[1], "systemctl restart chrony") && strcontains(yamldecode(u).runcmd[2], "snap refresh --hold")])
    error_message = "chrony must load the Amazon time source, and snap must not update during a run"
  }
  # The measured disk is the local one. Docker 29 keeps the container layers,
  # so etcd's log too, in /var/lib/containerd, not in /var/lib/docker; loadgen and obs keep their data on the
  # network disk, which survives a stop.
  assert {
    condition = (strcontains(yamldecode(local.user_data["node"]).bootcmd[0], "for d in /var/lib/docker /var/lib/containerd /root /var/tmp; do")
    && !can(yamldecode(local.user_data["loadgen"]).bootcmd) && !can(yamldecode(local.user_data["obs"]).bootcmd))
    error_message = "only the nodes use the local NVMe disk"
  }
  assert {
    condition     = alltrue([for u in local.user_data : length(u) < 16384])
    error_message = "EC2 takes at most 16 KB of user data"
  }
}

run "the_inventory" {
  command = apply

  # Inventory.java requires PRIVATE_NODE1..N, PRIVATE_LOADGEN,
  # CONSENSUS_NODE_COUNT, SSH_KEY and ENVIRONMENT.
  assert {
    condition = alltrue(concat(
      [for k in ["NODE1", "NODE2", "NODE3", "NODE4", "NODE5", "NODE6", "NODE7", "LOADGEN", "OBS"] :
      can(regex("(?m)^PUBLIC_${k}=198\\.51\\.100\\.7$", local_file.inventory.content))],
      [for l in ["PRIVATE_NODE1=10.0.0.11", "PRIVATE_NODE7=10.0.0.17", "PRIVATE_LOADGEN=10.0.0.20", "PRIVATE_OBS=10.0.0.21",
        "CONSENSUS_NODE_COUNT=7", "CONSENSUS_NODE_TYPE=m8id.large", "LOCATION=eu-north-1c", "ENVIRONMENT=aws",
    "SSH_KEY=../tests/fixtures/id_test"] : contains(split("\n", local_file.inventory.content), l)]))
    error_message = "a line is missing or wrong:\n${local_file.inventory.content}"
  }
  assert {
    condition     = endswith(local_file.inventory.filename, "/../../deploy/inventory.env")
    error_message = "the scripts read deploy/inventory.env at the repo root"
  }
}

# bash expands `-var ssh_public_key_path=~/.ssh/x.pub`, but bootstrap_loadgen.sh
# needs ~/ (the loadgen's home is not the laptop's).
run "an_expanded_key_path_gets_its_tilde_back" {
  command = apply
  variables {
    ssh_public_key_path = abspath("../tests/fixtures/id_test.pub")
  }
  assert {
    condition = contains(split("\n", local_file.inventory.content), format("SSH_KEY=%s",
      startswith(abspath("."), "${pathexpand("~")}/")
      ? "~${trimprefix(abspath("../tests/fixtures/id_test"), pathexpand("~"))}"
    : abspath("../tests/fixtures/id_test")))
    error_message = "SSH_KEY must start with ~/ when the key lies under the home directory"
  }
}

# 7 x 0.1386 + 0.5544 + 0.0432 + 9 x 0.005 + 9 x 40 GB x 0.0836/730 = 1.654
run "the_price_is_stated" {
  command = plan
  assert {
    condition     = can(regex("^\\$1\\.654/hour", output.hourly_cost_estimate_usd))
    error_message = "hourly estimate changed: ${output.hourly_cost_estimate_usd}"
  }
}

run "unpriced_type_aborts_the_plan" {
  command = plan
  variables {
    consensus_node_type = "m8id.48xlarge"
  }
  expect_failures = [output.hourly_cost_estimate_usd]
}

run "rejects_eight_nodes" {
  command = plan
  variables {
    consensus_node_count = 8
  }
  expect_failures = [var.consensus_node_count]
}

run "rejects_a_past_deadline" {
  command = plan
  variables {
    expires_at = 1700000000
  }
  expect_failures = [var.expires_at]
}

run "rejects_milliseconds" {
  command = plan
  variables {
    expires_at = var.expires_at * 1000
  }
  expect_failures = [var.expires_at]
}

run "rejects_a_deadline_beyond_72h" {
  command = plan
  variables {
    expires_at = var.expires_at + 61 * 3600 # now + 73 h
  }
  expect_failures = [var.expires_at]
}

run "rejects_a_floating_image" {
  command = plan
  variables {
    ami_id = "ubuntu-24.04"
  }
  expect_failures = [var.ami_id]
}
