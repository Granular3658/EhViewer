#![cfg(feature = "android")]

use super::jvm::jni_throwing;
use crate::smb::{self, DEFAULT_PORT, Target};
use anyhow::{Context as _, Result, ensure};
use jni::JNIEnv;
use jni::objects::{JByteBuffer, JClass, JObject, JObjectArray, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jbooleanArray, jint, jlong, jlongArray, jobject, jobjectArray};
use jni_fn::jni_fn;

#[allow(clippy::too_many_arguments)]
fn read_target(env: &mut JNIEnv, host: &JString, port: jint, share: &JString, sub: &JString, user: &JString, pass: &JString, domain: &JString) -> Result<Target> {
    let port = if port > 0 { port as u16 } else { DEFAULT_PORT };
    Ok(Target {
        host: env.get_string(host)?.into(),
        port,
        share: env.get_string(share)?.into(),
        sub: env.get_string(sub)?.into(),
        user: env.get_string(user)?.into(),
        pass: env.get_string(pass)?.into(),
        domain: env.get_string(domain)?.into(),
    })
}

/// Entries are marshalled as "1:name" for directories and "0:name" for files:
/// a single array keeps the JNI surface small, and the caller splits on the
/// first colon (names may contain colons, the flag cannot).
fn marshal_entries(env: &mut JNIEnv, entries: Vec<smb::Entry>) -> Result<jobjectArray> {
    let array = env.new_object_array(entries.len() as i32, "java/lang/String", JObject::null())?;
    for (i, entry) in entries.iter().enumerate() {
        let flag = if entry.is_directory { '1' } else { '0' };
        // `<dir>:<size>:<name>`. The size rides along so a caller that needs it
        // does not have to stat every child -- on a gallery of thousands of
        // images that was one round trip each. The name stays last so it may
        // contain anything, colons included.
        let value = env.new_string(format!("{flag}:{}:{}", entry.size, entry.name))?;
        env.set_object_array_element(&array, i as i32, value)?;
    }
    Ok(array.into_raw())
}

fn marshal_strings(env: &mut JNIEnv, values: Vec<String>) -> Result<jobjectArray> {
    let array = env.new_object_array(values.len() as i32, "java/lang/String", JObject::null())?;
    for (i, value) in values.iter().enumerate() {
        let element = env.new_string(value)?;
        env.set_object_array_element(&array, i as i32, element)?;
    }
    Ok(array.into_raw())
}

#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbTest(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) -> jlong {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        Ok(smb::list_dir(&target)?.len() as jlong)
    })
}

/// One host as the caller reads it: the address, the port when the source that
/// found it knew one, a tab, and the name when it has one.
fn host_line(host: crate::wsd::Host) -> String {
    let address = match host.port {
        Some(port) => format!("{}:{port}", host.address),
        None => host.address,
    };
    format!("{address}\t{}", host.name.unwrap_or_default())
}

/// Start a scan of the local network. Returns at once, with nothing to show.
///
/// A scan asks both ways a share announces itself -- WS-Discovery and mDNS --
/// because neither covers every host: a Samba server with `wsdd2` answers the
/// first and a host with avahi answers the second, and a host with neither is
/// not on the network to be found.
///
/// The scan then waits out the windows a responder is allowed to take, which is
/// time a list does not have to spend blank, so it runs on its own threads and
/// the caller reads [`wsdScanPoll`] as answers arrive.
///
/// Takes the address of the interface to listen on. Naming it is what makes the
/// replies arrive on a device with more than one interface: joining the group
/// without one lets the kernel choose, and the choice is not always the
/// interface the answers come back on.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn wsdScanStart(mut env: JNIEnv, _: JClass, interface: JString) -> jboolean {
    jni_throwing(&mut env, |env| {
        let address: String = env.get_string(&interface)?.into();
        // A missing or unparseable interface here is not something to fall back
        // from: choosing silently is the failure mode that reads as "no hosts
        // here" rather than as an error, and it cost several rounds of guessing
        // already. An address that does not parse is a bug worth reporting.
        let interface = if address.is_empty() { None } else { Some(address.parse::<std::net::Ipv4Addr>().with_context(|| format!("{address} is not an IPv4 address"))?) };
        crate::wsd::start(interface);
        Ok(JNI_TRUE)
    })
}

