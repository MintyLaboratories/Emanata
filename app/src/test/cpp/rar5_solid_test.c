// Solid RAR 5 archives whose entries are stored and compressed in any order, through libarchive as
// the app builds it (src/main/cpp/LibarchivePin.cmake, PatchLibarchive.cmake). They are put together
// here from the two compressed images of the CC0 solid test file (src/test/resources/rar), the second
// unpacked with what the first left behind, and from stored text.
// - Every entry reads, in order, after the entries before it were skipped, or read in part.
// - So does the archive's first entry when it is flagged solid itself, unless it was packed with
//   entries the archive lacks: then it fails, by its checksum or for ending early.
// - In a later volume of a set, the stored entries after the end of the file begun before it read;
//   a compressed one packed with entries of the volume before fails, never taking the data of the
//   entries after it, which still read when packed with nothing the volume lacks.
// - A damaged byte fails its entry; the one after damaged stored data still reads.
// Argument: the test files' folder.
#include <archive.h>
#include <archive_entry.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>

#define MAX_BYTES 4096
#define MAX_ENTRIES 6
#define SOLID 0x40
#define SIGNATURE 8

static int failures = 0;

#define CHECK(cond, ...)                         \
    do {                                         \
        if (!(cond)) {                           \
            printf("FAIL line %d: ", __LINE__);  \
            printf(__VA_ARGS__);                 \
            printf("\n");                        \
            failures++;                          \
        }                                        \
    } while (0)

typedef struct {
    unsigned char bytes[MAX_BYTES];
    size_t size;
} Buffer;

// An entry as an archive holds it: its data as packed, and what it unpacks to.
typedef struct {
    char name[32];
    int folder;
    unsigned compression;
    const unsigned char *packed;
    size_t packed_size;
    unsigned long unpacked_size;
    unsigned long crc;
    int rest; // the end of a file begun in the volume before
} Entry;

static void put(Buffer *b, const void *bytes, size_t size) {
    if (b->size + size > MAX_BYTES) abort();
    memcpy(b->bytes + b->size, bytes, size);
    b->size += size;
}

static void put_le32(Buffer *b, unsigned long v) {
    unsigned char bytes[4];
    for (int i = 0; i < 4; i++) bytes[i] = (unsigned char) (v >> (8 * i));
    put(b, bytes, 4);
}

static void put_number(Buffer *b, unsigned long v) {
    do {
        unsigned char byte = (unsigned char) ((v & 0x7F) | (v > 0x7F ? 0x80 : 0));
        put(b, &byte, 1);
        v >>= 7;
    } while (v);
}

static unsigned long number(const unsigned char *bytes, size_t *at) {
    unsigned long v = 0;
    for (int shift = 0;; shift += 7) {
        unsigned char byte = bytes[(*at)++];
        v |= (unsigned long) (byte & 0x7F) << shift;
        if (!(byte & 0x80)) return v;
    }
}

// A block: its checksum, its header's size, its header.
static void put_block(Buffer *out, const Buffer *header) {
    Buffer sized = {{0}, 0};
    put_number(&sized, header->size);
    put(&sized, header->bytes, header->size);
    put_le32(out, crc32(0, sized.bytes, (unsigned) sized.size));
    put(out, sized.bytes, sized.size);
}

// A solid archive of entries, each after the first flagged solid; the first too when first_solid.
static Buffer archive_of(const Entry *entries, int count, int first_solid) {
    Buffer out = {{0}, 0};
    put(&out, "Rar!\x1a\x07\x01\x00", SIGNATURE);
    Buffer main_header = {{0}, 0};
    put_number(&main_header, 1);
    put_number(&main_header, 0);
    put_number(&main_header, count && entries[0].rest ? 5 : 4); // solid, a volume
    put_block(&out, &main_header);
    for (int i = 0; i < count; i++) {
        const Entry *e = &entries[i];
        Buffer h = {{0}, 0};
        put_number(&h, 2);
        put_number(&h, e->rest ? 10 : 2); // has data, goes on from the volume before
        put_number(&h, e->packed_size);
        put_number(&h, e->folder ? 1 : 4); // a folder, or a file with a CRC
        put_number(&h, e->unpacked_size);
        put_number(&h, e->folder ? 0x10 : 0x20);
        if (!e->folder) put_le32(&h, e->crc);
        put_number(&h, e->compression | (!e->folder && (i > 0 || first_solid) ? SOLID : 0));
        put_number(&h, 0); // Windows
        put_number(&h, strlen(e->name));
        put(&h, e->name, strlen(e->name));
        put_block(&out, &h);
        put(&out, e->packed, e->packed_size);
    }
    Buffer end = {{0}, 0};
    put_number(&end, 5);
    put_number(&end, 0);
    put_number(&end, 0);
    put_block(&out, &end);
    return out;
}

