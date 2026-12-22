#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -eq 0 ]; then set -- source; fi
exec python3 -I "$here/check.py" "$@"