/// What the running scan has so far, one `address` + tab + name per host.
///
/// A host appears as soon as it answers and is named when its name arrives, so
/// the list fills in under the caller's eyes instead of appearing at the end.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn wsdScanPoll(mut env: JNIEnv, _: JClass) -> jobjectArray {
    jni_throwing(&mut env, |env| {
        let (hosts, _) = crate::wsd::poll();
        marshal_strings(env, hosts.into_iter().map(host_line).collect())
    })
}

/// Whether the running scan has finished, whether or not it found anything.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn wsdScanFinished(mut env: JNIEnv, _: JClass) -> jboolean {
    jni_throwing(&mut env, |_| {
        let (_, done) = crate::wsd::poll();
        Ok(if done { JNI_TRUE } else { JNI_FALSE })
    })
}

/// The disk shares a server offers, for a browser that has no share name yet.
///
/// Takes no share, unlike every other entry point here: the caller is asking
/// what shares exist, so it cannot name one.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbShares(mut env: JNIEnv, _: JClass, host: JString, port: jint, user: JString, pass: JString, domain: JString) -> jobjectArray {
    jni_throwing(&mut env, |env| {
        let host: String = env.get_string(&host)?.into();
        let port = if port > 0 { port as u16 } else { smb::DEFAULT_PORT };
        let user: String = env.get_string(&user)?.into();
        let pass: String = env.get_string(&pass)?.into();
        let domain: String = env.get_string(&domain)?.into();
        let shares = smb::list_shares(&host, port, &user, &pass, &domain)?;
        marshal_strings(env, shares)
    })
}

#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbList(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) -> jobjectArray {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        let entries = smb::list_dir(&target)?;
        marshal_entries(env, entries)
    })
}

/// Returns one boolean per name: whether that entry exists in `sub`.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbStatMany(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, names: JObjectArray, user: JString, pass: JString, domain: JString) -> jbooleanArray {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        let count = env.get_array_length(&names)?;
        let mut requested: Vec<String> = Vec::with_capacity(count as usize);
        for index in 0..count {
            let element = env.get_object_array_element(&names, index)?;
            let name: String = env.get_string(&element.into())?.into();
            requested.push(name);
        }
        let found = smb::stat_many(&target, &requested)?;
        let values: Vec<jboolean> = found.into_iter().map(|exists| exists as jboolean).collect();
        let array = env.new_boolean_array(values.len() as jint)?;
        env.set_boolean_array_region(&array, 0, &values)?;
        Ok(array.into_raw())
    })
}

/// Returns [isDirectory, size, lastModifiedMillis].
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbStat(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) -> jlongArray {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        let stat = smb::stat(&target)?;
        let array = env.new_long_array(3)?;
        env.set_long_array_region(&array, 0, &[stat.is_directory as jlong, stat.size as jlong, stat.modified_millis])?;
        Ok(array.into_raw())
    })
}

/// Returns [handle, size]: the size is known at open time, so the caller does
/// not need a second round trip to learn it.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbOpen(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) -> jlongArray {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        let (handle, size) = smb::open(&target)?;
        let array = env.new_long_array(2)?;
        env.set_long_array_region(&array, 0, &[handle as jlong, size as jlong])?;
        Ok(array.into_raw())
    })
}

