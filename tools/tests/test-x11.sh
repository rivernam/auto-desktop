#!/bin/sh
set -eu

here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
scratch=$(mktemp -d "${TMPDIR:-/tmp}/auto-desktop-x11.XXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
mkdir -m 700 "$scratch/runtime"

# pkg-config returns multiple compiler flags.
# shellcheck disable=SC2046
cc -std=c11 -Wall -Wextra "$here/x11-fixture.c" -o "$scratch/fixture" $(pkg-config --cflags --libs gtk+-3.0)

export XDG_SESSION_TYPE=x11 XDG_RUNTIME_DIR="$scratch/runtime" GDK_BACKEND=x11 NO_AT_BRIDGE=0
xvfb-run -a -s "-screen 0 1024x768x24 -nolisten tcp" dbus-run-session -- python3 "$here/Test-X11.py" --fixture "$scratch/fixture" "$@"
