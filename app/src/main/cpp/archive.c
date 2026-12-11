/*
 * Copyright 2022-2024 Tarsin Norbin
 *
 * This file is part of EhViewer
 *
 * EhViewer is free software: you can redistribute it and/or
 * modify it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * EhViewer is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 * or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
 * more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * EhViewer. If not, see <https://www.gnu.org/licenses/>.
 */

#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <pthread.h>
#include <sys/mman.h>
#include <limits.h>
#include <stdio.h>
#include <unistd.h>

#include <jni.h>
#include <android/log.h>

#include <archive.h>
#include <archive_entry.h>

#define LOG_TAG "libarchive_wrapper"

#include "natsort/strnatcmp.h"
#include <zlib.h>

#include "zip_central_dir.h"
#include "ehviewer.h"

typedef struct {
    int using;
    int next_index;
    struct archive *arc;
    struct archive_entry *entry;
} archive_ctx;

typedef struct {
    const char *filename;
    int index;
    ssize_t size;
    void *addr;
    /* Where the entry lives, from the central directory. Lets a stored entry be
     * read straight from its offset instead of walking to it. Zero when the
     * entry came from libarchive's walk or is not stored. */
    uint64_t offset;
    uint64_t csize;
    uint16_t method;
} entry;

#define CTX_POOL_SIZE 20
#define MAX_PARALLEL_DECOMP 4
#define max(a, b) ((a) > (b) ? (a) : (b))

/*
 * One open archive.
 *
 * This used to be a set of file-scope globals, which made the process hold one
 * archive at a time: a second open replaced the first one's entry table and
 * mapping, and closing either pulled the archive out from under the other. That
 * pair is not hypothetical -- a conversion keeps running after the list is left,
 * so it can be reading a share while a gallery is opened from the same one --
 * and the failure it produces is a walk through a freed entry table, not an
 * error message. So the state lives here, and every entry point takes the id of
 * the archive it means.
 */
typedef struct {
    /* What Java holds, and what every entry point looks the archive up by. */
    uint64_t id;
    /* Where the bytes come from: a mapping, or a share. */
    void *addr;
    size_t size;
    bool is_smb;
    uint64_t smb_handle;
    /* Whether the map holds every regular file or only the playable ones.
     *
     * The reader wants the images: an archive is a gallery to it, and a text file
     * in the middle is not a page. A conversion wants the file: it is rewriting a
     * container, and what is in it is the archive's business, not ours. The two
     * disagree about the map, so the mode is chosen when the archive is opened
     * and every walk follows it. */
    bool all_entries;
    /* Whether this open reads the file once and never comes back.
     *
     * True for a conversion, which rewrites a whole archive: every byte is read
     * exactly once, so a cached window would be evicted by the next one and would
     * only push out a page a reader was going to hit. It also runs far faster
     * than anyone turns pages, so it would win that contest every time. Reads for
     * a one-pass source go straight to the share. */
    bool stream_source;
    /* The map. */
    entry *entries;
    size_t entry_count;
    size_t entries_capacity;
    ssize_t max_file_size;
    /* libarchive contexts for reading pages in parallel, and the buffers they
     * decode into. Per archive, because a buffer sized for one archive's largest
     * entry must never be handed out for another's. */
    archive_ctx *pool[CTX_POOL_SIZE];
    void *decode_buffer[MAX_PARALLEL_DECOMP];
    /* Password state. */
    bool need_encrypt;
    char *passwd;
    /* The last thing libarchive said, so the reader can show why an archive
     * opened with fewer entries than it holds -- a solid RAR4 stops at the first
     * one, and "1 page" with no reason reads as the file being wrong. */
    char last_error[256];
} archive_handle;

/*
 * Live archives, by the id Java holds.
 *
 * Small on purpose: a process has a reader open and at most one conversion, so a
 * fixed table makes lookup a scan of eight pointers rather than a hash. Ids are
 * handed out once and never reused, so a caller holding a stale one finds
 * nothing instead of someone else's archive.
 */
#define MAX_ARCHIVE_HANDLES 8
static pthread_mutex_t handles_mutex = PTHREAD_MUTEX_INITIALIZER;
static archive_handle *handles[MAX_ARCHIVE_HANDLES];
static uint64_t next_handle_id = 1;
/* Guards every archive's context pool. One lock rather than one per archive:
 * the critical sections are a few pointer swaps. */
static pthread_mutex_t ctx_pool_mutex = PTHREAD_MUTEX_INITIALIZER;

static void archive_release_ctx(archive_ctx *ctx);

/* The archive an id names, or NULL when it is not open. */
static archive_handle *archive_handle_get(uint64_t id) {
    archive_handle *found = NULL;
    if (id == 0)
        return NULL;
    pthread_mutex_lock(&handles_mutex);
    for (int i = 0; i < MAX_ARCHIVE_HANDLES; i++) {
        if (handles[i] && handles[i]->id == id) {
            found = handles[i];
            break;
        }
    }
    pthread_mutex_unlock(&handles_mutex);
    return found;
}

/* A fresh archive in a free slot, or NULL when all of them are taken. */
static archive_handle *archive_handle_new(void) {
    archive_handle *ah = calloc(1, sizeof(archive_handle));
    if (!ah)
        return NULL;
    ah->addr = MAP_FAILED;
    ah->id = next_handle_id++;
    pthread_mutex_lock(&handles_mutex);
    for (int i = 0; i < MAX_ARCHIVE_HANDLES; i++) {
        if (!handles[i]) {
            handles[i] = ah;
            pthread_mutex_unlock(&handles_mutex);
            return ah;
        }
    }
    pthread_mutex_unlock(&handles_mutex);
    /* Every slot taken: refuse rather than evict, because an evicted archive is
     * one a caller is still reading from. */
    free(ah);
    return NULL;
}

