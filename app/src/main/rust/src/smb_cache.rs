//! In-memory cache for SMB file contents, handed to the JVM as direct
//! `ByteBuffer`s over a native allocation.
//!
//! A remote SMB file is fetched once into a `malloc`'d region and wrapped with
//! `NewDirectByteBuffer`, so the decode layer reads the bytes with no copy and
//! no file descriptor anywhere in the path. This used to be a `memfd_create(2)`
//! region, because the content provider could only offer a descriptor and the
//! animated-WebP decoder needed something `mmap`-able. Now the reader asks for
//! the bytes directly, and the provider streams images through a pipe, so
//! nothing on either path needs a descriptor -- which is what lets the whole
//! memfd apparatus go:
//!
//! * no `ftruncate`, and so no need for a size `fstat` can report;
//! * no seals, and so no 4.4 fallback for `F_SEAL_FUTURE_WRITE`;
//! * no `open("/proc/self/fd/N")` versus `dup` choice, since no descriptor is
//!   handed out and no file position is shared;
//! * no SIGBUS guard, because a private allocation is never truncated
//!   underneath its readers.
//!
//! The allocation address is stable for the region's whole life: it is one
//! `malloc` block, so moving the [`Region`] around a `HashMap` never moves the
//! bytes a consumer is reading.
//!
//! Regions are reference-counted. Every consumer that takes one bumps `pins`;
//! only regions with `pins == 0` may be evicted. That guarantees a region
//! libwebp is still decoding lazily from is never freed underneath it -- the
//! consumer releases it (which drops `pins`) only after it has called
//! `dispose()`.

#![cfg(feature = "android-26")]

use crate::smb::{self, Target};
use anyhow::{Result, anyhow, ensure};
use std::collections::HashMap;
use std::ptr::NonNull;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

/// (host, port, share, sub, user, domain, pass, size) — `size` is part of the
/// key so a changed file is re-fetched rather than served stale.
type Key = (String, u16, String, String, String, String, String, u64);

/// One file's bytes, in a single private allocation.
struct Region {
    ptr: NonNull<u8>,
    len: usize,
}

impl Region {
    fn alloc(len: usize) -> Result<Self> {
        // SAFETY: plain calloc; a null return is handled below. Zeroing is what
        // the memfd's `ftruncate` used to give us: a file that turns out shorter
        // than its stat reported then leaves zeros past the bytes read, not
        // whatever the allocator had there.
        let ptr = unsafe { libc::calloc(1, len) } as *mut u8;
        let ptr = NonNull::new(ptr).ok_or_else(|| anyhow!("cannot allocate {len} bytes for the SMB cache"))?;
        Ok(Self { ptr, len })
    }

    fn as_slice_mut(&mut self) -> &mut [u8] {
        // SAFETY: `ptr` is a live allocation of `len` bytes that this region
        // owns exclusively, and `&mut self` makes the borrow exclusive.
        unsafe { std::slice::from_raw_parts_mut(self.ptr.as_ptr(), self.len) }
    }

    fn as_ptr(&self) -> *const u8 {
        self.ptr.as_ptr()
    }
}

// SAFETY: a region's bytes are written exactly once, in `read_all`, before the
// region is inserted into the cache; nothing writes them again. Afterwards they
// are only read, by consumers that hold a pin, and freed only once no pin
// remains. What crosses the thread boundary is the allocation, not any state
// tied to the thread that filled it, so sharing it is as safe as the allocation
// itself.
unsafe impl Send for Region {}

impl Drop for Region {
    fn drop(&mut self) {
        // SAFETY: `ptr` came from `libc::malloc` and is freed exactly once here.
        unsafe { libc::free(self.ptr.as_ptr() as *mut libc::c_void) };
    }
}

struct Entry {
    key: Key,
    region: Region,
    size: u64,
    pins: u32,
    /// Second-chance bit, set when the region is read (a cache hit) or when a
    /// consumer releases it, and cleared when the eviction hand gives it a
    /// reprieve. A region inserted by a one-way scan starts with the bit clear,
    /// so the scan is evicted before the pages the user was actually reading.
    accessed: bool,
}

