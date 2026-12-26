// What libspng uses of zlib, for png_spng.c alone: inflate hands out bytes already inflated,
// crc32 is libdeflate's, and compressing always fails.
#pragma once

#include <stddef.h>
#include <stdint.h>

#include "libdeflate.h"

typedef unsigned int uInt;
typedef unsigned long uLong;
typedef uLong uLongf;
typedef unsigned char Bytef;

typedef struct {
    const unsigned char * next_in;
    uInt avail_in;
    unsigned char * next_out;
    uInt avail_out;
    uLong total_out;
    void * state;
    void * (*zalloc)(void * opaque, uInt items, uInt size);
    void (*zfree)(void * opaque, void * ptr);
    void * opaque;
    int data_type;
} z_stream;

#define ZLIB_VERNUM 0x1290
#define Z_OK 0
#define Z_STREAM_END 1
#define Z_STREAM_ERROR (-2)
#define Z_BUF_ERROR (-5)
#define Z_NO_FLUSH 0
#define Z_SYNC_FLUSH 2
#define Z_FINISH 4
#define Z_DEFLATED 8
#define Z_DEFAULT_COMPRESSION (-1)
#define Z_FILTERED 1
#define Z_DEFAULT_STRATEGY 0

// The rows, whatever the stream was given (png_spng.c).
static int inflate(z_stream * stream, int flush);

static inline int inflateInit2(z_stream * stream, int bits)
{
    (void)bits;
    stream->state = NULL;
    return Z_OK;
}

static inline int inflateValidate(z_stream * stream, int check)
{
    (void)stream;
    (void)check;
    return Z_OK;
}

static inline int inflateEnd(z_stream * stream)
{
    (void)stream;
    return Z_OK;
}

static inline uLong crc32(uLong crc, const void * data, size_t length)
{
    return data == NULL ? 0 : libdeflate_crc32((uint32_t)crc, data, length);
}

static inline int no_deflate(z_stream * stream)
{
    (void)stream;
    return Z_STREAM_ERROR;
}

#define deflateInit2(stream, level, method, bits, memory, strategy) no_deflate(stream)
#define deflate(stream, flush) no_deflate(stream)
#define deflateEnd(stream) no_deflate(stream)
#define deflateReset(stream) no_deflate(stream)
#define deflateParams(stream, level, strategy) no_deflate(stream)
#define deflateBound(stream, length) (0)
#define compressBound(length) (0)
#define compress2(out, out_size, in, size, level) Z_STREAM_ERROR
