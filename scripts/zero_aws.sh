#!/usr/bin/env bash
# zero_aws.sh — after `terraform destroy` in infra/aws: nothing is left to
# bill. The AWS project is dedicated to the thesis, so every list must be
# empty in its region: instances, volumes, Elastic IPs, dead-man schedules.
# Usage: AWS_PROFILE=thesis scripts/zero_aws.sh   (after `aws login`)
set -uo pipefail
# Without it the CLI would use the default profile, maybe another account, and
# could print ZERO for the wrong one.
: "${AWS_PROFILE:?set AWS_PROFILE to the profile of the thesis account (thesis)}"
export AWS_REGION=eu-north-1 AWS_PAGER=
left=0
# --profile, not only the variable: an AWS_ACCESS_KEY_ID in the shell would win
# over AWS_PROFILE and the answer would come from another account.
account=$(aws --profile "$AWS_PROFILE" sts get-caller-identity --query Account --output text) \
  || { echo "no login (aws login --profile $AWS_PROFILE)" >&2; exit 2; }
echo "account $account, $AWS_REGION"
list() {  # list <name> <aws arguments...>: prints what is left
  local name=$1 out; shift
  out=$(aws --profile "$AWS_PROFILE" "$@" --output text) || { echo "cannot list the $name (log in again? aws login --profile $AWS_PROFILE)" >&2; exit 2; }
  [ -z "$out" ] && return
  printf '%s left:\n%s\n' "$name" "$out"; left=1
}
list instances ec2 describe-instances --filters Name=instance-state-name,Values=pending,running,stopping,stopped \
  --query 'Reservations[].Instances[].[InstanceId,State.Name,PrivateIpAddress]'
list volumes ec2 describe-volumes --query 'Volumes[].[VolumeId,State,Size]'
list "Elastic IPs" ec2 describe-addresses --query 'Addresses[].[AllocationId,PublicIp]'
list schedules scheduler list-schedules --query 'Schedules[].[Name]'
if [ "$left" = 0 ]; then
  echo "ZERO: no instances, no volumes, no Elastic IPs, no schedules"
  exit 0
fi
echo "NOT ZERO: run terraform destroy in infra/aws again, or delete these in the console"
exit 1