/// A window of a remote file, kept for the archive reader.
///
/// Keyed by file identity -- target plus size -- rather than by handle, so
/// closing and reopening the same archive keeps hitting it. Nothing holds a
/// window across a call: it is only ever copied out under the cache lock, never
/// handed out as a descriptor, so windows carry no pin count, unlike the
/// whole-file regions.
struct Window {
    key: Key,
    index: u64,
    bytes: Arc<[u8]>,
    accessed: bool,
}

struct Cache {
    by_id: HashMap<u64, Entry>,
    by_key: HashMap<Key, u64>,
    /// (file identity, window index) -> id, for the archive reader's windows.
    windows: HashMap<(Key, u64), u64>,
    window_by_id: HashMap<u64, Window>,
    /// Size per open handle, resolved once so a window can be keyed by file.
    sizes: HashMap<u64, u64>,
    /// Where the reader has stopped in a file, and what is to be fetched next.
    readahead: HashMap<Key, Readahead>,
    lru: Vec<u64>,
    total: u64,
}

static CACHE: OnceLock<Mutex<Cache>> = OnceLock::new();
static NEXT_ID: AtomicU64 = AtomicU64::new(1);

fn cache() -> &'static Mutex<Cache> {
    CACHE.get_or_init(|| {
        Mutex::new(Cache {
            by_id: HashMap::new(),
            by_key: HashMap::new(),
            windows: HashMap::new(),
            window_by_id: HashMap::new(),
            sizes: HashMap::new(),
            readahead: HashMap::new(),
            lru: Vec::new(),
            total: 0,
        })
    })
}

/// Cap on the unpinned (evictable) tail, in bytes. Configurable at runtime via
/// [`set_cache_limit_mb`] so the user can trade RAM for cache hits. The reader's
/// page cache bounds how many regions are simultaneously pinned, so this only
/// needs to bound the leftover history of pages you have already scrolled past.
static MAX_BYTES: AtomicU64 = AtomicU64::new(256 * 1024 * 1024);

/// Set the evictable cap in mebibytes. Called once at startup (and on change)
/// from Kotlin with the user's SMB memory-cache preference.
pub fn set_cache_limit_mb(mb: u64) {
    let bytes = mb.saturating_mul(1024 * 1024);
    MAX_BYTES.store(bytes, Ordering::Relaxed);
}

/// How far past the reader the next windows are fetched, in bytes. Zero is off.
///
/// A window is one round trip, and on a wide-area link that round trip is the
/// whole of the wait for a page: the bytes are already compressed, so nothing
/// but the wire stands between the reader and the image. Fetching the windows
/// after the one the reader asked for moves that wait off the next page turn,
/// which is the only place it can be hidden.
static READAHEAD_BYTES: AtomicU64 = AtomicU64::new(0);

/// Set the readahead window in mebibytes. Zero turns it off.
pub fn set_readahead_mb(mb: u64) {
    READAHEAD_BYTES.store(mb.saturating_mul(1024 * 1024), Ordering::Relaxed);
}

/// A file the reader has stopped in, and how much of it is to be fetched next.
struct Readahead {
    /// The file's own target, so the fetch can open a handle of its own.
    file: Target,
    /// The window to stop at, exclusive.
    target: u64,
    /// The window the fetch has reached, exclusive. It only goes back when the
    /// reader does: what it has passed is either read already or skipped by a
    /// seek, and a seek that leaves it a whole readahead behind is re-anchored
    /// in [`maybe_readahead`] rather than left pointing at windows nobody wants.
    upto: u64,
    /// When the reader last touched the file; a fetch waits for it to go quiet.
    idle_since: Instant,
    /// Whether the fetch holds this file right now.
    running: bool,
}

/// How long the reader has to be quiet before the next windows are fetched.
///
/// A fetch started while the reader is still walking the file races it window
/// for window: both miss the same one, both request it, and one of the two round
/// trips is wasted. Waiting for the walk to end costs nothing -- the bytes are
/// for the page after this one -- and it is what keeps a burst of block reads
/// from starting a fetch the read itself is about to make redundant.
const READAHEAD_QUIET: Duration = Duration::from_millis(150);

