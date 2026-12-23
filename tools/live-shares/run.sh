#!/usr/bin/env bash
# Runs the live share tests (LiveSharesTest, LiveShareJobsTest) against throwaway servers in Docker containers, reached on 127.0.0.1 only.
#   run.sh [SERVER...]         starts the servers (all by default: samba oldsamba apache nginx rclone), tests, removes them
#   run.sh start [SERVER...]   starts them and prints the EMANATA_LIVE_SHARES that names them
#   run.sh stop                removes them and their image
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
image=emanata-live-shares
declare -A port=([samba]=4461 [apache]=4462 [nginx]=4463 [rclone]=4464 [oldsamba]=4465)
servers=(samba oldsamba apache nginx rclone)
# Paths inside containers stay as they are under Git Bash.
export MSYS_NO_PATHCONV=1

stop() {
  for s in "${servers[@]}"; do docker rm -f "emanata-live-$s" >/dev/null 2>&1 || true; done
  docker image rm "$image" >/dev/null 2>&1 || true
}

start() {
  (cd "$here" && docker build -q -t "$image" .) >&2
  local list=() s
  for s in "$@"; do
    local inside=8080 scheme=http
    [[ $s = *samba ]] && inside=445 scheme=smb
    docker run -d --name "emanata-live-$s" -p "127.0.0.1:${port[$s]}:$inside" --tmpfs /mnt/full:size=8m "$image" "$s" >&2
    list+=("$s=$scheme://reader:made-up@127.0.0.1:${port[$s]}")
  done
  for s in "$@"; do
    [[ $s = *samba ]] || continue
    # Files are made in "nodelete", never deleted: the account's rights there lack both rights to delete.
    for _ in $(seq 1 20); do
      docker exec "emanata-live-$s" smbcacls //127.0.0.1/nodelete "" -U reader%made-up \
        -S 'REVISION:1,OWNER:reader,ACL:reader:ALLOWED/OI|CI/0x1201bf' >/dev/null 2>&1 && break
      sleep 0.5
    done
  done
  echo "EMANATA_LIVE_SHARES=${list[*]}"
}

case ${1:-} in
  stop) stop ;;
  start) shift; start "${@:-${servers[@]}}" ;;
  *)
    trap stop EXIT
    given=$(start "${@:-${servers[@]}}")
    export "${given?}"
    (cd "$here/../.." && ./gradlew :app:testDebugUnitTest --tests '*LiveShare*Test' --rerun)
    ;;
esac