// The files of archive in, at most max; how many there are.
static int entries_of(const Buffer *in, Entry *entries, int max) {
    int count = 0;
    size_t at = SIGNATURE;
    while (at < in->size) {
        at += 4;
        size_t size = number(in->bytes, &at);
        size_t end = at + size;
        unsigned long type = number(in->bytes, &at), flags = number(in->bytes, &at);
        if (flags & 1) number(in->bytes, &at);
        size_t data = flags & 2 ? number(in->bytes, &at) : 0;
        if (type == 2 && count < max) {
            Entry *e = &entries[count++];
            memset(e, 0, sizeof *e);
            unsigned long file_flags = number(in->bytes, &at);
            e->unpacked_size = number(in->bytes, &at);
            number(in->bytes, &at); // attributes
            if (file_flags & 2) at += 4;
            for (int i = 0; file_flags & 4 && i < 4; i++) e->crc |= (unsigned long) in->bytes[at++] << (8 * i);
            e->compression = (unsigned) number(in->bytes, &at) & ~(unsigned) SOLID;
            number(in->bytes, &at); // system
            size_t name = number(in->bytes, &at);
            if (name < sizeof e->name) memcpy(e->name, in->bytes + at, name);
            e->packed = in->bytes + end;
            e->packed_size = data;
        }
        at = end + data;
    }
    return count;
}

static struct archive *open_rar(const Buffer *in) {
    struct archive *a = archive_read_new();
    archive_read_support_format_rar5(a);
    CHECK(archive_read_open_memory(a, in->bytes, in->size) == ARCHIVE_OK, "cannot open: %s", archive_error_string(a));
    return a;
}

// Reads up to limit bytes (-1: all) of the current entry; the last read's result.
static la_ssize_t read_entry(struct archive *a, long limit, unsigned long *crc, unsigned long *size) {
    unsigned char buf[50];
    la_ssize_t n = 0;
    *crc = crc32(0, NULL, 0);
    *size = 0;
    while (limit < 0 || *size < (unsigned long) limit) {
        n = archive_read_data(a, buf, sizeof buf);
        if (n <= 0) break;
        *crc = crc32(*crc, buf, (unsigned) n);
        *size += (unsigned long) n;
    }
    return n;
}

static void check_entry(const char *label, struct archive *a, const Entry *e) {
    unsigned long crc, size;
    if (e->folder) return;
    CHECK(read_entry(a, -1, &crc, &size) == 0, "%s: %s: %s", label, e->name, archive_error_string(a));
    CHECK(size == e->unpacked_size && crc == e->crc, "%s: %s: %lu bytes, crc %08lx", label, e->name, size, crc);
}

// Entry i of entries, the current one after moving there from the start, limit bytes read of each before it (-1: all, checked).
static int walk_to(const char *label, struct archive *a, const Entry *entries, int i, long limit) {
    for (int j = 0; j <= i; j++) {
        struct archive_entry *e;
        int r = archive_read_next_header(a, &e);
        CHECK(r == ARCHIVE_OK, "%s: header %d: %s", label, j, archive_error_string(a));
        if (r != ARCHIVE_OK) return 0;
        CHECK(strcmp(archive_entry_pathname(e), entries[j].name) == 0, "%s: entry %d is %s", label, j, archive_entry_pathname(e));
        if (j == i || limit == 0 || entries[j].folder) continue;
        unsigned long crc, size;
        if (limit < 0) check_entry(label, a, &entries[j]);
        else read_entry(a, limit, &crc, &size);
    }
    return 1;
}

// Every entry of the archive of entries reads, whatever was read of those before it.
static void reads_all(const char *label, const Entry *entries, int count, int first_solid) {
    Buffer in = archive_of(entries, count, first_solid);
    static const long limits[] = {-1, 0, 10};
    for (int l = 0; l < 3; l++) {
        for (int i = 0; i < count; i++) {
            struct archive *a = open_rar(&in);
            if (walk_to(label, a, entries, i, limits[l])) {
                check_entry(label, a, &entries[i]);
                struct archive_entry *e;
                if (i == count - 1) CHECK(archive_read_next_header(a, &e) == ARCHIVE_EOF, "%s: more than %d entries", label, count);
            }
            archive_read_free(a);
        }
    }
}

static void reads(const char *label, const Entry *entries, int count) {
    reads_all(label, entries, count, 0);
    reads_all(label, entries, count, 1);
}

// A later volume of a set, the first of entries the end of the file begun before it: of those after
// it, the ones whose bits are set in lost fail and the others read, whatever was read of those before.
static void later_volume(const char *label, const Entry *entries, int count, unsigned lost) {
    Buffer in = archive_of(entries, count, 1);
    for (int i = 1; i < count; i++) {
        for (long limit = 0; limit <= 10; limit += 10) {
            struct archive *a = open_rar(&in);
            struct archive_entry *e;
            unsigned long crc, size;
            if (walk_to(label, a, entries + 1, i - 1, limit)) {
                if (!(lost >> i & 1)) check_entry(label, a, &entries[i]);
                else CHECK(read_entry(a, -1, &crc, &size) < 0, "%s: %s read: %lu bytes", label, entries[i].name, size);
                if (i == count - 1 && !limit) CHECK(archive_read_next_header(a, &e) == ARCHIVE_EOF, "%s: more than %d entries", label, count);
            }
            archive_read_free(a);
        }
    }
}