/// How often a quiet file is looked at.
const READAHEAD_TICK: Duration = Duration::from_millis(50);

/// Record where the reader got to, and let the fetcher pick the file up once it
/// goes quiet.
fn maybe_readahead(handle: u64, key: &Key, end_offset: u64) {
    // Half the cache at most: a readahead that fills it would only evict the
    // pages the reader has just read, and going back to them would then cost the
    // round trips this is meant to save.
    let bytes = READAHEAD_BYTES.load(Ordering::Relaxed).min(MAX_BYTES.load(Ordering::Relaxed) / 2);
    if bytes == 0 {
        return;
    }
    let size = key.7;
    let first = end_offset.div_ceil(WINDOW);
    let span = (bytes / WINDOW).max(1);
    let last = size.div_ceil(WINDOW).min(first.saturating_add(span));
    let mut guard = cache().lock().unwrap();
    if let Some(state) = guard.readahead.get_mut(key) {
        if state.upto > last {
            // The reader has fallen behind the fetch by more than the readahead
            // it is entitled to: it jumped back, or reopened a file it had
            // already read to the end. The frontier then points at windows it
            // has left -- and since `upto` has caught up with `target`, the
            // fetcher would never be woken for this file again, leaving every
            // window of the rest of it one round trip. Re-anchor instead.
            //
            // A small backward seek lands here too, and costs nothing: the
            // windows it returns to are usually still cached, so the refetch
            // that follows hits them rather than the share.
            state.upto = first;
            state.target = last;
            state.idle_since = Instant::now();
            return;
        }
        // A seek may have jumped past what was fetched: what it skipped is not
        // worth reading, so the fetch continues from where the reader is.
        if state.upto < first {
            state.upto = first;
        }
        if state.target < last {
            state.target = last;
        }
        state.idle_since = Instant::now();
        return;
    }
    if last <= first {
        return;
    }
    let Some(file) = smb::target_of(handle) else { return };
    guard.readahead.insert(key.clone(), Readahead { file, target: last, upto: first, idle_since: Instant::now(), running: false });
    drop(guard);
    start_fetcher();
}

fn start_fetcher() {
    static FETCHER: OnceLock<()> = OnceLock::new();
    FETCHER.get_or_init(|| {
        if let Err(err) = thread::Builder::new().name("smb-readahead".to_owned()).spawn(fetch_loop) {
            log::warn!(target: "smb_cache", "cannot start the readahead thread: {err}");
        }
    });
}

fn fetch_loop() {
    loop {
        thread::sleep(READAHEAD_TICK);
        let job = {
            let mut guard = cache().lock().unwrap();
            let now = Instant::now();
            let mut job = None;
            for (key, state) in guard.readahead.iter_mut() {
                if !state.running && state.upto < state.target && now.duration_since(state.idle_since) >= READAHEAD_QUIET {
                    state.running = true;
                    job = Some((key.clone(), state.file.clone()));
                    break;
                }
            }
            job
        };
        let Some((key, file)) = job else { continue };
        fetch(&key, &file);
        if let Some(state) = cache().lock().unwrap().readahead.get_mut(&key) {
            state.running = false;
        }
    }
}

/// Fetch the windows the reader has not reached yet, on a handle of its own.
///
/// Reads on a handle are serialised, so the fetch cannot borrow the reader's: a
/// window queued behind the page the reader is waiting for would cost more than
/// the one it saves. A second handle to the same file is cheap -- the session and
/// the tree are already open -- and it is what lets the two go at once.
fn fetch(key: &Key, file: &Target) {
    let Ok((handle, _)) = smb::open(file) else { return };
    loop {
        let (from, to) = match cache().lock().unwrap().readahead.get(key) {
            Some(state) if state.upto < state.target => (state.upto, state.target),
            _ => (0, 0),
        };
        if from >= to {
            break;
        }
        let mut stop = false;
        for index in from..to {
            // An empty window is the end of the file and an error means the
            // share is not answering; either way this burst is over.
            match window(key, handle, index) {
                Ok(bytes) if !bytes.is_empty() => {}
                _ => {
                    stop = true;
                    break;
                }
            }
            if let Some(state) = cache().lock().unwrap().readahead.get_mut(key) {
                state.upto = state.upto.max(index + 1);
            }
        }
        if stop {
            if let Some(state) = cache().lock().unwrap().readahead.get_mut(key) {
                state.upto = state.target;
            }
            break;
        }
    }
    let _ = smb::close(handle);
}

