# The PNG candidate decoder: libspng (rows: filters, Adam7, palettes, with NEON and SSE2) on data
# libdeflate inflated whole, both from pinned sources. libspng asks zlib for a row's bytes at a
# time: png_zlib/zlib.h stands in for zlib's header and png_spng.c for its inflate. The app's
# library and the host tests (src/test/cpp) build the same target, png_page.

# Known from CMake 3.24 on; hosts may have an older one.
if(NOT CMAKE_VERSION VERSION_LESS 3.24)
    set(PNG_EXTRACT DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
endif()

FetchContent_Declare(
    libdeflate
    URL "https://github.com/ebiggers/libdeflate/archive/refs/tags/v1.27.tar.gz"
    URL_HASH SHA256=ba2050017be82bac2b18b0bb0e27f1991fc2365cbe5ad5582e05371c617ab1cb
    ${PNG_EXTRACT}
)
# CRC-32 comes with its gzip support.
foreach(option BUILD_SHARED_LIB BUILD_GZIP BUILD_TESTS COMPRESSION_SUPPORT)
    set(LIBDEFLATE_${option} OFF CACHE BOOL "" FORCE)
endforeach()

# Only spng.c is used, inside png_spng.c; SOURCE_SUBDIR names no build of its own.
FetchContent_Declare(
    libspng
    URL "https://github.com/randy408/libspng/archive/refs/tags/v0.7.4.tar.gz"
    URL_HASH SHA256=47ec02be6c0a6323044600a9221b049f63e1953faf816903e7383d4dc4234487
    ${PNG_EXTRACT}
    SOURCE_SUBDIR sources-only
    PATCH_COMMAND ${CMAKE_COMMAND} -P "${CMAKE_CURRENT_LIST_DIR}/PatchLibspng.cmake"
)
FetchContent_MakeAvailable(libdeflate libspng)

add_library(png_page STATIC "${CMAKE_CURRENT_LIST_DIR}/png_page.c" "${CMAKE_CURRENT_LIST_DIR}/png_spng.c")
set_target_properties(png_page PROPERTIES POSITION_INDEPENDENT_CODE ON C_VISIBILITY_PRESET hidden)
target_include_directories(png_page PUBLIC "${CMAKE_CURRENT_LIST_DIR}" PRIVATE "${libspng_SOURCE_DIR}/spng")
target_compile_options(png_page PRIVATE -O3 -Wall -Wextra)
# libspng's code, whose warnings are not the app's.
set_source_files_properties("${CMAKE_CURRENT_LIST_DIR}/png_spng.c" PROPERTIES
    INCLUDE_DIRECTORIES "${CMAKE_CURRENT_LIST_DIR}/png_zlib" COMPILE_OPTIONS "-w")
target_link_libraries(png_page PRIVATE libdeflate_static m)
