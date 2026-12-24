#!/usr/bin/env bash
# CI diagnostics after a failed compat leg: what the emulator, its sidecars and the Docker daemon
# were doing. Every command has a deadline, because the daemon itself may be what is stuck. Needs a
# GitHub-hosted runner (passwordless sudo, systemd). Never fails the job.
set -u

section() {
    echo "::group::$1"
    shift
    timeout --kill-after=5 30 "$@" 2>&1 || echo "(exit $?; 124 or 137 means no answer within 30s)"
    echo "::endgroup::"
}

section "Containers" docker ps --all
section "floci-oci logs" docker logs floci-oci
for name in $(timeout --kill-after=5 30 docker ps --all --format '{{.Names}}' | grep -v '^floci-oci$'); do
    section "Last logs of $name" docker logs --tail 40 "$name"
done
# The same logs from disk, for when the daemon does not answer.
if ! timeout --kill-after=5 30 docker version > /dev/null 2>&1; then
    section "Container logs from disk" \
        sudo sh -c 'for log in /var/lib/docker/containers/*/*-json.log; do echo "== $log"; tail -n 60 "$log"; done'
fi
section "Memory and disk" sh -c 'free -m; df -h /'
section "Processes waiting in the kernel" sh -c 'ps -eo pid,ppid,stat,wchan:32,etimes,args | awk "NR == 1 || \$3 ~ /^D/"'
section "Kernel messages" sudo sh -c 'dmesg --ctime | tail -n 100'

# Both daemons write all their goroutine stacks on SIGUSR1: which lock or call each request waits on.
section "Request goroutine stacks" sudo pkill -USR1 -x 'dockerd|containerd'
sleep 3
section "dockerd and containerd journal" \
    sudo journalctl --no-pager --unit docker --unit containerd --since '-25min' --lines 400
section "dockerd goroutine stacks" sudo sh -c 'cat /var/run/docker/goroutine-stacks-*.log'
exit 0
