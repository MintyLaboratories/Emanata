# Undoes the filters of rows of one byte a pixel (gray, palettes) with png_spng.c's own loops:
# libspng's, for any size of pixel, take two to six times as long on them (measured on x86_64).
# Run from libspng's source directory by FetchContent's patch step.

set(file "spng/spng.c")
file(READ "${file}" text)
string(FIND "${text}" "defilter_bytes(" done)
if(NOT done EQUAL -1)
    return()
endif()

set(old "    ret = defilter_scanline(ctx->prev_scanline, ctx->scanline, scanline_width, ctx->bytes_per_pixel, ri->filter);\n")
set(new "    if(ctx->bytes_per_pixel == 1) ret = defilter_bytes(ctx->prev_scanline, ctx->scanline, scanline_width - 1, ri->filter);\n    else ret = defilter_scanline(ctx->prev_scanline, ctx->scanline, scanline_width, ctx->bytes_per_pixel, ri->filter);\n")
string(FIND "${text}" "${old}" at)
if(at EQUAL -1)
    message(FATAL_ERROR "libspng patch: the call undoing a row's filter was not found in ${file}")
endif()
string(REPLACE "${old}" "${new}" text "${text}")
file(WRITE "${file}" "${text}")