/* Takes the archive out of the table and frees everything it holds. */
static void archive_handle_free(archive_handle *ah) {
    if (!ah)
        return;
    pthread_mutex_lock(&handles_mutex);
    for (int i = 0; i < MAX_ARCHIVE_HANDLES; i++) {
        if (handles[i] == ah)
            handles[i] = NULL;
    }
    pthread_mutex_unlock(&handles_mutex);
    for (int i = 0; i < CTX_POOL_SIZE; i++)
        archive_release_ctx(ah->pool[i]);
    free(ah->passwd);
    if (ah->addr != MAP_FAILED)
        munmap(ah->addr, ah->size);
    for (int i = 0; i < MAX_PARALLEL_DECOMP; ++i) {
        /* Belt and braces: a duplicate in the pool would be freed twice here,
         * and Scudo turns that into a process abort. */
        for (int j = i + 1; j < MAX_PARALLEL_DECOMP; ++j) {
            if (ah->decode_buffer[j] && ah->decode_buffer[j] == ah->decode_buffer[i])
                ah->decode_buffer[j] = NULL;
        }
        free(ah->decode_buffer[i]);
    }
    if (ah->entries) {
        for (size_t i = 0; i < ah->entry_count; ++i)
            free((void *) ah->entries[i].filename);
        free(ah->entries);
    }
    free(ah);
}

static void remember_archive_error(archive_handle *ah, struct archive *arc) {
    const char *message = archive_error_string(arc);
    snprintf(ah->last_error, sizeof(ah->last_error), "%s", message ? message : "unknown archive error");
}

/*
 * Remote sources cannot be mapped, so libarchive pulls from them through the
 * callbacks below instead of a memory buffer. The reader is per-context (the
 * pool can hold CTX_POOL_SIZE of them) and the window is allocated on first
 * read, so an idle context costs nothing.
 *
 * A window is what keeps the round trips down: libarchive asks for a block,
 * consumes all of it, and only then asks again, so one SMB READ serves a whole
 * window. 256 KiB is small enough to be cheap per seek and large enough that
 * reading one page of an archive costs a single round trip.
 */
#define SMB_WINDOW_SIZE (256 * 1024)

typedef struct {
    uint64_t handle;
    int64_t size;
    int64_t pos;
    uint8_t *window;
    /* Whether the archive this reader belongs to is read once and never again;
     * see `archive_handle.stream_source`. Carried here rather than read from a
     * global because the callback has no other way to know which archive it is
     * reading for. */
    bool stream;
} smb_reader;

/* Implemented in Rust; see app/src/main/rust/src/ffi/archive.rs. */
extern ssize_t smb_archive_read(uint64_t handle, uint64_t offset, uint8_t *buf, size_t len, bool stream);

static la_int64_t smb_seek_cb(struct archive *a, void *client_data, la_int64_t offset, int whence) {
    EH_UNUSED(a);
    smb_reader *reader = client_data;
    la_int64_t base;
    switch (whence) {
        case SEEK_SET:
            base = 0;
            break;
        case SEEK_CUR:
            base = reader->pos;
            break;
        case SEEK_END:
            base = reader->size;
            break;
        default:
            return -1;
    }
    la_int64_t next = base + offset;
    if (next < 0)
        return -1;
    reader->pos = next;
    return next;
}

static la_ssize_t smb_read_cb(struct archive *a, void *client_data, const void **buff) {
    EH_UNUSED(a);
    smb_reader *reader = client_data;
    if (reader->pos >= reader->size)
        return 0;
    if (!reader->window) {
        reader->window = malloc(SMB_WINDOW_SIZE);
        if (!reader->window)
            return -1;
    }
    size_t want = SMB_WINDOW_SIZE;
    if ((int64_t) want > reader->size - reader->pos)
        want = (size_t) (reader->size - reader->pos);
    ssize_t got = smb_archive_read(reader->handle, (uint64_t) reader->pos, reader->window, want, reader->stream);
    if (got < 0)
        return -1;
    /* A short result is not end-of-file. Only reaching the declared size is, and
     * the caller asked for a length, so a short block simply means libarchive
     * gets less than it hoped for and asks again. */
    reader->pos += got;
    *buff = reader->window;
    return got;
}

static la_int64_t smb_skip_cb(struct archive *a, void *client_data, la_int64_t request) {
    EH_UNUSED(a);
    smb_reader *reader = client_data;
    la_int64_t next = reader->pos + request;
    if (next > reader->size)
        next = reader->size;
    if (next < 0)
        return -1;
    la_int64_t skipped = next - reader->pos;
    reader->pos = next;
    return skipped;
}

static int smb_close_cb(struct archive *a, void *client_data) {
    EH_UNUSED(a);
    smb_reader *reader = client_data;
    free(reader->window);
    free(reader);
    return ARCHIVE_OK;
}

#define SUPPORT_EXT_COUNT 11

const char supportExt[SUPPORT_EXT_COUNT][5] = {
        "jpeg",
        "jpg",
        "png",
        "gif",
        "webp",
        "bmp",
        "ico",
        "wbmp",
        "heic",
        "heif",
        "avif"
};

/*
 * Whether a name ends in one of the extensions the reader plays.
 *
 * Length-aware and exported because the DwarFS reader filters entries on the
 * Rust side and has to agree with this one: an image built from the same files
 * as a zip must show the same pages, and a single list is the only way that
 * stays true.
 */
bool ehFilenameIsPlayable(const char *name, size_t len) {
    if (!name)
        return false;
    const char *end = name + len;
    const char *dot = NULL;
    for (const char *p = name; p < end; ++p)
        if (*p == '.')
            dot = p;
    if (!dot)
        return false;
    const char *ext = dot + 1;
    size_t ext_len = (size_t) (end - ext);
    for (int i = 0; i < SUPPORT_EXT_COUNT; i++) {
        if (strlen(supportExt[i]) == ext_len && memcmp(ext, supportExt[i], ext_len) == 0)
            return true;
    }
    return false;
}

static inline int filename_is_playable_file(const char *name) {
    return name && ehFilenameIsPlayable(name, strlen(name));
}

static inline bool archive_entry_is_file(struct archive_entry *entry) {
    return archive_entry_filetype(entry) == AE_IFREG;
}

static inline bool archive_entry_is_playable(struct archive_entry *entry) {
    return archive_entry_is_file(entry) &&
           filename_is_playable_file(archive_entry_pathname(entry));
}

/* Whether this entry belongs in the map the archive was opened for. */
static inline bool archive_entry_is_mapped(archive_handle *ah, struct archive_entry *entry) {
    return ah->all_entries ? archive_entry_is_file(entry) : archive_entry_is_playable(entry);
}

