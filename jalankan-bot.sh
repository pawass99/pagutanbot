#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

for tool in java mvn; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "Tidak menemukan $tool. Pasang $tool terlebih dahulu." >&2
        exit 1
    fi
done

echo "Membuat JAR PagutanBot..."
mvn -B -ntp -pl ibot-coordinator,ibot-worker -am package

coordinator_pid=
worker_pid=
cleanup() {
    trap - EXIT INT TERM
    for pid in "$coordinator_pid" "$worker_pid"; do
        if [[ -n "$pid" ]]; then
            kill "$pid" 2>/dev/null || true
        fi
    done
    wait 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "Menjalankan coordinator dan worker. Tekan Ctrl+C untuk menghentikan keduanya."
COORDINATOR_BIND_HOST=127.0.0.1 java -jar ibot-coordinator/target/ibot-coordinator-0.1.0-SNAPSHOT.jar &
coordinator_pid=$!
COORDINATOR_HOST=127.0.0.1 java -jar ibot-worker/target/ibot-worker-0.1.0-SNAPSHOT.jar &
worker_pid=$!

if wait -n "$coordinator_pid" "$worker_pid"; then
    echo "Salah satu proses berhenti; menghentikan proses lainnya." >&2
    exit 1
else
    status=$?
    echo "Salah satu proses gagal (kode $status); menghentikan proses lainnya." >&2
    exit "$status"
fi