/// Move `id` to the newest end of the eviction list.
fn bump(lru: &mut Vec<u64>, id: u64) {
    if let Some(pos) = lru.iter().position(|&x| x == id) {
        lru.remove(pos);
    }
    lru.push(id);
}

/// Record that `id` was read just now: set its second-chance bit and make it the
/// newest entry. Called on a cache hit, and on release -- the latter is what
/// aligns this tier with the page cache above it. The page cache drops a page
/// only once the reader has moved past it, so at that moment the region is the
/// most likely one to be wanted again, not the least.
fn touch(cache: &mut Cache, id: u64) {
    if let Some(entry) = cache.by_id.get_mut(&id) {
        entry.accessed = true;
        bump(&mut cache.lru, id);
    }
}

/// Evict entries until `total` is within `MAX_BYTES`.
///
/// Pinned entries are always skipped, so this never reclaims a live mapping.
/// Among the rest it is a CLOCK rather than a plain LRU: the oldest unpinned
/// entry gets one reprieve (moved to the newest end, second-chance bit cleared)
/// before it is actually dropped. A plain LRU is pathological for a long one-way
/// scan -- which is what scrolling quickly through a gallery is -- because every
/// page the user just read is pushed out by the page after it, so scrolling back
/// re-fetches everything. The reprieve keeps the pages that were read more than
/// once (the ones a reversal actually returns to) at the expense of the scan.
/// Each reprieve clears a bit, so the sweep always terminates.
fn evict() {
    let cap = MAX_BYTES.load(Ordering::Relaxed);
    let mut guard = cache().lock().unwrap();
    while guard.total > cap {
        // A window is always evictable; a region only once no consumer holds it.
        let victim = guard.lru.iter().copied().find(|&id| guard.by_id.get(&id).is_some_and(|e| e.pins == 0) || guard.window_by_id.contains_key(&id));
        // Nothing is evictable, so the cap cannot be met -- give up rather than
        // spin. That makes the cap a *soft* limit: `total` is allowed to exceed
        // it, and does whenever more regions are in use than it allows. A reader
        // holds every page it has decoded, so a gallery of large images sits well
        // above a small cap and nothing is wrong: the cap governs only what is
        // kept *beyond* what is in use, which is what makes going back to a page
        // the page cache has already dropped cheaper than reading it again.
        //
        // The pin is what makes this safe. A region is pinned while a consumer
        // holds it -- see the module docs -- so the cap can never take memory
        // from under a decoder, and setting it to zero is a valid choice rather
        // than a way to break playback.
        let Some(id) = victim else { break };
        let reprieved = if let Some(e) = guard.by_id.get_mut(&id) {
            let was_accessed = e.accessed;
            e.accessed = false;
            was_accessed
        } else if let Some(w) = guard.window_by_id.get_mut(&id) {
            let was_accessed = w.accessed;
            w.accessed = false;
            was_accessed
        } else {
            false
        };
        if reprieved {
            bump(&mut guard.lru, id);
            continue;
        }
        if let Some(entry) = guard.by_id.remove(&id) {
            guard.by_key.remove(&entry.key);
            guard.total = guard.total.saturating_sub(entry.size);
            drop(entry); // frees the region
        } else if let Some(window) = guard.window_by_id.remove(&id) {
            guard.windows.remove(&(window.key, window.index));
            guard.total = guard.total.saturating_sub(window.bytes.len() as u64);
        }
        guard.lru.retain(|&x| x != id);
    }
}

/// Window size for the archive reader's read-through cache.
///
/// One window is one round trip, so this is the bandwidth-delay product of the
/// link: 1 Gbit/s is 125 MB/s, and at 3 ms that is ~375 KiB. 512 KiB covers a
/// gigabit LAN with headroom while keeping a seek's first byte quick -- a window
/// is fetched synchronously, so a much larger one trades seek latency for bulk
/// throughput.
const WINDOW: u64 = 512 * 1024;