static inline int compare_entries(const void *a, const void *b) {
    const char *fa = ((entry *) a)->filename;
    const char *fb = ((entry *) b)->filename;
    return strnatcmp(fa, fb);
}

/* Parameters are named so they cannot collide with the fields the expansion
 * uses: a parameter called `addr` would rewrite `h_->addr` into the argument. */
#define ADDR_IN_FILE_MAPPING(h_, p_) ((p_) >= (h_)->addr && (p_) < (h_)->addr + (h_)->size)

static bool fill_entry_zero_copy(archive_handle *ah, struct archive *arc, entry *entry) {
    void *buffer = NULL;
    size_t buffer_size = 0;
    la_int64_t output_ofs = 0;
    archive_read_data_block(arc, (const void **) &buffer, &buffer_size, &output_ofs);
    bool zero_copy = ADDR_IN_FILE_MAPPING(ah, buffer) && !output_ofs && buffer_size == entry->size;
    entry->addr = zero_copy ? buffer : NULL;
    return zero_copy;
}

/*
 * Read raw bytes from the archive source.
 *
 * `ctx` is the archive the read is for: this is handed to `zip_cd_read` as its
 * callback context, which is the only place it is called from outside a context
 * that already has the handle.
 */
static bool archive_read_at(void *ctx, uint64_t offset, void *buf, size_t len) {
    archive_handle *ah = ctx;
    if (!ah || offset > ah->size || len > ah->size - offset)
        return false;
    if (ah->is_smb)
        return smb_archive_read(ah->smb_handle, offset, buf, len, ah->stream_source) == (ssize_t) len;
    memcpy(buf, (const char *) ah->addr + offset, len);
    return true;
}

static int by_local_offset(const void *a, const void *b) {
    uint64_t oa = ((const zip_cd_entry *) a)->offset;
    uint64_t ob = ((const zip_cd_entry *) b)->offset;
    return oa < ob ? -1 : oa > ob ? 1 : 0;
}

/*
 * Build the entry list from the zip central directory instead of walking.
 *
 * Only worth doing for a remote archive. libarchive's walk reads each entry's
 * local header, which over a share costs a round trip per entry -- 1985 of them
 * for a 1985-page archive -- while the central directory is one contiguous
 * region read in a handful of requests. Locally the walk is free, and it is what
 * finds the zero-copy addresses, so it stays for that case.
 *
 * Returns 0 if the archive is not a zip this can read, leaving the caller to
 * fall back to the walk.
 */
static size_t archive_map_entries_central_dir(archive_handle *ah, bool sort) {
    zip_cd cd;
    if (!zip_cd_read(&cd, archive_read_at, ah, ah->size))
        return 0;
    /* libarchive walks entries ordered by local header offset, and `index` is
     * the position in that order, so the same ordering has to be used here. */
    qsort(cd.entries, cd.count, sizeof(zip_cd_entry), by_local_offset);
    size_t count = 0;
    for (size_t i = 0; i < cd.count; i++) {
        const zip_cd_entry *e = &cd.entries[i];
        if (zip_cd_is_directory(e) || (!ah->all_entries && !filename_is_playable_file(e->name)))
            continue;
        if (count == ah->entries_capacity) {
            ah->entries_capacity = ah->entries_capacity ? ah->entries_capacity * 2 : 256;
            ah->entries = realloc(ah->entries, ah->entries_capacity * sizeof(entry));
        }
        ah->entries[count].filename = strdup(e->name);
        ah->entries[count].index = count;
        ah->entries[count].size = (ssize_t) e->usize;
        /* No mapping to point at, so no zero copy here. */
        ah->entries[count].addr = NULL;
        ah->entries[count].offset = e->offset;
        ah->entries[count].csize = e->csize;
        ah->entries[count].method = e->method;
        ah->max_file_size = max((ssize_t) e->usize, ah->max_file_size);
        count++;
    }
    zip_cd_free(&cd);
    if (sort) qsort(ah->entries, count, sizeof(entry), compare_entries);
    return count;
}

/*
 * Fill `entries` with the playable entries, growing the array as it goes, and
 * return how many there are.
 *
 * Growing rather than counting first matters over a share: counting meant a
 * first walk of the whole archive, and every entry in a walk costs a round trip
 * for its local header. One pass halves that.
 */
static size_t archive_map_entries_index(archive_handle *ah, archive_ctx *ctx, bool sort) {
    size_t count = 0;
    bool zero_copy = true;
    int status;
    while ((status = archive_read_next_header(ctx->arc, &ctx->entry)) == ARCHIVE_OK) {
        const char *name = archive_entry_pathname(ctx->entry);
        if (archive_entry_is_mapped(ah, ctx->entry)) {
            if (count == ah->entries_capacity) {
                ah->entries_capacity = ah->entries_capacity ? ah->entries_capacity * 2 : 256;
                ah->entries = realloc(ah->entries, ah->entries_capacity * sizeof(entry));
            }
            /* The whole struct, not just the fields this function happens to
             * set: `addr` is written only by fill_entry_zero_copy, and that call
             * stops happening as soon as the first entry says the archive cannot
             * be zero-copied. Every later entry would then keep whatever the
             * realloc'd slot held -- and a stale decode buffer there reads as a
             * mapped page, so extractToByteBuffer hands that garbage address to
             * Java as a direct buffer. */
            memset(&ah->entries[count], 0, sizeof(entry));
            ah->entries[count].filename = strdup(name);
            ah->entries[count].index = count;
            ssize_t size = archive_entry_size(ctx->entry);
            ah->max_file_size = max(size, ah->max_file_size);
            ah->entries[count].size = size;
            // We don't expect zero copy if first content can't do zero copy
            /* Zero copy can only be found where the archive is mapped, so
             * probing without a mapping only consumes the first entry's data
             * block for nothing. */
            if (zero_copy && ah->addr != MAP_FAILED)
                zero_copy = fill_entry_zero_copy(ah, ctx->arc, &ah->entries[count]);
            count++;
        }
    }
    if (status != ARCHIVE_EOF) {
        LOGE("archive walk stopped at entry %zu: %d %s", count, status,
             archive_error_string(ctx->arc) ? archive_error_string(ctx->arc) : "(no message)");
        remember_archive_error(ah, ctx->arc);
    }
    if (sort) qsort(ah->entries, count, sizeof(entry), compare_entries);
    return count;
}