/// Reads into `buffer` at `buffer_offset` and returns the number of bytes
/// copied, 0 at end of file.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbRead(mut env: JNIEnv, _: JClass, handle: jlong, buffer: JByteBuffer, file_offset: jlong, buffer_offset: jint, len: jint) -> jint {
    jni_throwing(&mut env, |env| {
        ensure!(file_offset >= 0 && buffer_offset >= 0 && len >= 0, "Negative SMB read argument");
        let data = smb::read(handle as u64, file_offset as u64, len as u64)?;
        let capacity = env.get_direct_buffer_capacity(&buffer)?;
        let buffer_offset = buffer_offset as usize;
        ensure!(buffer_offset + data.len() <= capacity, "Buffer too small: {} + {} > {}", buffer_offset, data.len(), capacity);
        let ptr = env.get_direct_buffer_address(&buffer)?;
        unsafe { std::ptr::copy_nonoverlapping(data.as_ptr(), ptr.add(buffer_offset), data.len()) }
        Ok(data.len() as jint)
    })
}

#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbClose(mut env: JNIEnv, _: JClass, handle: jlong) {
    jni_throwing(&mut env, |_| {
        smb::close(handle as u64)?;
        // The handle is gone, so drop its remembered size. Its windows stay:
        // they are keyed by file, so reopening the same archive still hits them.
        #[cfg(feature = "android-26")]
        {
            crate::smb_cache::forget_handle(handle as u64);
        }
        Ok(())
    })
}

#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbInvalidate(mut env: JNIEnv, _: JClass) {
    jni_throwing(&mut env, |_| {
        smb::invalidate();
        Ok(())
    })
}

/// Creates (truncating) the remote file and returns an opaque write handle.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbCreate(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) -> jlong {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        Ok(smb::create(&target)? as jlong)
    })
}

/// Opens the remote file for writing at `offset`, without truncating.
///
/// The positioned sibling of [smbCreate]: a transfer that was cut writes its
/// tail from where the file ends instead of starting the whole archive again.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbCreateAt(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString, offset: jlong) -> jlong {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        ensure!(offset >= 0, "Negative SMB write offset");
        Ok(smb::create_at(&target, offset as u64)? as jlong)
    })
}

/// Writes `len` bytes from the direct buffer into the writer.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbWrite(mut env: JNIEnv, _: JClass, handle: jlong, buffer: JByteBuffer, len: jint) -> jint {
    jni_throwing(&mut env, |env| {
        ensure!(len >= 0, "Negative SMB write length");
        let capacity = env.get_direct_buffer_capacity(&buffer)?;
        let len = len as usize;
        ensure!(len <= capacity, "Buffer too small: {len} > {capacity}");
        let ptr = env.get_direct_buffer_address(&buffer)?;
        // SAFETY: `get_direct_buffer_address` errors on a null pointer, the
        // caller's direct buffer outlives the call, and the slice is only read.
        let data = unsafe { std::slice::from_raw_parts(ptr, len) };
        smb::write(handle as u64, data)?;
        Ok(len as jint)
    })
}

/// Flushes and closes the writer, returning the total bytes written.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbWriteClose(mut env: JNIEnv, _: JClass, handle: jlong) -> jlong {
    jni_throwing(&mut env, |_| Ok(smb::write_close(handle as u64)? as jlong))
}

/// Creates a directory on the share.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbMkdir(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        smb::mkdir(&target)?;
        Ok(())
    })
}

/// Deletes a file or (empty) directory on the share.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbDelete(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        smb::delete(&target)?;
        Ok(())
    })
}

/// Renames `sub` to `toSub` within the same share.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbRename(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString, toSub: JString) {
    jni_throwing(&mut env, |env| {
        let target = read_target(env, &host, port, &share, &sub, &user, &pass, &domain)?;
        let to_sub = env.get_string(&toSub)?.to_string_lossy().into_owned();
        smb::rename(&target, &to_sub)?;
        Ok(())
    })
}

