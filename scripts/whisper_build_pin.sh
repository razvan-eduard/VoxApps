#!/bin/bash
set -euo pipefail

# Prints the whisper build pin, 40 hex characters. The published whisper runtime is the release
# tagged whisper-libs-<the pin's first 12 characters>, so the pin is the address a build asks for.
#
# The pin is the git blob id of the index entries libwhisper.so is built from: the whisper.cpp
# submodule gitlink, the JNI wrapper, the whisper CMakeLists.txt and the OpenCL shim. Each
# entry counts with its mode, object id and path, so the tag moves when any of them does. The
# list of inputs and the hash over it are vox_build_pin's, in scripts/lib/build_pin.sh, where the
# publish script's check for uncommitted changes reads the same list.
#
# The index, not HEAD: `git ls-files -s` equals HEAD's state on a committed checkout, and still
# answers while the commit that adds an input is being made.
#
# When git cannot list the inputs, lists none, or a named input matches no index entry, this prints
# nothing and exits non-zero.

# shellcheck source=scripts/lib/common.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"
# shellcheck source=scripts/lib/build_pin.sh
source "$(dirname "${BASH_SOURCE[0]}")/lib/build_pin.sh"

vox_build_pin whisper
