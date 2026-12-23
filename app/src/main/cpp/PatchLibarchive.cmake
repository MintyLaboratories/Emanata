# Checks the checksum of a stored entry (RAR 4 and 5) once its last byte is read, as
# libarchive's readers do for a compressed one: a damaged one fails instead of ending cleanly.
# Run from libarchive's source directory by FetchContent's patch step.

set(marker "Stored entries are checked too")

# Replaces old with new, once, in a source file.
function(patch file old new)
    file(READ "${file}" text)
    string(FIND "${text}" "${marker}" done)
    if(NOT done EQUAL -1)
        return()
    endif()
    string(FIND "${text}" "${old}" at)
    if(at EQUAL -1)
        message(FATAL_ERROR "libarchive patch: the end of an entry's data was not found in ${file}")
    endif()
    string(REPLACE "${old}" "${new}" text "${text}")
    file(WRITE "${file}" "${text}")
endfunction()

set(old "  if (rar->entry_eof || rar->offset_seek >= rar->unp_size) {
")
patch("libarchive/archive_read_support_format_rar.c" "${old}" "${old}    /* ${marker}. */
    if (!rar->entry_eof && rar->compression_method == COMPRESS_METHOD_STORE &&
        rar->file_crc != rar->crc_calculated) {
      archive_set_error(&a->archive, ARCHIVE_ERRNO_FILE_FORMAT,
                        \"File CRC error\");
      return (ARCHIVE_FAILED);
    }
")

# A stored entry's end is not told by last_write_ptr, which stays at 0; one going on in the next
# volume is not over yet.
set(old "	if(rar5->file.bytes_remaining == 0 &&
			rar5->cstate.last_write_ptr == rar5->file.unpacked_size)
")
patch("libarchive/archive_read_support_format_rar5.c" "${old}" "	/* ${marker}. */
	if(rar5->file.bytes_remaining == 0 && rar5->cstate.method == 0 &&
	    !(rar5->main.volume && rar5->generic.split_after))
		return verify_global_checksums(a);

${old}")
