#!/usr/bin/env python3
"""cloudinit_lint.py — offline sanity check for infra/cloud-init.yaml.

THIS IS NOT THE AUTHORITY. cloud-init ships its own JSON-Schema validator
and that is what you should run:

    cloud-init schema --config-file infra/cloud-init.yaml --annotate
    # and, on a booted VM:
    sudo cloud-init schema --system --annotate

cloud-init's own docs are explicit that even a schema-clean file can still
fail at run time ("Debug your user data", docs.cloud-init.io/en/latest/howto/
debug_user_data.html) — schema validation checks the SHAPE of the config,
never whether `docker pull` succeeds on a real network.

Use THIS script when `cloud-init` is not installed on the machine you are on
(a Mac, a CI container). It catches the four mistakes that actually ship:
missing `#cloud-config` header, YAML that does not parse, a module key that
cloud-init will silently IGNORE because it is misspelled, and a runcmd entry
of the wrong type. Everything it reports is a superset-free subset of what
`cloud-init schema` would say — it never contradicts it, it just knows less.

Usage:  python3 infra/tests/cloudinit_lint.py infra/cloud-init.yaml
Exit:   0 clean, 1 any finding (error OR warning), 2 could not read/parse.
        Warnings exit non-zero on purpose: a caller that scores a warning as a
        PASS turns "cloud-init will silently ignore this key" into a green tick.
"""
from __future__ import annotations

import re
import sys

try:
    import yaml
except ImportError:  # pragma: no cover
    print("need PyYAML:  pip install pyyaml", file=sys.stderr)
    sys.exit(2)

# Curated from cloud-init's module list. A key NOT here is not necessarily
# invalid — it is UNRECOGNISED BY THIS SCRIPT, which is why it is a warning
# and not an error. Confirm with `cloud-init schema` before deleting anything.
KNOWN_TOP_LEVEL = {
    "apt", "apt_update", "apt_upgrade", "bootcmd", "byobu_by_default",
    "ca_certs", "chef", "chpasswd", "cloud_config_modules",
    "cloud_final_modules", "cloud_init_modules", "device_aliases",
    "disable_ec2_metadata", "disable_root", "disk_setup", "drivers",
    "fan", "final_message", "fqdn", "groups", "growpart", "grub_dpkg",
    "hostname", "keyboard", "landscape", "locale", "lxd", "manage_etc_hosts",
    "manage_resolv_conf", "mcollective", "mounts", "no_ssh_fingerprints",
    "ntp", "output", "package_reboot_if_required", "package_update",
    "package_upgrade", "packages", "password", "phone_home", "power_state",
    "preserve_hostname", "puppet", "resize_rootfs", "resolv_conf",
    "rh_subscription", "rsyslog", "runcmd", "salt_minion", "snap",
    "ssh", "ssh_authorized_keys", "ssh_deletekeys", "ssh_genkeytypes",
    "ssh_import_id", "ssh_keys", "ssh_pwauth", "swap", "system_info",
    "timezone", "ubuntu_advantage", "ubuntu_pro", "users", "vendor_data",
    "wireguard", "write_files", "yum_repos", "zypper",
}