/// Read `len` bytes at `offset` from an open handle, serving whole windows out
/// of the cache.
///
/// The archive reader walks a file by seeking, and every seek used to throw away
/// the single window the C side kept, so returning to an area cost a fresh round
/// trip. Windows live in the same cache, under the same cap and the same
/// eviction, as the whole-file regions, so an archive pass and a gallery
/// of images cannot each claim the whole budget.
pub fn read_window(handle: u64, offset: u64, len: u64) -> Result<Vec<u8>> {
    if len == 0 {
        return Ok(Vec::new());
    }
    let key = identity(handle)?;
    let end = offset.saturating_add(len);
    let mut out = Vec::with_capacity(len as usize);
    let mut pos = offset;
    while pos < end {
        let index = pos / WINDOW;
        let bytes = window(&key, handle, index)?;
        let from = (pos - index * WINDOW) as usize;
        if from >= bytes.len() {
            break; // end of file
        }
        let take = ((bytes.len() - from) as u64).min(end - pos) as usize;
        out.extend_from_slice(&bytes[from..from + take]);
        pos += take as u64;
    }
    maybe_readahead(handle, &key, end);
    Ok(out)
}

/// The identity a handle's file is cached under: its target plus its size, so a
/// changed file is never served from an older file's windows. The size costs one
/// `stat` per open handle, which is why it is remembered rather than re-read.
fn identity(handle: u64) -> Result<Key> {
    let known = cache().lock().unwrap().sizes.get(&handle).copied();
    let target = smb::target_of(handle).ok_or_else(|| anyhow!("unknown handle {handle}"))?;
    let size = match known {
        Some(size) => size,
        None => {
            let size = smb::stat(&target)?.size;
            cache().lock().unwrap().sizes.insert(handle, size);
            size
        }
    };
    Ok((target.host, target.port, target.share, target.sub, target.user, target.domain, target.pass, size))
}

/// One window, from the cache or from the share. A short result means the offset
/// reached the end of the file, which is how the SMB layer reports EOF.
fn window(key: &Key, handle: u64, index: u64) -> Result<Arc<[u8]>> {
    let offset = index * WINDOW;
    {
        let mut guard = cache().lock().unwrap();
        // Cloning the key for the lookup is a few small allocations against a
        // network round trip, which is what a miss costs.
        let hit = guard.windows.get(&(key.clone(), index)).copied();
        if let Some(id) = hit {
            if let Some(entry) = guard.window_by_id.get_mut(&id) {
                entry.accessed = true;
            }
            bump(&mut guard.lru, id);
            if let Some(entry) = guard.window_by_id.get(&id) {
                return Ok(entry.bytes.clone());
            }
        }
    }
    let fetched: Arc<[u8]> = smb::read(handle, offset, WINDOW)?.into();
    let mut guard = cache().lock().unwrap();
    // Another reader may have filled it while the lock was released; keep one.
    let raced = guard.windows.get(&(key.clone(), index)).copied();
    if let Some(id) = raced {
        bump(&mut guard.lru, id);
        if let Some(entry) = guard.window_by_id.get(&id) {
            return Ok(entry.bytes.clone());
        }
    }
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    guard.total = guard.total.saturating_add(fetched.len() as u64);
    guard.windows.insert((key.clone(), index), id);
    guard.window_by_id.insert(id, Window { key: key.clone(), index, bytes: fetched.clone(), accessed: true });
    guard.lru.push(id);
    drop(guard);
    evict();
    Ok(fetched)
}