static void *acquire_decode_buffer(archive_handle *ah) {
    void *addr = NULL;
    pthread_mutex_lock(&ctx_pool_mutex);
    for (int i = 0; i < MAX_PARALLEL_DECOMP; ++i) {
        addr = ah->decode_buffer[i];
        if (addr) {
            ah->decode_buffer[i] = NULL;
            break;
        }
    }
    pthread_mutex_unlock(&ctx_pool_mutex);
    if (!addr) addr = malloc(ah->max_file_size);
    return addr;
}

static void release_decode_buffer(archive_handle *ah, void *buffer) {
    /* Two slots holding one pointer is a double free in closeArchive, so a
     * buffer that is already in the pool must not be stored again. Java can
     * hand the same direct buffer back more than once, and a failed
     * GetDirectBufferAddress yields a null or sentinel value that must never
     * reach the pool at all. */
    if (!buffer)
        return;
    pthread_mutex_lock(&ctx_pool_mutex);
    for (int i = 0; i < MAX_PARALLEL_DECOMP; ++i) {
        if (ah->decode_buffer[i] == buffer) {
            pthread_mutex_unlock(&ctx_pool_mutex);
            return;
        }
    }
    for (int i = 0; i < MAX_PARALLEL_DECOMP; ++i) {
        if (!ah->decode_buffer[i]) {
            ah->decode_buffer[i] = buffer;
            pthread_mutex_unlock(&ctx_pool_mutex);
            return;
        }
    }
    pthread_mutex_unlock(&ctx_pool_mutex);
    free(buffer);
}

static void archive_release_ctx(archive_ctx *ctx) {
    if (ctx) {
        archive_read_close(ctx->arc);
        archive_read_free(ctx->arc);
        free(ctx);
    }
}

static archive_ctx *archive_alloc_ctx(archive_handle *ah) {
    archive_ctx *ctx = calloc(1, sizeof(archive_ctx));
    ah->last_error[0] = 0;
    ctx->arc = archive_read_new();
    ctx->using = 1;
    archive_read_support_format_tar(ctx->arc);
    archive_read_support_format_7zip(ctx->arc);
    /* RAR4 and RAR5 are separate readers in libarchive, and RAR4 files are still
     * common enough to meet. RAR4 has no index to jump by and its solid blocks
     * decompress from the start, so a late page costs the walk -- the same cost
     * the other formats already pay over a share. */
    archive_read_support_format_rar(ctx->arc);
    archive_read_support_format_rar5(ctx->arc);
    archive_read_support_format_zip(ctx->arc);
    archive_read_support_filter_gzip(ctx->arc);
    archive_read_support_filter_xz(ctx->arc);
    archive_read_set_option(ctx->arc, "zip", "ignorecrc32", "1");
    if (ah->passwd)
        archive_read_add_passphrase(ctx->arc, ah->passwd);
    int err;
    if (ah->is_smb) {
        smb_reader *reader = calloc(1, sizeof(smb_reader));
        if (!reader) {
            archive_read_free(ctx->arc);
            free(ctx);
            return NULL;
        }
        reader->handle = ah->smb_handle;
        reader->size = (int64_t) ah->size;
        reader->stream = ah->stream_source;
        /* The callbacks have to be in place before open1, because the format
         * bidders run during it and the seekable Zip bidder is the one that
         * decides to read through the central directory. */
        archive_read_set_callback_data(ctx->arc, reader);
        archive_read_set_read_callback(ctx->arc, smb_read_cb);
        archive_read_set_skip_callback(ctx->arc, smb_skip_cb);
        archive_read_set_seek_callback(ctx->arc, smb_seek_cb);
        archive_read_set_close_callback(ctx->arc, smb_close_cb);
        err = archive_read_open1(ctx->arc);
    } else {
        err = archive_read_open_memory(ctx->arc, ah->addr, ah->size);
    }
    if (err < ARCHIVE_OK) {
        LOGE("%s%s", "Open archive failed: ", archive_error_string(ctx->arc));
        remember_archive_error(ah, ctx->arc);
        archive_read_free(ctx->arc);
        free(ctx);
        return NULL;
    }
    return ctx;
}

static int archive_skip_to_index(archive_handle *ah, archive_ctx *ctx, int index) {
    while (archive_read_next_header(ctx->arc, &ctx->entry) == ARCHIVE_OK) {
        if (!archive_entry_is_mapped(ah, ctx->entry))
            continue;
        if (ctx->next_index++ == index) {
            return ctx->next_index - 1;
        }
    }
    return ARCHIVE_FATAL;
}

static int archive_get_ctx(archive_handle *ah, archive_ctx **ctxptr, int idx) {
    int ret;
    archive_ctx *ctx = NULL;
    pthread_mutex_lock(&ctx_pool_mutex);
    for (int i = 0; i < CTX_POOL_SIZE; i++) {
        if (!ah->pool[i])
            continue;
        if (ah->pool[i]->using)
            continue;
        if (ah->pool[i]->next_index > idx)
            continue;
        if (!ctx || ah->pool[i]->next_index > ctx->next_index)
            ctx = ah->pool[i];
        if (ctx->next_index == idx)
            break;
    }
    if (ctx)
        ctx->using = 1;
    pthread_mutex_unlock(&ctx_pool_mutex);

    if (!ctx) {
        archive_ctx *victimCtx = NULL;
        int victimIdx = 0;
        int replace = 1;
        ctx = archive_alloc_ctx(ah);
        if (!ctx)
            return ARCHIVE_FATAL;
        pthread_mutex_lock(&ctx_pool_mutex);
        for (int i = 0; i < CTX_POOL_SIZE; i++) {
            if (!ah->pool[i]) {
                ah->pool[i] = ctx;
                replace = 0;
                break;
            }
            if (ah->pool[i]->using)
                continue;
            if (!victimCtx || ah->pool[i]->next_index > victimCtx->next_index) {
                victimCtx = ah->pool[i];
                victimIdx = i;
            }
        }
        if (replace) ah->pool[victimIdx] = ctx;
        pthread_mutex_unlock(&ctx_pool_mutex);
        if (replace) archive_release_ctx(victimCtx);
    }
    ret = archive_skip_to_index(ah, ctx, idx);
    if (ret != idx) {
        ret = archive_errno(ctx->arc);
        LOGE("Skip to index failed: %s", archive_error_string(ctx->arc));
        /* Take it out of the pool before releasing it. The slot still pointed
         * at this context, so the next caller could pick a freed one and read
         * through a dangling `arc` -- which is what a SIGSEGV deep inside
         * libarchive looks like. */
        pthread_mutex_lock(&ctx_pool_mutex);
        for (int i = 0; i < CTX_POOL_SIZE; i++)
            if (ah->pool[i] == ctx)
                ah->pool[i] = NULL;
        pthread_mutex_unlock(&ctx_pool_mutex);
        archive_release_ctx(ctx);
        return ret;
    }
    *ctxptr = ctx;
    return 0;
}