def lint(path: str) -> int:
    errors: list[str] = []
    warnings: list[str] = []

    try:
        raw = open(path, encoding="utf-8").read()
    except OSError as e:
        print(f"cannot read {path}: {e}", file=sys.stderr)
        return 2

    # cloud-init requires `#cloud-config` as the literal FIRST LINE. Checking
    # a stripped copy would be laxer than the real rule, so check the raw line
    # and report leading blank lines as the error they are.
    first = raw.splitlines()[0] if raw.splitlines() else ""
    if first != "#cloud-config":
        errors.append(
            "the very first line must be exactly '#cloud-config' — without it "
            f"cloud-init treats the file as an opaque script and runs NOTHING (found: {first!r})")

    try:
        doc = yaml.safe_load(raw)
    except yaml.YAMLError as e:
        print(f"{path}: YAML does not parse: {e}", file=sys.stderr)
        return 2

    if not isinstance(doc, dict):
        errors.append(f"top level must be a mapping, got {type(doc).__name__}")
        doc = {}

    for key in doc:
        if key not in KNOWN_TOP_LEVEL:
            warnings.append(
                f"top-level key {key!r} is not one this script knows; cloud-init "
                "IGNORES unknown keys silently — confirm with `cloud-init schema`")

    pkgs = doc.get("packages")
    if pkgs is not None:
        if not isinstance(pkgs, list):
            errors.append("`packages` must be a list")
        else:
            for i, p in enumerate(pkgs):
                if not isinstance(p, (str, list)):
                    errors.append(f"packages[{i}] must be a string (or [name, version]), got {type(p).__name__}")

    for key in ("runcmd", "bootcmd"):
        cmds = doc.get(key)
        if cmds is None:
            continue
        if not isinstance(cmds, list):
            errors.append(f"`{key}` must be a list")
            continue
        for i, c in enumerate(cmds):
            if isinstance(c, str):
                continue
            if isinstance(c, list) and all(isinstance(x, str) for x in c):
                continue
            errors.append(f"{key}[{i}] must be a string or a list of strings, got {type(c).__name__}")

    wf = doc.get("write_files")
    if wf is not None:
        if not isinstance(wf, list):
            errors.append("`write_files` must be a list")
        else:
            for i, f in enumerate(wf):
                if not isinstance(f, dict):
                    errors.append(f"write_files[{i}] must be a mapping")
                    continue
                if "path" not in f:
                    errors.append(f"write_files[{i}] has no `path`")
                if not any(k in f for k in ("content", "encoding", "source", "defer")):
                    warnings.append(f"write_files[{i}] has no `content` — it will create an empty file")

    # Campaign-specific checks: these are OUR invariants, not cloud-init's.
    if doc.get("package_upgrade") not in (False, None):
        warnings.append(
            "`package_upgrade: true` breaks the frozen baseline — a mid-campaign "
            "apply would provision a DIFFERENT environment from the first one")
    if "openjdk-21-jre-headless" not in (pkgs or []):
        errors.append(
            "`packages` lacks openjdk-21-jre-headless — the loadgen runs the "
            "harness jar, which needs Java 21")
    runcmd_text = yaml.safe_dump(doc.get("runcmd", []))
    # D19: the measured registry images are pre-pulled (a first pull could
    # trip the harness's 30 s SSH bound); the unmeasured ones are not.
    for image in ("quay.io/coreos/etcd@sha256:", "cometbft/cometbft@sha256:"):
        if f"docker pull {image}" not in runcmd_text:
            errors.append(f"runcmd does not pre-pull {image}")
    for image in ("apache/kafka", "zookeeper"):
        if f"docker pull {image}" in runcmd_text:
            errors.append(f"runcmd pulls {image}, which D19 does not measure")
    # One registry error on one of 9 VMs would fail that boot, and runcmd does
    # not run again: every pull is a retry loop.
    lines = [c if isinstance(c, str) else " ".join(c) for c in doc.get("runcmd") or []]
    images = re.findall(r"docker pull (\S+)", runcmd_text) + re.findall(r"(quay\.io/prometheus/\S+)", runcmd_text)
    for image in sorted(set(images)):
        if not any(re.match(rf"for i in .*; do docker pull {re.escape(image)} && break; sleep \d+; done", c.strip())
                   for c in lines):
            errors.append(f"runcmd pulls {image} without a retry loop")
    if "jmx_prometheus" in runcmd_text:
        errors.append("runcmd downloads the Kafka JMX agent, which D19 does not need")
    # An unattended upgrade of docker.io restarts the daemon and with it every
    # measured container; package_upgrade: false covers only the first boot.
    for unit in ("apt-daily.timer", "apt-daily-upgrade.timer", "unattended-upgrades.service"):
        # `stop` first: a timer masked while it runs ends as `failed`, and the
        # canary's `systemctl --failed` check would report it on every VM.
        if not any(re.match(rf"systemctl stop [^;]*{re.escape(unit)}[^;]*; systemctl mask [^;]*{re.escape(unit)}", c)
                   for c in lines):
            errors.append(f"runcmd does not stop and mask {unit} (Ubuntu upgrades packages during a run)")
    # cloud-init runs runcmd as one sh script without `set -e`: only the last
    # command's status counts, so a failed pull would still report "done".
    for i, c in enumerate(doc.get("runcmd") or []):
        line = c if isinstance(c, str) else " ".join(c)
        if not re.search(r"exit 1(; \})?$", line.strip()):
            errors.append(f"runcmd[{i}] does not stop on failure (end it with `|| exit 1`): {line[:60]!r}")
    if "docker run" in runcmd_text and "systemctl enable --now docker" not in runcmd_text:
        warnings.append(
            "runcmd calls `docker run` but never ensures the daemon is up — "
            "on a first boot this races the docker.io postinst")
    for e in errors:
        print(f"ERROR   {e}")
    for w in warnings:
        print(f"warning {w}")
    if not errors and not warnings:
        print(f"{path}: clean (shape only — run `cloud-init schema -c {path} --annotate` for the authority)")
    return 1 if (errors or warnings) else 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print(__doc__)
        sys.exit(2)
    sys.exit(lint(sys.argv[1]))
