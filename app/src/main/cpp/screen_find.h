#ifndef SCREEN_FIND_H
#define SCREEN_FIND_H

#include <stdint.h>

// Side of a screen search tile, in px.
#define SCREEN_TILE 128

// Bytes of scratch memory one screen_vote call needs (one per worker, reused).
int screen_scratch_bytes(void);

// The vote of the tile at (tx, ty) of an RGBA page width px wide: 1 with out = (period px,
// angle in degrees 0 to 180) when the tile holds a dot lattice, else 0. memory: scratch of
// screen_scratch_bytes(), used by one call at a time.
int screen_vote(const uint8_t * rgba, int width, int tx, int ty, void * memory, double out[2]);

#endif
