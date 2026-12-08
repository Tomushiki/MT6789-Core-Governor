#!/bin/sh
# Rebuilds app/src/main/assets/cgbinder (run from tools/cgbinder) (static aarch64 ELF, no libc). Needs clang with the aarch64 target + lld.
set -e
clang --target=aarch64-linux-gnu -Os -nostdlib -static -fuse-ld=lld -ffreestanding -fno-stack-protector \
  -fno-builtin -Wl,--gc-sections,-z,norelro,--build-id=none -s -o ../../app/src/main/assets/cgbinder cgbinder.c
