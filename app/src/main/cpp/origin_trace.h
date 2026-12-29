// SPDX-License-Identifier: GPL-3.0-only
// OriginDroid changes, 2026-12-29. Staged into the pinned tawcroot build.
#pragma once
#include "dispatch.h"

void origin_trace_register(void);
void origin_trace_start(int argc, const char *const *argv);
// Called on the copied guest pathname before translation. Zero means continue.
long origin_trace_marker_open(const char *path, int flags);
void origin_trace_received(int fd, int sock);
void origin_trace_route(const tawcroot_syscall_args *a, int fd, int base, const char *path);
void origin_trace_result(const tawcroot_syscall_args *args, long result);
