# Host unit tests of native logic that needs no Android: the JPEG XL parallel runner
# (jxl_runner.c), the GPU resampler's chunk order (resample_chunks.c), RCAS's plain C
# path (rcas.c) and libarchive's RAR readers, as the app builds them, on the CC0 RAR test files
# (rar4_solid_test.c, rar5_solid_test.c); the plan of a model's shared GPU buffers (buffer_plan.h) and the
# allocator that hands them out (gpu_buffers.h), on a stand-in for ncnn's pool (ncnn_fake); the PNG candidate
# decoder against libpng, with sanitizers (png_page.c); and, where pkg-config finds libjxl 0.12, the lossy JPEG XL encoder (jxl_lossy.c).
# Linux (or WSL) with a C and C++ compiler and zlib:
#
#     cmake -S app/src/test/cpp -B build/native-test && cmake --build build/native-test && ctest --test-dir build/native-test
cmake_minimum_required(VERSION 3.22)
project(native_tests C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()
include(FetchContent)

# The public headers of the libjxl release the app compiles against (src/main/cpp/CMakeLists.txt).
FetchContent_Declare(
    libjxl
    URL "https://github.com/libjxl/libjxl/archive/refs/tags/v0.12.0.tar.gz"
    URL_HASH SHA256=03e9be69a30be4011f559da75328b6d7cea8ad921fabfbd551ce10bf45cdc992
    SOURCE_SUBDIR headers-only
)
FetchContent_MakeAvailable(libjxl)

set(MAIN "${CMAKE_CURRENT_LIST_DIR}/../../main/cpp")
find_package(Threads REQUIRED)

enable_testing()
add_executable(jxl_runner_test jxl_runner_test.c "${MAIN}/jxl_runner.c" "${MAIN}/core_ledger.c")
target_include_directories(jxl_runner_test PRIVATE "${MAIN}" "${MAIN}/jxl_headers" "${libjxl_SOURCE_DIR}/lib/include")
target_compile_options(jxl_runner_test PRIVATE -Wall -Wextra -Werror)
target_link_libraries(jxl_runner_test PRIVATE Threads::Threads)
add_test(NAME jxl_runner COMMAND jxl_runner_test)

# Against the host's libjxl, of the release the app ships.
find_package(PkgConfig)
if(PKG_CONFIG_FOUND)
    pkg_check_modules(HOST_JXL IMPORTED_TARGET "libjxl>=0.12" "libjxl<0.13")
endif()
if(HOST_JXL_FOUND)
    add_executable(jxl_lossy_test jxl_lossy_test.c "${MAIN}/jxl_lossy.c")
    target_include_directories(jxl_lossy_test PRIVATE "${MAIN}" "${MAIN}/jxl_headers" "${libjxl_SOURCE_DIR}/lib/include")
    target_compile_definitions(jxl_lossy_test PRIVATE _GNU_SOURCE)
    target_compile_options(jxl_lossy_test PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(jxl_lossy_test PRIVATE PkgConfig::HOST_JXL Threads::Threads ${CMAKE_DL_LIBS})
    add_test(NAME jxl_lossy COMMAND jxl_lossy_test)
else()
    message(STATUS "libjxl 0.12 not found: jxl_lossy_test left out")
endif()

add_executable(resample_chunks_test resample_chunks_test.c "${MAIN}/resample_chunks.c")
target_include_directories(resample_chunks_test PRIVATE "${MAIN}")
target_compile_options(resample_chunks_test PRIVATE -Wall -Wextra -Werror)
add_test(NAME resample_chunks COMMAND resample_chunks_test)

add_executable(buffer_plan_test buffer_plan_test.cpp)
target_include_directories(buffer_plan_test PRIVATE "${MAIN}")
target_compile_options(buffer_plan_test PRIVATE -Wall -Wextra -Werror)
add_test(NAME buffer_plan COMMAND buffer_plan_test)

add_executable(gpu_buffers_test gpu_buffers_test.cpp)
target_include_directories(gpu_buffers_test PRIVATE "${CMAKE_CURRENT_LIST_DIR}/ncnn_fake" "${MAIN}")
target_compile_options(gpu_buffers_test PRIVATE -Wall -Wextra -Werror)
add_test(NAME gpu_buffers COMMAND gpu_buffers_test)

add_executable(rcas_test rcas_test.c "${MAIN}/rcas.c")
target_include_directories(rcas_test PRIVATE "${MAIN}")
target_compile_options(rcas_test PRIVATE -Wall -Wextra -Werror -O2 -ffp-contract=off)
add_test(NAME rcas COMMAND rcas_test)

# The libarchive commit the app builds (src/main/cpp/LibarchivePin.cmake), patched as there, built
# for the host by its own CMake, nothing optional.
include("${MAIN}/LibarchivePin.cmake")
foreach(option TAR CPIO CAT UNZIP TEST INSTALL OPENSSL MBEDTLS NETTLE LIBB2 LZ4 LZO LZMA ZSTD BZip2
        LIBXML2 EXPAT PCREPOSIX PCRE2POSIX CNG ACL XATTR ICONV)
    set(ENABLE_${option} OFF CACHE BOOL "" FORCE)
endforeach()
FetchContent_Declare(
    libarchive
    URL "${LIBARCHIVE_URL}"
    URL_HASH SHA256=${LIBARCHIVE_SHA256}
    PATCH_COMMAND ${LIBARCHIVE_PATCH_COMMAND}
)
FetchContent_MakeAvailable(libarchive)
find_package(ZLIB REQUIRED)

add_executable(rar4_solid_test rar4_solid_test.c)
target_include_directories(rar4_solid_test PRIVATE "${libarchive_SOURCE_DIR}/libarchive")
target_compile_options(rar4_solid_test PRIVATE -Wall -Wextra -Werror)
target_link_libraries(rar4_solid_test PRIVATE archive_static ZLIB::ZLIB)
add_test(NAME rar4_solid COMMAND rar4_solid_test "${CMAKE_CURRENT_LIST_DIR}/../resources/rar")

add_executable(rar5_solid_test rar5_solid_test.c)
target_include_directories(rar5_solid_test PRIVATE "${libarchive_SOURCE_DIR}/libarchive")
target_compile_options(rar5_solid_test PRIVATE -Wall -Wextra -Werror)
target_link_libraries(rar5_solid_test PRIVATE archive_static ZLIB::ZLIB)
add_test(NAME rar5_solid COMMAND rar5_solid_test "${CMAKE_CURRENT_LIST_DIR}/../resources/rar")

# The PNG candidate decoder against libpng and zlib. png_page_test takes folders of PNG files to check
# besides, as PngSuite; png_page_bench, built without sanitizers, times the two on files.
include("${MAIN}/Png.cmake")
FetchContent_Declare(
    libpng
    URL "https://github.com/pnggroup/libpng/archive/refs/tags/v1.6.59.tar.gz"
    URL_HASH SHA256=2540302a1844ad2b2b501977abecfa850f265f97b78f065a712ab4074a89f5b5
)
set(PNG_SHARED OFF CACHE BOOL "" FORCE)
set(PNG_TESTS OFF CACHE BOOL "" FORCE)
set(PNG_TOOLS OFF CACHE BOOL "" FORCE)
set(SKIP_INSTALL_ALL ON)
FetchContent_MakeAvailable(libpng)

get_target_property(PNG_PAGE_SOURCES png_page SOURCES)
add_executable(png_page_test png_page_test.c ${PNG_PAGE_SOURCES})
target_include_directories(png_page_test PRIVATE "${MAIN}" "${libspng_SOURCE_DIR}/spng" "${libpng_SOURCE_DIR}" "${libpng_BINARY_DIR}")
target_compile_options(png_page_test PRIVATE -Wall -Wextra -O1 -g -fsanitize=address,undefined -fno-sanitize-recover=all)
target_link_options(png_page_test PRIVATE -fsanitize=address,undefined)
target_link_libraries(png_page_test PRIVATE libdeflate_static png_static ZLIB::ZLIB m)
# Without address randomization where the host allows it: with it, GCC 11's AddressSanitizer hangs at the start now and then.
find_program(SETARCH setarch)
if(SETARCH)
    execute_process(COMMAND ${SETARCH} -R true RESULT_VARIABLE SETARCH_FAILED OUTPUT_QUIET ERROR_QUIET)
endif()
if(SETARCH AND SETARCH_FAILED EQUAL 0)
    add_test(NAME png_page COMMAND ${SETARCH} -R $<TARGET_FILE:png_page_test>)
else()
    add_test(NAME png_page COMMAND png_page_test)
endif()
set_tests_properties(png_page PROPERTIES TIMEOUT 300)

add_executable(png_page_bench png_page_bench.c)
target_include_directories(png_page_bench PRIVATE "${libpng_SOURCE_DIR}" "${libpng_BINARY_DIR}")
target_compile_options(png_page_bench PRIVATE -Wall -Wextra -O2)
target_link_libraries(png_page_bench PRIVATE png_page png_static ZLIB::ZLIB m)