static int archive_open_common(archive_handle *ah, jboolean sort_entries, jboolean all_entries) {
    ah->all_entries = all_entries;
    archive_ctx *ctx = NULL;
    ctx = archive_alloc_ctx(ah);
    if (!ctx) return 0;

    /* A remote archive lists from its central directory; that is one contiguous
     * read instead of a round trip per entry. Anything the parser cannot handle
     * falls through to libarchive's walk, as does every local archive. */
    if (ah->is_smb)
        ah->entry_count = archive_map_entries_central_dir(ah, sort_entries);
    if (!ah->entry_count) {
        /* One walk for both the count and the map. Walking once to count and
         * again to fill meant paying for every entry's local header twice. */
        ah->entry_count = archive_map_entries_index(ah, ctx, sort_entries);
    }
    LOGI("%s%zu%s", "Found ", ah->entry_count, " images in archive");
    if (!ah->entry_count) {
        LOGE("%s%s", "Archive read failed: ", archive_error_string(ctx->arc));
        archive_release_ctx(ctx);
        return 0;
    }

    // We must read through the file|vm then we can know whether it is encrypted
    int encryptRet = archive_read_has_encrypted_entries(ctx->arc);
    switch (encryptRet) {
        case 1: // At lease 1 encrypted entry
            ah->need_encrypt = true;
            break;
        case 0: // format supports but no encrypted entry found
        default:
            ah->need_encrypt = false;
    }

    if (!ah->is_smb) {
        int format = archive_format(ctx->arc);
        switch (format) {
            case ARCHIVE_FORMAT_ZIP:
            case ARCHIVE_FORMAT_RAR_V5:
                madvise_log_if_error(ah->addr, ah->size, MADV_SEQUENTIAL);
                break;
            case ARCHIVE_FORMAT_7ZIP: // Seek is bad
                madvise_log_if_error(ah->addr, ah->size, MADV_RANDOM);
                break;
            default:;
        }
    }
    archive_release_ctx(ctx);
    return (int) ah->entry_count;
}

/*
 * What an open hands back: `[id, entryCount]`.
 *
 * A zero count means the archive could not be read. The id is still live in that
 * case, because the reason lives with it (`lastArchiveError`), and the caller
 * closes it either way -- so the shape is the same on both paths and nothing has
 * to remember which one it is on.
 */
static jlongArray archive_open_result(JNIEnv *env, archive_handle *ah, int count) {
    jlong values[2];
    values[0] = ah ? (jlong) ah->id : 0;
    values[1] = (jlong) count;
    jlongArray array = (*env)->NewLongArray(env, 2);
    if (array)
        (*env)->SetLongArrayRegion(env, array, 0, 2, values);
    return array;
}

