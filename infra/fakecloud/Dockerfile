# A fake-cloud "VM": Ubuntu 24.04 (the Hetzner image in main.tf) with sshd,
# sudo, its own Docker daemon, and the packages and write_files of
# infra/cloud-init.yaml (Java 21 among them). Build context: infra/.
FROM ubuntu:24.04
ENV DEBIAN_FRONTEND=noninteractive
COPY cloud-init.yaml /fc/cloud-init.yaml
COPY fakecloud/fc-vm-init /usr/local/sbin/fc-vm-init
# python3-yaml reads cloud-init.yaml (a cloud image ships both with cloud-init).
# write_files first, then packages: cloud-init's order on a real boot.
# pkgs=: a failed or empty package list fails the build (an inline $(...)
# would hand apt an empty list, and apt installs nothing and succeeds).
RUN apt-get update \
 && apt-get install -y python3-yaml openssh-server sudo iproute2 iptables procps \
 && fc-vm-init write-files \
 && pkgs=$(fc-vm-init packages) && [ -n "$pkgs" ] && apt-get install -y $pkgs \
 && rm -rf /var/lib/apt/lists/*
ENTRYPOINT ["/usr/local/sbin/fc-vm-init"]
