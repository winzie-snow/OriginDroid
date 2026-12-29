// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include <stddef.h>
#include <stdint.h>
#define ZSTD_STATIC_LINKING_ONLY
#include <zstd.h>

#define OTA_IO_CHUNK (256u * 1024u)
#define OTA_WINDOW_LOG 26
#define OTA_MAX_OP (128u * 1024u * 1024u)

typedef int (*ota_transfer)(void *owner, size_t count);

// A single frame and one call-scoped decoder. Sinks only consume scratch bytes
// for a provisional digest or header. The caller commits results after all checks.
static const char *ota_decode_frame(void *owner, uint8_t *input, uint8_t *output,
                                    uint64_t length, uint64_t expected,
                                    ota_transfer receive, ota_transfer emit) {
    if (!input || !output || input == output || length < 4 || length > OTA_MAX_OP ||
        !expected || expected > OTA_MAX_OP) return "invalid operation size";

    size_t n = length < OTA_IO_CHUNK ? (size_t)length : OTA_IO_CHUNK;
    if (!receive(owner, n)) return "read interrupted";
    ZSTD_frameHeader h;
    if (ZSTD_getFrameHeader(&h, input, n) != 0 || h.frameType != ZSTD_frame)
        return "no standard frame header";
    if (h.dictID != 0) return "dictionary required";
    if (h.windowSize > (1ULL << OTA_WINDOW_LOG)) return "window exceeds 64 MiB";
    if (h.frameContentSize != ZSTD_CONTENTSIZE_UNKNOWN && h.frameContentSize != expected)
        return "declared size differs from target";

    ZSTD_DStream *stream = ZSTD_createDStream();
    if (!stream) return "decoder allocation failed";
    const char *failure = "decoder initialization failed";
    if (ZSTD_isError(ZSTD_initDStream(stream)) ||
        ZSTD_isError(ZSTD_DCtx_setParameter(stream, ZSTD_d_windowLogMax, OTA_WINDOW_LOG)))
        goto done;

    ZSTD_inBuffer src = { input, n, 0 };
    uint64_t left = length - n, produced = 0;
    for (;;) {
        if (src.pos == src.size && left) {
            n = left < OTA_IO_CHUNK ? (size_t)left : OTA_IO_CHUNK;
            if (!receive(owner, n)) { failure = "read interrupted"; break; }
            src.size = n;
            src.pos = 0;
            left -= n;
        }
        // Even after the last input byte, the decoder may need to flush output.
        const size_t before = src.pos;
        ZSTD_outBuffer dst = { output, OTA_IO_CHUNK, 0 };
        size_t result = ZSTD_decompressStream(stream, &dst, &src);
        if (ZSTD_isError(result)) { failure = ZSTD_getErrorName(result); break; }
        if (dst.pos > expected - produced) { failure = "too many decoded bytes"; break; }
        if (dst.pos && !emit(owner, dst.pos)) { failure = "output interrupted"; break; }
        produced += dst.pos;
        if (!result) {
            if (left || src.pos != src.size) failure = "trailing bytes after frame";
            else if (produced != expected) failure = "decoded length mismatch";
            else failure = NULL;
            break;
        }
        if (src.pos == before && !dst.pos) { failure = "incomplete frame"; break; }
    }
done:
    ZSTD_freeDStream(stream);
    return failure;
}