/// Returns `[ptr, size, key]` for an in-memory cache of the file, or
/// `[0, 0, 0]` on failure (the caller falls back to the streaming pipe). The
/// caller reads `size` bytes at `ptr` and must call `smbRelease(key)` once done.
///
/// Zero is the failure marker because a real address is never zero -- and the
/// marker must not be a negative number, since a valid 64-bit address can have
/// its top bit set and read back as a negative `jlong`.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbReadAll(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString, user: JString, pass: JString, domain: JString) -> jlongArray {
    let array = match env.new_long_array(3) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    let mut out = [0i64, 0, 0];
    #[cfg(feature = "android-26")]
    {
        match read_target(&mut env, &host, port, &share, &sub, &user, &pass, &domain) {
            Ok(target) => match crate::smb_cache::read_all(&target) {
                Ok((ptr, size, key)) => out = [ptr as i64, size as i64, key as i64],
                Err(e) => log::warn!(target: "smb_cache", "smbReadAll failed for {}: {e:#}", target.sub),
            },
            Err(e) => log::warn!(target: "smb_cache", "smbReadAll bad target: {e:#}"),
        }
    }
    let _ = env.set_long_array_region(&array, 0, &out);
    array.into_raw()
}

/// Release a reference obtained from `smbReadAll`.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbRelease(mut env: JNIEnv, _: JClass, key: jlong) {
    let _ = &mut env;
    #[cfg(feature = "android-26")]
    {
        crate::smb_cache::release(key as u64);
    }
}

/// Configure the SMB in-memory cache cap, in MiB.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbSetCacheLimitMb(mut env: JNIEnv, _: JClass, mb: jint) {
    let _ = &mut env;
    #[cfg(feature = "android-26")]
    {
        crate::smb_cache::set_cache_limit_mb(mb as u64);
    }
}

/// How far past the reader the next windows are fetched, in mebibytes.
///
/// Only the cached reader has windows to fetch ahead into, so a build without
/// the cache has nothing to set.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbSetReadaheadMb(mut env: JNIEnv, _: JClass, mb: jint) {
    let _ = &mut env;
    #[cfg(feature = "android-26")]
    {
        crate::smb_cache::set_readahead_mb(mb.max(0) as u64);
    }
}

/// Drop everything the SMB cache is holding.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbClearCache(mut env: JNIEnv, _: JClass) {
    let _ = &mut env;
    #[cfg(feature = "android-26")]
    {
        crate::smb_cache::clear();
    }
}

/// Drop what the cache holds for one path on a share, and nothing else: the
/// file itself, or everything under it when the path names a folder.
///
/// What closing a gallery releases. Dropping the whole budget instead would
/// take a conversion's read-through windows with it -- the pair is possible,
/// since a conversion keeps running after the list is left.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbForgetPath(mut env: JNIEnv, _: JClass, host: JString, port: jint, share: JString, sub: JString) {
    jni_throwing(&mut env, |env| {
        #[cfg(feature = "android-26")]
        {
            let host: String = env.get_string(&host)?.into();
            let share: String = env.get_string(&share)?.into();
            let sub: String = env.get_string(&sub)?.into();
            let port = if port > 0 { port as u16 } else { DEFAULT_PORT };
            crate::smb_cache::forget_path(&host, port, &share, &sub);
        }
        #[cfg(not(feature = "android-26"))]
        let _ = (env, host, port, share, sub);
        Ok(())
    })
}

/// Wrap a cache region in a direct `ByteBuffer`, with no copy.
///
/// The region is a private allocation, so its address stays put for as long as
/// the caller holds a pin on it. That makes the pin the whole lifetime: no
/// `munmap` and no cleaner, just `smbRelease` when the decoder is done. Returns
/// null on failure.
#[jni_fn("com.hippo.ehviewer.jni.SmbKt")]
pub fn smbDirectBuffer(mut env: JNIEnv, _: JClass, ptr: jlong, size: jlong) -> jobject {
    if ptr == 0 || size <= 0 {
        return std::ptr::null_mut();
    }
    let buf = unsafe { env.new_direct_byte_buffer(ptr as *mut u8, size as usize) };
    match buf {
        Ok(buf) => buf.into_raw(),
        Err(e) => {
            log::error!(target: "smb_cache", "smbDirectBuffer: new_direct_byte_buffer failed: {e:#}");
            std::ptr::null_mut()
        }
    }
}
