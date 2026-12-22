# tests/inventory_mocked.tftest.hcl — the apply path, offline (Terraform 1.7+,
# hence required_version in main.tf).
#
# `command = plan` cannot see "(known after apply)" values, and the inventory
# is built from them (every ipv4_address). `mock_provider` lets a run block
# apply against generated values instead of a real API. Both providers are
# mocked: hcloud makes no API call, and local writes no deploy/inventory.env.
# This proves the wiring (the right keys, for the right hosts); it does not
# prove that Hetzner accepts the request.

# The mock generates random string ids; four arguments need numeric ids
# (network_id, firewall_ids, placement_group_id, ssh_keys), so pin them.
mock_provider "local" {}

mock_provider "hcloud" {
  override_resource {
    target = hcloud_network.thesis
    values = { id = "1" }
  }
  override_resource {
    target = hcloud_firewall.ssh_only
    values = { id = "2" }
  }
  override_resource {
    target = hcloud_placement_group.spread
    values = { id = "3" }
  }
  override_resource {
    target = hcloud_ssh_key.thesis
    values = { id = "4" }
  }
}

variables {
  hcloud_token        = "0000000000000000000000000000000000000000000000000000000000000000"
  ssh_public_key_path = "./tests/fixtures/id_test.pub"
  # Now + 12 h in epoch seconds (the same expression as topology.tftest.hcl).
  expires_at = [for p in [[for v in split(" ", formatdate("YYYY M D h m s", timeadd(timestamp(), "12h"))) : tonumber(v)]] :
    ((p[0] - 1970) * 365 + floor((p[0] - 1969) / 4) + [0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334][p[1] - 1]
  + (p[1] > 2 && p[0] % 4 == 0 ? 1 : 0) + p[2] - 1) * 86400 + p[3] * 3600 + p[4] * 60 + p[5]][0]
}

run "inventory_has_a_line_per_vm" {
  command = apply

  assert {
    condition     = length(hcloud_server.vm) == 9
    error_message = "apply must produce 9 servers"
  }

  assert {
    condition = alltrue([
      for k in ["NODE1", "NODE2", "NODE3", "NODE4", "NODE5", "NODE6", "NODE7", "LOADGEN", "OBS"] :
      can(regex("(?m)^PUBLIC_${k}=\\S+$", local_file.inventory.content))
    ])
    error_message = "the inventory must carry a PUBLIC_ line for every VM"
  }

  # Inventory.java requires PRIVATE_NODE1..N, PRIVATE_LOADGEN,
  # CONSENSUS_NODE_COUNT and SSH_KEY.
  assert {
    condition = alltrue([
      can(regex("(?m)^PRIVATE_NODE1=10\\.0\\.0\\.11$", local_file.inventory.content)),
      can(regex("(?m)^PRIVATE_NODE7=10\\.0\\.0\\.17$", local_file.inventory.content)),
      can(regex("(?m)^PRIVATE_LOADGEN=10\\.0\\.0\\.20$", local_file.inventory.content)),
      can(regex("(?m)^PRIVATE_OBS=10\\.0\\.0\\.21$", local_file.inventory.content)),
    ])
    error_message = "private IPs must follow the static scheme"
  }

  assert {
    condition     = can(regex("(?m)^CONSENSUS_NODE_COUNT=7$", local_file.inventory.content))
    error_message = "the inventory must state the node count the harness will trust"
  }

  assert {
    condition = (can(regex("(?m)^SSH_KEY=\\S+$", local_file.inventory.content))
    && !can(regex("(?m)^SSH_KEY=\\S*\\.pub$", local_file.inventory.content)))
    error_message = "SSH_KEY must be the PRIVATE key path (the .pub suffix stripped)"
  }

  # Plan task 1.6: only environment=hetzner runs are thesis data.
  assert {
    condition     = can(regex("(?m)^ENVIRONMENT=hetzner$", local_file.inventory.content))
    error_message = "the inventory must say ENVIRONMENT=hetzner"
  }
}

# bash expands `-var ssh_public_key_path=~/.ssh/x.pub`, but bootstrap_loadgen.sh
# needs ~/ (the loadgen's home is not the laptop's). The checkout may lie
# outside the home directory: then the path stays as it is.
run "an_expanded_key_path_gets_its_tilde_back" {
  command = apply

  variables {
    ssh_public_key_path = abspath("./tests/fixtures/id_test.pub")
  }

  assert {
    condition = strcontains(local_file.inventory.content, format("\nSSH_KEY=%s\n",
      startswith(abspath("."), "${pathexpand("~")}/")
      ? "~${trimprefix(abspath("./tests/fixtures/id_test"), pathexpand("~"))}"
    : abspath("./tests/fixtures/id_test")))
    error_message = "SSH_KEY must start with ~/ when the key lies under the home directory"
  }
}
