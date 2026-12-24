// Android's log for host tests: to stderr.
#pragma once

#include <cstdio>

#define ANDROID_LOG_WARN 5
#define __android_log_print(priority, tag, ...) (fprintf(stderr, tag ": " __VA_ARGS__), fputc('\n', stderr))