/// Read `len` bytes at `offset` without keeping any of them.
///
/// For a one-pass reader. A conversion rewrites a whole archive, so it reads
/// every byte exactly once: a window cached for it is a window nothing will ask
/// for again -- it spends the budget and evicts a page a reader would have hit,
/// and a conversion runs far faster than anyone turns pages, so it would win
/// that contest every time.
///
/// Fetching a window-sized request at a time keeps the round-trip count the
/// cached path had (one per [`WINDOW`]) and inserts nothing.
pub fn read_through(handle: u64, offset: u64, len: u64) -> Result<Vec<u8>> {
    let end = offset.saturating_add(len);
    let mut out = Vec::with_capacity(len as usize);
    let mut pos = offset;
    while pos < end {
        let want = (end - pos).min(WINDOW);
        let chunk = smb::read(handle, pos, want)?;
        if chunk.is_empty() {
            break; // end of file
        }
        pos += chunk.len() as u64;
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

/// Forget a closed handle's resolved size. Its windows stay: they are keyed by
/// file, so reopening the same archive still hits them.
pub fn forget_handle(handle: u64) {
    cache().lock().unwrap().sizes.remove(&handle);
}

/// Drop everything: every region, every window, every remembered size.
///
/// The user can ask for this as a gallery closes, which is what the bitmap cache
/// does. Nothing else reclaims these bytes: a region is a private allocation the
/// kernel can only take back by swapping it out, and already-compressed image
/// data does not compress again there -- so that frees almost nothing while
/// costing CPU.
pub fn clear() {
    let mut guard = cache().lock().unwrap();
    let Cache { by_id, by_key, windows, window_by_id, sizes, readahead, lru, total } = &mut *guard;
    // A pinned region is still being read from. A memfd survived this because
    // the kernel keeps the inode alive while any descriptor refers to it, but a
    // private allocation goes the moment it is freed -- so dropping it here
    // would free the bytes under a decoder. Pinned regions stay, and go when
    // their consumer releases them.
    by_id.retain(|_, entry| entry.pins > 0);
    by_key.retain(|_, id| by_id.contains_key(id));
    // A window is an `Arc<[u8]>`, so a reader that already copied one out holds
    // its own reference and these are safe to drop.
    windows.clear();
    window_by_id.clear();
    sizes.clear();
    readahead.clear();
    lru.retain(|id| by_id.contains_key(id));
    *total = by_id.values().map(|entry| entry.size).sum();
}

/// Drop what the cache holds for one path on a share, and nothing else.
///
/// This is the close-time release. A gallery read exactly the files it showed,
/// so closing it should give back those bytes and no others: the whole-budget
/// [`clear`] is only right when the process is done with the share entirely.
/// While a conversion or a second gallery may be reading a different file, it
/// would throw that reader's cache away too.
///
/// A path that names a directory takes everything under it with it, which is
/// what a gallery of loose images needs: those pages are one file each, and the
/// caller knows the folder, not the set of names it happened to reach.
///
/// Credentials are deliberately not part of the match. The same path is the
/// same file whichever account opened it, and dropping a cached page is always
/// safe -- the worst case is one refetch.
pub fn forget_path(host: &str, port: u16, share: &str, sub: &str) {
    let mut guard = cache().lock().unwrap();
    let prefix = format!("{sub}/");
    let matches = |key: &Key| key.0 == host && key.1 == port && key.2 == share && (key.3 == sub || key.3.starts_with(&prefix));

    let windows: Vec<u64> = guard.window_by_id.iter().filter(|(_, window)| matches(&window.key)).map(|(&id, _)| id).collect();
    for id in &windows {
        if let Some(window) = guard.window_by_id.remove(id) {
            guard.windows.remove(&(window.key.clone(), window.index));
            guard.total = guard.total.saturating_sub(window.bytes.len() as u64);
        }
    }

    // A pinned region is still being decoded from. It goes when its consumer
    // releases it, the same rule `clear` follows.
    let regions: Vec<u64> = guard.by_id.iter().filter(|(_, entry)| matches(&entry.key) && entry.pins == 0).map(|(&id, _)| id).collect();
    for id in &regions {
        if let Some(entry) = guard.by_id.remove(id) {
            guard.by_key.remove(&entry.key);
            guard.total = guard.total.saturating_sub(entry.size);
        }
    }

    if !windows.is_empty() || !regions.is_empty() {
        let dropped: Vec<u64> = windows.into_iter().chain(regions).collect();
        guard.lru.retain(|id| !dropped.contains(id));
    }

    // Nothing more is to be fetched for a path that has been let go: the reader
    // that was walking it has closed.
    guard.readahead.retain(|key, _| !matches(key));
}

/// Fetch a remote file into an in-memory region and return a pointer to its
/// bytes plus a cache key. The caller reads `size` bytes from `ptr`; the region
/// lives on in the cache until `release` is called with the key.
pub fn read_all(target: &Target) -> Result<(*const u8, u64, u64)> {
    let stat = smb::stat(target)?;
    ensure!(!stat.is_directory, "refusing to cache a directory");
    let size = stat.size;
    ensure!(size > 0, "empty file cannot be cached");
    let key: Key = (target.host.clone(), target.port, target.share.clone(), target.sub.clone(), target.user.clone(), target.domain.clone(), target.pass.clone(), size);

    // Fast path: already resident.
    {
        let mut guard = cache().lock().unwrap();
        if let Some(&id) = guard.by_key.get(&key) {
            let ptr = guard.by_id.get(&id).map(|e| e.region.as_ptr()).ok_or_else(|| anyhow!("lost cache entry"))?;
            if let Some(entry) = guard.by_id.get_mut(&id) {
                entry.pins += 1;
            }
            touch(&mut guard, id);
            return Ok((ptr, size, id));
        }
    }

    // Slow path: pull the whole file into a fresh region.
    let (handle, _) = smb::open(target)?;
    let fetched = (|| -> Result<Region> {
        let mut region = Region::alloc(size as usize)?;
        let slice = region.as_slice_mut();
        let mut offset: u64 = 0;
        let chunk = 1024 * 1024u64;
        while offset < size {
            let len = chunk.min(size - offset);
            // A single SMB read can fail transiently (timeout / network blip),
            // especially for large files read in many chunks. Retry a few times
            // before giving up: without this, one transient failure aborts the
            // whole in-memory path and the file drops back to the streaming
            // pipe, which costs a round trip per chunk.
            let mut last_err = None;
            let mut bytes = None;
            for _ in 0..3 {
                match smb::read(handle, offset, len) {
                    Ok(b) => {
                        bytes = Some(b);
                        break;
                    }
                    Err(e) => last_err = Some(e),
                }
            }
            let bytes = match bytes {
                Some(b) => b,
                None => return Err(last_err.unwrap_or_else(|| anyhow!("smb read failed"))),
            };
            if bytes.is_empty() {
                break;
            }
            slice[offset as usize..offset as usize + bytes.len()].copy_from_slice(&bytes);
            offset += bytes.len() as u64;
        }
        Ok(region)
    })();
    // The remote handle must be closed regardless of success or failure.
    let _ = smb::close(handle);
    let region = fetched?;

    let mut guard = cache().lock().unwrap();
    let id = if let Some(&id) = guard.by_key.get(&key) {
        id
    } else {
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        guard.by_id.insert(id, Entry { key: key.clone(), region, size, pins: 0, accessed: false });
        guard.by_key.insert(key.clone(), id);
        guard.lru.push(id);
        guard.total = guard.total.saturating_add(size);
        id
    };
    // Whether we inserted or found a resident region, this consumer holds a
    // reference: bump the pin so the eviction hand cannot reclaim it under us.
    if let Some(entry) = guard.by_id.get_mut(&id) {
        entry.pins += 1;
    }
    let ptr = guard.by_id.get(&id).map(|e| e.region.as_ptr()).ok_or_else(|| anyhow!("lost cache entry"))?;
    touch(&mut guard, id);
    drop(guard);

    evict();

    // The pointer stays valid: the pin taken above keeps `evict` off this
    // region, and a region's address never changes while it is alive.
    Ok((ptr, size, id))
}

/// Drop a consumer's reference to a cached region. Only once `pins` returns to
/// 0 does the region become eligible for eviction.
pub fn release(id: u64) {
    let mut guard = cache().lock().unwrap();
    if let Some(entry) = guard.by_id.get_mut(&id) {
        entry.pins = entry.pins.saturating_sub(1);
    }
    // Refresh recency here, not only on open. A consumer releases a region when
    // it is done with it -- for an animated WebP that is the moment the user
    // scrolls away from the page -- so this is what makes this tier agree with
    // the page cache above it about which page was read most recently. Without
    // it the page the user just left looks like the oldest one in the cache.
    touch(&mut guard, id);
}
