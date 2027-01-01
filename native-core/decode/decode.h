// SPDX-License-Identifier: MIT
#pragma once
#include <stdint.h>
#ifdef _WIN32
#define TF_API __declspec(dllexport)
#else
#define TF_API __attribute__((visibility("default")))
#endif

// All operations, including read_at, run synchronously on the caller's loader thread.
// read_at returns bytes, 0 at EOF, negative on I/O error. No paths, URLs or tokens cross this ABI.
typedef int (*ReadAt)(void *, int64_t, uint8_t *, int);
typedef struct Audio Audio;
enum { TF_BAD_AUDIO = -1, TF_IO = -2 };
// info = sample rate, channel count, estimated frames (0 if unknown), source bits.
// The returned PCM is interleaved float32 (desktop) or signed 16-bit (Media3).
TF_API Audio *tf_open(ReadAt read_at, void *source, int64_t length, int pcm16, int64_t info[4]);
TF_API int tf_read(Audio *, void *out, int frames);
TF_API int tf_seek(Audio *, int64_t frame);
TF_API void tf_close(Audio *);
