# Mends three things in libarchive's RAR readers. Run from its source directory by FetchContent's patch
# step (LibarchivePin.cmake), again whenever this file changes: each change is made once.
# - The checksum of a stored entry (RAR 4 and 5) is checked once its last byte is read, as it is
#   for a compressed one: a damaged one fails instead of ending cleanly.
# - An entry of a solid RAR 5 is not refused for having only stored entries, folders or nothing before it.
# - In a volume of a RAR 5 set, an entry whose data ends before its size fails: the next entry's is not
#   taken for the rest of it unless it goes on in the next volume.

# Replaces old with new, once, in a source file.
function(patch file old new)
    file(READ "${file}" text)
    string(FIND "${text}" "${new}" done)
    if(NOT done EQUAL -1)
        return()
    endif()
    string(FIND "${text}" "${old}" at)
    if(at EQUAL -1)
        message(FATAL_ERROR "libarchive patch: not found in ${file}: ${old}")
    endif()
    string(REPLACE "${old}" "${new}" text "${text}")
    file(WRITE "${file}" "${text}")
endfunction()

set(old "  if (rar->entry_eof || rar->offset_seek >= rar->unp_size) {
")
patch("libarchive/archive_read_support_format_rar.c" "${old}" "${old}    /* Stored entries are checked too. */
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
patch("libarchive/archive_read_support_format_rar5.c" "${old}" "	/* Stored entries are checked too. */
	if(rar5->file.bytes_remaining == 0 && rar5->cstate.method == 0 &&
	    !(rar5->main.volume && rar5->generic.split_after))
		return verify_global_checksums(a);

${old}")

# Only unpacking makes the window, so without one nothing was unpacked yet; that does not make the
# archive invalid. do_uncompress_file makes it when it is needed. An entry lacking what it was
# packed with (in a later volume of a set) fails by its checksum, or for ending early.
patch("libarchive/archive_read_support_format_rar5.c" "	/* Archives which declare solid files without initializing the window
	 * buffer first are invalid, unless previous data was encrypted, in
	 * which case we may never have had the chance */

	if(rar5->file.solid > 0 && rar5->cstate.data_encrypted == 0 &&
	    rar5->cstate.window_buf == NULL) {
		archive_set_error(&a->archive, ARCHIVE_ERRNO_FILE_FORMAT,
				  \"Declared solid file, but no window buffer \"
				  \"initialized yet\");
		return ARCHIVE_FATAL;
	}
" "	/* A solid file may be the first one to be unpacked: it needs no window yet. */
")

set(old "	if(rar5->main.volume && rar5->file.bytes_remaining == 0) {
")
patch("libarchive/archive_read_support_format_rar5.c" "${old}" "	if(rar5->main.volume && rar5->file.bytes_remaining == 0 &&
	    rar5->generic.split_after) {
")