/* Opens a mapped archive, or reports why it could not be mapped. */
static jlongArray archive_open_mapped(JNIEnv *env, jint fd, jlong size, jboolean sort_entries, jboolean all_entries) {
    archive_handle *ah = archive_handle_new();
    if (!ah) {
        LOGE("%s", "No room for another archive");
        return archive_open_result(env, NULL, 0);
    }
    void *addr = mmap(0, size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (addr == MAP_FAILED) {
        LOGE("%s%s", "mmap failed with error ", strerror(errno));
        archive_handle_free(ah);
        return archive_open_result(env, NULL, 0);
    }
    ah->addr = addr;
    ah->size = (size_t) size;
    ah->is_smb = false;
    return archive_open_result(env, ah, archive_open_common(ah, sort_entries, all_entries));
}

/* Opens an archive that lives on a share; see `openArchiveSmb`. */
static jlongArray archive_open_smb(JNIEnv *env, jlong handle, jlong size, jboolean sort_entries, jboolean all_entries, jboolean stream) {
    if (handle <= 0 || size <= 0) {
        LOGE("%s", "Invalid SMB archive source");
        return archive_open_result(env, NULL, 0);
    }
    archive_handle *ah = archive_handle_new();
    if (!ah) {
        LOGE("%s", "No room for another archive");
        return archive_open_result(env, NULL, 0);
    }
    ah->addr = MAP_FAILED;
    ah->size = (size_t) size;
    ah->is_smb = true;
    ah->smb_handle = (uint64_t) handle;
    ah->stream_source = stream;
    return archive_open_result(env, ah, archive_open_common(ah, sort_entries, all_entries));
}

JNIEXPORT jlongArray JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_openArchive(JNIEnv *env, jclass thiz, jint fd, jlong size, jboolean sort_entries) {
    EH_UNUSED(thiz);
    return archive_open_mapped(env, fd, size, sort_entries, false);
}

/*
 * Open an archive that lives on a share, through an SMB handle rather than a
 * descriptor: a descriptor for a remote file is a pipe, and a pipe can neither
 * be mapped nor seeked, both of which reading an archive needs.
 *
 * `stream` is for a caller that reads the file once -- a conversion -- and keeps
 * none of it: see `stream_source`.
 */
JNIEXPORT jlongArray JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_openArchiveSmb(JNIEnv *env, jclass thiz, jlong handle, jlong size, jboolean sort_entries, jboolean stream) {
    EH_UNUSED(thiz);
    return archive_open_smb(env, handle, size, sort_entries, false, stream);
}

/*
 * Open the same archive as a container rather than as a gallery: every regular
 * file is mapped, in the order the archive holds them.
 *
 * A conversion rewrites the file, so what it must not do is decide that some of
 * it is not worth keeping -- and it must not reorder what it does keep. The
 * reader wants the opposite of both, which is why this is a second entry point
 * and not a flag the reader has to remember to turn off.
 */
JNIEXPORT jlongArray JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_openArchiveAll(JNIEnv *env, jclass thiz, jint fd, jlong size) {
    EH_UNUSED(thiz);
    return archive_open_mapped(env, fd, size, false, true);
}

JNIEXPORT jlongArray JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_openArchiveSmbAll(JNIEnv *env, jclass thiz, jlong handle, jlong size, jboolean stream) {
    EH_UNUSED(thiz);
    return archive_open_smb(env, handle, size, false, true, stream);
}

/*
 * Read a stored entry's payload straight from its central directory offset.
 *
 * Walking to an entry costs a round trip for every entry before it, which is
 * what makes resuming at a late page slow: the reader remembers the page and
 * then has to walk there. A stored entry's payload sits at a known offset, so
 * two requests reach it regardless of position.
 *
 * Returns false when the entry is not stored (deflated needs libarchive) or a
 * read fails, leaving the caller to fall back to the walk.
 */
static bool archive_read_stored_entry(archive_handle *ah, const entry *entry, void *buf, size_t size) {
    /* Stored (copied straight through) and deflated (inflated here) are both
     * reachable without walking. Anything else still needs libarchive. */
    if (entry->offset == 0 || entry->csize == 0 || entry->csize > UINT_MAX || size > UINT_MAX)
        return false;
    if (entry->method != 0 && entry->method != 8)
        return false;
    uint8_t hdr[30];
    if (!archive_read_at(ah, entry->offset, hdr, sizeof(hdr)))
        return false;
    uint16_t name_len = (uint16_t) (hdr[26] | (hdr[27] << 8));
    uint16_t extra_len = (uint16_t) (hdr[28] | (hdr[29] << 8));
    uint64_t data_offset = entry->offset + 30 + name_len + extra_len;

    if (entry->method == 0)
        return entry->csize == (uint64_t) size && archive_read_at(ah, data_offset, buf, size);

    /* Deflate is a raw stream inside a zip, so a negative window size tells zlib
     * not to expect a zlib header. */
    uint8_t *compressed = malloc(entry->csize);
    if (!compressed)
        return false;
    bool ok = archive_read_at(ah, data_offset, compressed, entry->csize);
    if (ok) {
        z_stream strm;
        memset(&strm, 0, sizeof(strm));
        strm.next_in = compressed;
        strm.avail_in = (uInt) entry->csize;
        strm.next_out = buf;
        strm.avail_out = (uInt) size;
        ok = inflateInit2(&strm, -15) == Z_OK;
        if (ok) {
            ok = inflate(&strm, Z_FINISH) == Z_STREAM_END && strm.total_out == size;
            inflateEnd(&strm);
        }
    }
    free(compressed);
    return ok;
}

JNIEXPORT jobject JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_extractToByteBuffer(JNIEnv *env, jclass thiz, jlong archive, jint index) {
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah || !ah->entries || index < 0 || (size_t) index >= ah->entry_count)
        return NULL;
    entry *entry = &ah->entries[index];
    ssize_t size = entry->size;
    if (entry->addr) {
        return (*env)->NewDirectByteBuffer(env, entry->addr, size);
    }
    /* Stored entries are reachable directly, which is what keeps a resumed read
     * from walking the whole archive to get to a late page. */
    if ((entry->method == 0 || entry->method == 8) && entry->offset != 0) {
        void *direct = acquire_decode_buffer(ah);
        if (archive_read_stored_entry(ah, entry, direct, size)) {
            return (*env)->NewDirectByteBuffer(env, direct, size);
        }
        release_decode_buffer(ah, direct);
    }
    {
        archive_ctx *ctx = NULL;
        /* archive_get_ctx returns 0 on success. Entering this block on failure
         * dereferenced a null context -- which is what a dropped SMB session
         * leads to, because the archive cannot be reopened after it. */
        if (archive_get_ctx(ah, &ctx, entry->index) == 0) {
            void *addr = acquire_decode_buffer(ah);
            ssize_t bytes = archive_read_data(ctx->arc, addr, size);
            ctx->using = 0;
            if (bytes == size) {
                return (*env)->NewDirectByteBuffer(env, addr, size);
            } else {
                if (bytes < 0) {
                    LOGE("%s%s", "Archive read failed: ", archive_error_string(ctx->arc));
                } else {
                    LOGE("%s", "No enough data read, WTF?");
                }
            }
            release_decode_buffer(ah, addr);
        } else {
            LOGE("%s%d", "No archive context available for entry ", entry->index);
        }
    }
    return 0;
}

JNIEXPORT jstring JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_lastArchiveError(JNIEnv *env, jclass thiz, jlong archive) {
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah || !ah->last_error[0]) return NULL;
    return (*env)->NewStringUTF(env, ah->last_error);
}

/*
 * The name of one mapped entry, as the archive holds it.
 *
 * A conversion writes the entries into another container and the name is the
 * only thing that says which page is which, so the caller needs the whole name
 * and not just its extension.
 */
JNIEXPORT jstring JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_archiveEntryName(JNIEnv *env, jclass thiz, jlong archive, jint index) {
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah || ah->entries == NULL || index < 0 || (size_t) index >= ah->entry_count)
        return NULL;
    return (*env)->NewStringUTF(env, ah->entries[index].filename);
}

/*
 * How long one mapped entry is, or -1 when the archive did not say.
 *
 * A caller that copies an entry into a pipe needs the length before it starts:
 * libarchive refuses to archive a FIFO, and that is exactly what a pipe reports
 * itself as, so the writer cannot take the length from the descriptor the way it
 * does for a real file.
 */
JNIEXPORT jlong JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_archiveEntrySize(JNIEnv *env, jclass thiz, jlong archive, jint index) {
    EH_UNUSED(env);
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah || ah->entries == NULL || index < 0 || (size_t) index >= ah->entry_count)
        return -1;
    return (jlong) ah->entries[index].size;
}