// Entry i of entries, packed with what the archive lacks, fails; whole entries are read before it.
static void lacking(const char *label, const Entry *entries, int count, int i) {
    Buffer in = archive_of(entries, count, 1);
    struct archive *a = open_rar(&in);
    unsigned long crc, size;
    if (walk_to(label, a, entries, i, -1))
        CHECK(read_entry(a, -1, &crc, &size) < 0, "%s: %s read without what it was packed with", label, entries[i].name);
    archive_read_free(a);
}

// Each byte in turn of entry i's packed data damaged: it never reads as whole; the one after it does when next.
static void damaged(const char *label, const Entry *entries, int count, int i, int next) {
    Entry changed[MAX_ENTRIES];
    unsigned char packed[MAX_BYTES];
    memcpy(changed, entries, (size_t) count * sizeof *entries);
    memcpy(packed, entries[i].packed, entries[i].packed_size);
    changed[i].packed = packed;
    for (size_t k = 0; k < entries[i].packed_size; k++) {
        packed[k] ^= 0x55;
        Buffer in = archive_of(changed, count, 0);
        struct archive *a = open_rar(&in);
        unsigned long crc, size;
        if (walk_to(label, a, entries, i, -1)) {
            la_ssize_t end = read_entry(a, -1, &crc, &size);
            CHECK(end < 0 || size != entries[i].unpacked_size, "%s: byte %zu: the damaged entry read", label, k);
            struct archive_entry *e;
            if (next) {
                CHECK(archive_read_next_header(a, &e) == ARCHIVE_OK, "%s: the next header: %s", label, archive_error_string(a));
                check_entry(label, a, &entries[i + 1]);
            }
        }
        archive_read_free(a);
        packed[k] ^= 0x55;
    }
}

static Entry stored(const char *name, const char *text, unsigned dictionary) {
    Entry e = {{0}, 0, dictionary, (const unsigned char *) text, strlen(text), strlen(text), 0, 0};
    snprintf(e.name, sizeof e.name, "%s", name);
    e.crc = crc32(0, e.packed, (unsigned) e.packed_size);
    return e;
}

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    char path[4096];
    snprintf(path, sizeof path, "%s/testfile.rar5.solid.cbr", argv[1]);
    FILE *f = fopen(path, "rb");
    Buffer solid = {{0}, 0};
    if (f) {
        solid.size = fread(solid.bytes, 1, MAX_BYTES, f);
        fclose(f);
    }
    Entry images[2];
    if (!solid.size || entries_of(&solid, images, 2) != 2) {
        printf("FAIL: no two images in %s\n", path);
        return 1;
    }
    // Both compressed; stored entries declare the same dictionary, as RAR writes them.
    const Entry one = images[0], two = images[1];
    CHECK(one.compression >> 7 & 7 && two.compression >> 7 & 7, "the images are not both compressed");
    const unsigned dictionary = one.compression & 0x3C00;
    const Entry a = stored("a.txt", "Stored before anything was unpacked.\n", dictionary);
    const Entry b = stored("b.txt", "Stored too, long enough to be read in pieces of fifty bytes each.\n", dictionary);
    const Entry c = stored("c.txt", "Stored last.\n", dictionary);
    const Entry folder = {"folder", 1, 0, (const unsigned char *) "", 0, 0, 0, 0};

    reads("compressed only", (Entry[]){one, two}, 2);
    reads("stored only", (Entry[]){a, b, c}, 3);
    reads("stored first", (Entry[]){a, one, two}, 3);
    reads("stored between", (Entry[]){one, b, two}, 3);
    reads("stored last", (Entry[]){one, two, c}, 3);
    reads("stored all around", (Entry[]){a, b, one, c, two}, 5);
    reads("a folder first", (Entry[]){folder, one, two}, 3);
    reads("a folder, then stored", (Entry[]){folder, a, one, two}, 4);

    Entry end = c;
    end.rest = 1;
    later_volume("a later volume", (Entry[]){end, a, b}, 3, 0);
    later_volume("a later volume, compressed", (Entry[]){end, two, one, two}, 4, 1 << 1);
    later_volume("a later volume, compressed between stored", (Entry[]){end, a, two, b, two, c}, 6, 1 << 2 | 1 << 4);

    // The second image without the first.
    lacking("the rest of a stream", (Entry[]){two, a}, 2, 0);
    lacking("the rest of a stream, stored first", (Entry[]){a, two}, 2, 1);

    damaged("damaged stored data first", (Entry[]){a, one, two}, 3, 0, 1);
    damaged("damaged stored data between", (Entry[]){one, b, two}, 3, 1, 1);
    damaged("damaged compressed data after stored", (Entry[]){a, one, two}, 3, 1, 0);

    if (failures) printf("%d failure(s)\n", failures);
    return failures != 0;
}
