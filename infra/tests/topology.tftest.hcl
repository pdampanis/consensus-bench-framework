# tests/topology.tftest.hcl — offline acceptance for infra/main.tf (D21 shape).
#
# Every run block is `command = plan`: Terraform creates nothing, and no
# authorised Hetzner API call is possible with the token below.
#
# The token is 64 zeros because the hcloud provider checks the token LENGTH
# when it is configured (it must be exactly 64 characters); it does not call
# the API during this plan. fixtures/id_test.pub is a throwaway public key
# with no private key anyone holds; it only gives file() something to read.
#
# RUN IT:  cd infra && terraform init && terraform test

variables {
  hcloud_token        = "0000000000000000000000000000000000000000000000000000000000000000"
  ssh_public_key_path = "./tests/fixtures/id_test.pub"
  # Now + 12 h in epoch seconds: no Terraform function returns epoch time.
  # [Y, M, D, h, m, s] -> days since 1970 (this leap rule holds 1901-2099).
  expires_at = [for p in [[for v in split(" ", formatdate("YYYY M D h m s", timeadd(timestamp(), "12h"))) : tonumber(v)]] :
    ((p[0] - 1970) * 365 + floor((p[0] - 1969) / 4) + [0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334][p[1] - 1]
  + (p[1] > 2 && p[0] % 4 == 0 ? 1 : 0) + p[2] - 1) * 86400 + p[3] * 3600 + p[4] * 60 + p[5]][0]
}

# --- D21: 7 x ccx13 consensus nodes + loadgen ccx13 + obs -----------------
run "d21_default_topology" {
  command = plan

  assert {
    condition     = length(hcloud_server.vm) == 9
    error_message = "D21 must plan exactly 9 VMs (7 consensus + loadgen + obs), got ${length(hcloud_server.vm)}"
  }

  assert {
    condition = alltrue([
      for k in ["node1", "node2", "node3", "node4", "node5", "node6", "node7", "loadgen"] :
      hcloud_server.vm[k].server_type == "ccx13"
    ])
    error_message = "The consensus nodes and the loadgen must all be dedicated-vCPU ccx13 (D21)"
  }

  assert {
    condition     = length(local.vms) == length(distinct([for v in local.vms : v.ip]))
    error_message = "Two VMs were assigned the same private IP; the inventory would be ambiguous"
  }

  assert {
    condition = alltrue([
      local.vms["node1"].ip == "10.0.0.11",
      local.vms["node7"].ip == "10.0.0.17",
      local.vms["loadgen"].ip == "10.0.0.20",
      local.vms["obs"].ip == "10.0.0.21",
    ])
    error_message = "Private IP allocation drifted from the 10.0.0.11-17/.20/.21 scheme"
  }

  assert {
    condition     = alltrue([for s in values(hcloud_server.vm) : s.image == "ubuntu-24.04"])
    error_message = "Every VM must boot the same pinned image"
  }

  assert {
    condition     = alltrue([for s in values(hcloud_server.vm) : s.location == var.location])
    error_message = "Every VM must sit in one location; cross-DC RTT would change every latency number"
  }

  # Hetzner caps a spread placement group at 10 servers.
  assert {
    condition     = length(hcloud_server.vm) <= 10
    error_message = "A spread placement group holds at most 10 servers"
  }
}

# --- Labels: the dead-man switch (D25) selects servers by them ------------
run "every_server_has_the_campaign_labels" {
  command = plan

  assert {
    condition     = alltrue([for s in values(hcloud_server.vm) : s.labels["campaign"] == "thesis"])
    error_message = "Every server needs the label campaign=thesis"
  }

  assert {
    condition = alltrue(concat(
      [for k, s in hcloud_server.vm : s.labels["role"] == "node" if startswith(k, "node")],
      [hcloud_server.vm["loadgen"].labels["role"] == "loadgen", hcloud_server.vm["obs"].labels["role"] == "obs"],
    ))
    error_message = "role must be node, loadgen or obs"
  }

  assert {
    condition     = alltrue([for s in values(hcloud_server.vm) : s.labels["expires"] == tostring(var.expires_at)])
    error_message = "expires must be the expires_at epoch seconds"
  }

  # Hetzner label values: at most 63 characters; empty, or alphanumeric at
  # both ends with [A-Za-z0-9._-] between.
  assert {
    condition = alltrue(flatten([
      for s in values(hcloud_server.vm) : [
        for v in values(s.labels) : can(regex("^([A-Za-z0-9]([A-Za-z0-9._-]{0,61}[A-Za-z0-9])?)?$", v))
      ]
    ]))
    error_message = "A label value breaks the Hetzner label syntax"
  }
}

# --- expires_at: whole epoch seconds, in the future, at most 72 h ahead ---
run "rejects_milliseconds" {
  command = plan
  variables {
    expires_at = var.expires_at * 1000
  }
  expect_failures = [var.expires_at]
}

run "rejects_a_past_deadline" {
  command = plan
  variables {
    expires_at = 1700000000
  }
  expect_failures = [var.expires_at]
}

run "rejects_a_fraction" {
  command = plan
  variables {
    expires_at = var.expires_at + 0.5
  }
  expect_failures = [var.expires_at]
}

# A typo such as '+12 days' for '+12 hours' must not keep 9 VMs billing (D25).
run "rejects_a_deadline_beyond_72h" {
  command = plan
  variables {
    expires_at = var.expires_at + 61 * 3600 # now + 73 h
  }
  expect_failures = [var.expires_at]
}

run "rejects_a_far_future_deadline" {
  command = plan
  variables {
    expires_at = 9000000000 # the year 2255
  }
  expect_failures = [var.expires_at]
}

run "accepts_a_deadline_just_under_72h" {
  command = plan
  variables {
    expires_at = var.expires_at + 59 * 3600 # now + 71 h
  }
  assert {
    condition     = hcloud_server.vm["node1"].labels["expires"] == tostring(var.expires_at)
    error_message = "A deadline 71 h ahead must plan"
  }
}

# --- The cost estimate is part of the contract ----------------------------
# 8 x ccx13 0.0689 + cx33 0.0136 + 9 primary IPv4 x 0.000685 = 0.570965
run "cost_estimate_is_stated_and_nonzero" {
  command = plan

  assert {
    condition     = can(regex("€0\\.571/hour", output.hourly_cost_estimate_eur))
    error_message = "D21 hourly estimate changed: ${output.hourly_cost_estimate_eur}"
  }
}

# An unpriced server type must ABORT the plan, never quietly cost €0.
run "unpriced_node_type_aborts_the_plan" {
  command = plan
  variables {
    consensus_node_type = "ccx63"
  }
  expect_failures = [output.hourly_cost_estimate_eur]
}

# --- Guardrails: the validation blocks reject bad input -------------------
run "rejects_too_many_nodes" {
  command = plan
  variables {
    consensus_node_count = 8
  }
  expect_failures = [var.consensus_node_count]
}

run "rejects_zero_nodes" {
  command = plan
  variables {
    consensus_node_count = 0
  }
  expect_failures = [var.consensus_node_count]
}