JNIEXPORT void JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_closeArchive(JNIEnv *env, jclass thiz, jlong archive) {
    EH_UNUSED(env);
    EH_UNUSED(thiz);
    archive_handle_free(archive_handle_get((uint64_t) archive));
}

JNIEXPORT jboolean JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_needPassword(JNIEnv *env, jclass thiz, jlong archive) {
    EH_UNUSED(env);
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    return ah ? ah->need_encrypt : false;
}

JNIEXPORT jboolean JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_providePassword(JNIEnv *env, jclass thiz, jlong archive, jstring str) {
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah)
        return false;
    struct archive_entry *entry;
    archive_ctx *ctx;
    jboolean ret = true;
    int len = (*env)->GetStringUTFLength(env, str);
    ah->passwd = realloc(ah->passwd, len + 1);
    (*env)->GetStringUTFRegion(env, str, 0, len, ah->passwd);
    ah->passwd[len] = 0;
    ctx = archive_alloc_ctx(ah);
    if (!ctx)
        return false;
    char tmpBuf[4096];
    while (archive_read_next_header(ctx->arc, &entry) == ARCHIVE_OK) {
        if (!archive_entry_is_playable(entry))
            continue;
        if (!archive_entry_is_encrypted(entry))
            continue;
        if (archive_read_data(ctx->arc, tmpBuf, 4096) < ARCHIVE_OK) {
            LOGE("%s%s", "Archive read failed: ", archive_error_string(ctx->arc));
            ret = false;
        }
        break;
    }
    archive_release_ctx(ctx);
    return ret;
}

JNIEXPORT jstring JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_getExtension(JNIEnv *env, jclass thiz, jlong archive, jint index) {
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    /* An empty string rather than null: the extension is a name, and the caller
     * concatenates it. Reaching either of these means the archive was closed
     * under a live reader, which is a bug in the caller, not a page to fail. */
    if (!ah || ah->entries == NULL || index < 0 || (size_t) index >= ah->entry_count)
        return (*env)->NewStringUTF(env, "");
    const char *ext = strrchr(ah->entries[index].filename, '.') + 1;
    return (*env)->NewStringUTF(env, ext);
}

JNIEXPORT jboolean JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_extractToFd(JNIEnv *env, jclass thiz, jlong archive, jint index, jint fd) {
    EH_UNUSED(env);
    EH_UNUSED(thiz);
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah || ah->entries == NULL || index < 0 || (size_t) index >= ah->entry_count)
        return false;
    entry *e = &ah->entries[index];
    if ((e->method == 0 || e->method == 8) && e->offset != 0) {
        void *buf = acquire_decode_buffer(ah);
        bool ok = archive_read_stored_entry(ah, e, buf, e->size) && write(fd, buf, e->size) == e->size;
        release_decode_buffer(ah, buf);
        return ok;
    }
    index = e->index;
    archive_ctx *ctx = NULL;
    int ret;
    ret = archive_get_ctx(ah, &ctx, index);
    if (!ret) {
        ret = archive_read_data_into_fd(ctx->arc, fd);
        ctx->using = 0;
    }
    return ret == ARCHIVE_OK;
}

/*
 * Gives a page buffer back.
 *
 * The buffer belongs to one archive's pool, and the caller may hand it back
 * after that archive is closed -- a page keeps its bytes until the page cache
 * drops it, which is later than the gallery. A buffer whose archive is gone is
 * freed rather than pooled, which is the only correct thing left to do with it.
 */
JNIEXPORT void JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_releaseByteBuffer(JNIEnv *env, jclass thiz, jlong archive, jobject buffer) {
    EH_UNUSED(thiz);
    void *addr = (*env)->GetDirectBufferAddress(env, buffer);
    if (!addr)
        return;
    archive_handle *ah = archive_handle_get((uint64_t) archive);
    if (!ah) {
        free(addr);
        return;
    }
    if (!ADDR_IN_FILE_MAPPING(ah, addr)) {
        release_decode_buffer(ah, addr);
    }
}

// The archive writer is opened once and fed in chunks. A gallery can hold
// thousands of images, and every source descriptor has to stay open until its
// entry is written -- on a share that is a pipe with a worker thread behind it,
// so opening them all up front exhausts threads and descriptors. The caller
// therefore opens a bounded chunk, appends it, closes it, and repeats.
//
// One per open, like `archive_handle`: a conversion writes one archive while a
// download finishing can be writing another, and a single slot made the second
// one fail with "an archive is already being written" -- which reads as the
// gallery being broken rather than as a refusal.
typedef struct {
    uint64_t id;
    struct archive *arc;
    /* One append at a time per writer. libarchive objects are not shared between
     * threads, and two appends on one writer would interleave their entries. */
    pthread_mutex_t lock;
} archive_writer_handle;

#define MAX_ARCHIVE_WRITERS 4
static pthread_mutex_t writers_mutex = PTHREAD_MUTEX_INITIALIZER;
static archive_writer_handle *writers[MAX_ARCHIVE_WRITERS];
static uint64_t next_writer_id = 1;

static archive_writer_handle *writer_get(uint64_t id) {
    archive_writer_handle *found = NULL;
    if (id == 0)
        return NULL;
    pthread_mutex_lock(&writers_mutex);
    for (int i = 0; i < MAX_ARCHIVE_WRITERS; i++) {
        if (writers[i] && writers[i]->id == id) {
            found = writers[i];
            break;
        }
    }
    pthread_mutex_unlock(&writers_mutex);
    return found;
}

static archive_writer_handle *writer_new(struct archive *arc) {
    archive_writer_handle *w = calloc(1, sizeof(archive_writer_handle));
    if (!w)
        return NULL;
    w->id = next_writer_id++;
    w->arc = arc;
    pthread_mutex_init(&w->lock, NULL);
    pthread_mutex_lock(&writers_mutex);
    for (int i = 0; i < MAX_ARCHIVE_WRITERS; i++) {
        if (!writers[i]) {
            writers[i] = w;
            pthread_mutex_unlock(&writers_mutex);
            return w;
        }
    }
    pthread_mutex_unlock(&writers_mutex);
    pthread_mutex_destroy(&w->lock);
    free(w);
    return NULL;
}

