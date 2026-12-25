# bootcmd of the nodes, on every boot, before Docker is installed: the measured
# systems write to the local NVMe disk, not to the network disk. etcd's data is
# in /var/lib/docker, CometBFT's in /root/thesis-tm (the harness deletes that
# folder, so it cannot be a mount itself), the fsync probe writes to /var/tmp.
set -e
udevadm settle || true
dev=$(ls /dev/disk/by-id/nvme-Amazon_EC2_NVMe_Instance_Storage_* 2>/dev/null | head -n 1)
[ -n "$dev" ] || { echo "FATAL: this VM has no local NVMe disk" >&2; exit 1; }
blkid "$dev" >/dev/null 2>&1 || mkfs.ext4 -q -E nodiscard "$dev"
mkdir -p /mnt/nvme
mountpoint -q /mnt/nvme || mount -o noatime "$dev" /mnt/nvme
for d in /var/lib/docker /root /var/tmp; do
  s=/mnt/nvme$d
  mkdir -p "$d"
  [ -d "$s" ] || { mkdir -p "$(dirname "$s")"; cp -a "$d" "$s"; }
  mountpoint -q "$d" || mount --bind "$s" "$d"
done