/* Takes the writer out of the table. The caller owns `arc` from here. */
static void writer_unregister(archive_writer_handle *w) {
    if (!w)
        return;
    pthread_mutex_lock(&writers_mutex);
    for (int i = 0; i < MAX_ARCHIVE_WRITERS; i++) {
        if (writers[i] == w)
            writers[i] = NULL;
    }
    pthread_mutex_unlock(&writers_mutex);
}

static void writer_free(archive_writer_handle *w) {
    if (!w)
        return;
    writer_unregister(w);
    pthread_mutex_destroy(&w->lock);
    free(w);
}

/// Opens a zip writer over `arc_fd` and returns its id, or 0 when it cannot be
/// opened.
JNIEXPORT jlong JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_archiveWriterOpen(JNIEnv *env, jclass clazz, jint arc_fd) {
    EH_UNUSED(env);
    EH_UNUSED(clazz);
    struct archive *arc = archive_write_new();
    archive_write_set_format_zip(arc);
    archive_write_zip_set_compression_store(arc);
    // libarchive pads the last block of a non-seekable output, which for a
    // share means the file ends up with zeroes after the end-of-central-
    // directory record and is larger than the archive it holds. One byte in
    // the last block turns that off and the result matches a plain file.
    archive_write_set_bytes_in_last_block(arc, 1);
    if (archive_write_open_fd(arc, arc_fd) != ARCHIVE_OK) {
        LOGE("%s%s", "archive open failed: ", archive_error_string(arc));
        archive_write_free(arc);
        return 0;
    }
    archive_writer_handle *w = writer_new(arc);
    if (!w) {
        LOGE("%s", "no room for another archive writer");
        archive_write_free(arc);
        return 0;
    }
    return (jlong) w->id;
}

/// Appends one chunk of entries to the archive opened by archiveWriterOpen.
/// Returns the number of entries written, or -1 when that writer is gone.
JNIEXPORT jint JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_archiveWriterAppend(JNIEnv *env, jclass clazz, jlong writer, jintArray fd_batch, jlongArray sizes, jobjectArray names, jint size) {
    EH_UNUSED(clazz);
    archive_writer_handle *w = writer_get((uint64_t) writer);
    if (!w)
        return -1;
    if (size <= 0)
        return 0;
    pthread_mutex_lock(&w->lock);
    struct archive *arc = w->arc;
    struct stat st;
    char buff[8192];
    jint fdBatch[size];
    jlong sizeBatch[size];
    (*env)->GetIntArrayRegion(env, fd_batch, 0, size, fdBatch);
    (*env)->GetLongArrayRegion(env, sizes, 0, size, sizeBatch);
    int written = 0;
    struct archive_entry *entry = archive_entry_new();
    for (int i = 0; i < size; i++) {
        int fd = fdBatch[i];
        jobject name = (*env)->GetObjectArrayElement(env, names, i);
        const char *cname = (*env)->GetStringUTFChars(env, name, false);
        archive_entry_set_pathname(entry, cname);
        (*env)->ReleaseStringUTFChars(env, name, cname);
        // One local reference per entry would overflow the table on a large
        // gallery; release it as soon as the name has been copied.
        (*env)->DeleteLocalRef(env, name);
        if (sizeBatch[i] >= 0) {
            // A descriptor for a remote file is a pipe, and a pipe's stat reports
            // a FIFO of size 0. libarchive refuses to archive a FIFO at all
            // ("zip format cannot archive named pipes"), which silently produced an
            // empty archive. The caller knows the real length, so use it and skip
            // the stat entirely.
            archive_entry_set_filetype(entry, AE_IFREG);
            archive_entry_set_size(entry, sizeBatch[i]);
        } else {
            fstat(fd, &st);
            archive_entry_copy_stat(entry, &st);
        }
        archive_entry_set_perm(entry, 0644);
        if (archive_write_header(arc, entry) != ARCHIVE_OK) {
            LOGE("%s%s", "archive header failed: ", archive_error_string(arc));
            archive_entry_clear(entry);
            continue;
        }
        ssize_t len;
        // A read that fails is not the end of the entry: the loop used to treat
        // both the same way, so a share that stopped mid-page left a truncated
        // entry behind and the write still counted as done.
        int failed = 0;
        for (;;) {
            len = read(fd, buff, sizeof(buff));
            if (len == 0)
                break;
            if (len < 0) {
                LOGE("%s%d", "read failed on entry ", i);
                failed = 1;
                break;
            }
            if (archive_write_data(arc, buff, (size_t)len) < 0) {
                LOGE("%s%s", "archive data failed: ", archive_error_string(arc));
                failed = 1;
                break;
            }
        }
        int finished = archive_write_finish_entry(arc) == ARCHIVE_OK;
        if (!failed && finished) {
            written++;
        }
        archive_entry_clear(entry);
    }
    archive_entry_free(entry);
    pthread_mutex_unlock(&w->lock);
    return written;
}

/// Closes the archive opened by archiveWriterOpen, writing its central
/// directory. Returns 0 on success, -1 when that writer is gone or the central
/// directory could not be written.
JNIEXPORT jint JNICALL
Java_com_hippo_ehviewer_jni_ArchiveKt_archiveWriterClose(JNIEnv *env, jclass clazz, jlong writer) {
    EH_UNUSED(env);
    EH_UNUSED(clazz);
    archive_writer_handle *w = writer_get((uint64_t) writer);
    if (!w)
        return -1;
    // Out of the table first, so no new caller can reach it while it closes.
    writer_unregister(w);
    pthread_mutex_lock(&w->lock);
    // The central directory and the end-of-central-directory record are written
    // here, and they are what makes the file an archive at all. A share that
    // filled up or dropped during them leaves several gigabytes of entry data
    // that nothing can open, so this failure has to reach the caller: it used to
    // be dropped, which reported a failed export as a finished one.
    int ret = archive_write_close(w->arc);
    if (ret != ARCHIVE_OK) {
        LOGE("%s%s", "archive close failed: ", archive_error_string(w->arc));
    }
    archive_write_free(w->arc);
    w->arc = NULL;
    pthread_mutex_unlock(&w->lock);
    writer_free(w);
    return ret == ARCHIVE_OK ? 0 : -1;
}
