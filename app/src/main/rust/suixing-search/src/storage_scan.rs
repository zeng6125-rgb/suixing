//! Fast native directory tree measurement for `StorageAnalyzer`.
//!
//! Uses `opendir` + `readdir` + `fstatat(..., AT_SYMLINK_NOFOLLOW)` on Unix/Android (skipping
//! symlinks via `d_type` when available and checking directory writability via `faccessat` /
//! canonicalization only on directories, avoiding per-file `realpath()` syscalls when protected
//! paths are present).

use crate::{STATUS_OK, STATUS_PANIC, STATUS_REQUEST_ERROR};
use std::collections::HashSet;
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::slice;

const MAX_PATH_BYTES: usize = 4096;
const MAX_PROTECTED_BYTES: usize = 256 * 1024;
const STATUS_COMPATIBILITY: i32 = 4;

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
struct DirStats {
    bytes: u64,
    files: u64,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
struct CleanableStats {
    cleanable_bytes: u64,
    cleanable_files: u64,
    unremovable_bytes: u64,
    unremovable_files: u64,
}

#[cfg(unix)]
fn is_path_writable(path: &Path) -> bool {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;

    let Ok(c_path) = CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    // SAFETY: `c_path` is a valid NUL-terminated path string.
    unsafe { libc::access(c_path.as_ptr(), libc::W_OK) == 0 }
}

#[cfg(not(unix))]
fn is_path_writable(path: &Path) -> bool {
    fs::metadata(path)
        .map(|m| !m.permissions().readonly())
        .unwrap_or(false)
}

fn canonical_path_of(path: &Path) -> PathBuf {
    fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf())
}

#[cfg(unix)]
struct DirGuard(*mut libc::DIR);

#[cfg(unix)]
impl Drop for DirGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            // SAFETY: `self.0` was returned by `opendir` and closed once on drop.
            unsafe { libc::closedir(self.0) };
        }
    }
}

#[cfg(unix)]
fn open_dir_cpath(path: &Path) -> Option<DirGuard> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let c_path = CString::new(path.as_os_str().as_bytes()).ok()?;
    // SAFETY: `c_path` is a valid NUL-terminated path.
    let raw = unsafe { libc::opendir(c_path.as_ptr()) };
    if raw.is_null() { None } else { Some(DirGuard(raw)) }
}

#[cfg(unix)]
fn measure_path(root: &Path) -> DirStats {
    use std::ffi::CStr;
    use std::os::unix::ffi::OsStrExt;

    let Ok(meta) = fs::symlink_metadata(root) else {
        return DirStats::default();
    };
    if meta.file_type().is_symlink() {
        return DirStats::default();
    }
    if meta.is_file() {
        return DirStats {
            bytes: meta.len(),
            files: 1,
        };
    }
    if !meta.is_dir() {
        return DirStats::default();
    }

    let mut stats = DirStats::default();
    let mut stack: Vec<PathBuf> = Vec::with_capacity(64);
    stack.push(root.to_path_buf());
    while let Some(current) = stack.pop() {
        let Some(dir) = open_dir_cpath(&current) else {
            continue;
        };
        // SAFETY: `dir.0` is a live directory stream.
        let dirfd = unsafe { libc::dirfd(dir.0) };
        if dirfd < 0 {
            continue;
        }
        loop {
            // SAFETY: `dir.0` is exclusively owned by this scan loop.
            let dent = unsafe { libc::readdir(dir.0) };
            if dent.is_null() {
                break;
            }
            // SAFETY: `d_name` is NUL-terminated inside `dirent`.
            let name_cstr = unsafe { CStr::from_ptr((*dent).d_name.as_ptr()) };
            let name_bytes = name_cstr.to_bytes();
            if name_bytes == b"." || name_bytes == b".." {
                continue;
            }
            // SAFETY: `dent` is non-null.
            let d_type = unsafe { (*dent).d_type };
            if d_type == libc::DT_LNK {
                continue;
            }
            if d_type == libc::DT_DIR {
                stack.push(current.join(std::ffi::OsStr::from_bytes(name_bytes)));
                continue;
            }
            if d_type != libc::DT_REG && d_type != libc::DT_UNKNOWN {
                continue;
            }
            let mut st: libc::stat = unsafe { std::mem::zeroed() };
            // SAFETY: `dirfd` and `d_name` are valid; `AT_SYMLINK_NOFOLLOW` matches `symlink_metadata`.
            if unsafe { libc::fstatat(dirfd, (*dent).d_name.as_ptr(), &mut st, libc::AT_SYMLINK_NOFOLLOW) } != 0 {
                continue;
            }
            let fmt = (st.st_mode as u32) & (libc::S_IFMT as u32);
            if fmt == (libc::S_IFLNK as u32) {
                continue;
            }
            if fmt == (libc::S_IFDIR as u32) {
                stack.push(current.join(std::ffi::OsStr::from_bytes(name_bytes)));
            } else if fmt == (libc::S_IFREG as u32) {
                stats.bytes = stats.bytes.saturating_add((st.st_size as i64).max(0) as u64);
                stats.files = stats.files.saturating_add(1);
            }
        }
    }
    stats
}

#[cfg(not(unix))]
fn measure_path(root: &Path) -> DirStats {
    let Ok(meta) = fs::symlink_metadata(root) else {
        return DirStats::default();
    };
    if meta.file_type().is_symlink() {
        return DirStats::default();
    }
    if meta.is_file() {
        return DirStats {
            bytes: meta.len(),
            files: 1,
        };
    }
    if !meta.is_dir() {
        return DirStats::default();
    }

    let mut stats = DirStats::default();
    let mut stack: Vec<PathBuf> = Vec::with_capacity(64);
    stack.push(root.to_path_buf());
    while let Some(current) = stack.pop() {
        let Ok(read_dir) = fs::read_dir(&current) else {
            continue;
        };
        for entry in read_dir {
            let Ok(entry) = entry else {
                continue;
            };
            let child_path = entry.path();
            let Ok(child_meta) = fs::symlink_metadata(&child_path) else {
                continue;
            };
            if child_meta.file_type().is_symlink() {
                continue;
            }
            if child_meta.is_dir() {
                stack.push(child_path);
            } else if child_meta.is_file() {
                stats.bytes = stats.bytes.saturating_add(child_meta.len());
                stats.files = stats.files.saturating_add(1);
            }
        }
    }
    stats
}

fn measure_cleanable_path(
    root: &Path,
    protected: &HashSet<PathBuf>,
    can_use_root: bool,
) -> CleanableStats {
    let Ok(meta) = fs::symlink_metadata(root) else {
        return CleanableStats::default();
    };
    if meta.file_type().is_symlink() {
        return CleanableStats::default();
    }
    let has_protected = !protected.is_empty();
    if meta.is_file() {
        let len = meta.len();
        let is_protected = has_protected && protected.contains(&canonical_path_of(root));
        let parent_writable = can_use_root
            || root.parent().is_some_and(is_path_writable);
        return if !is_protected && parent_writable {
            CleanableStats {
                cleanable_bytes: len,
                cleanable_files: 1,
                unremovable_bytes: 0,
                unremovable_files: 0,
            }
        } else {
            CleanableStats {
                cleanable_bytes: 0,
                cleanable_files: 0,
                unremovable_bytes: len,
                unremovable_files: 1,
            }
        };
    }
    if !meta.is_dir() {
        return CleanableStats::default();
    }

    let mut stats = CleanableStats::default();
    // Canonicalize each traversed directory once so non-symlink children never pay a per-file
    // `realpath()` syscall when checking `protected`.
    let mut stack: Vec<(PathBuf, Option<PathBuf>, bool)> = Vec::with_capacity(64);
    let root_writable = can_use_root || is_path_writable(root);
    let root_canon = if has_protected {
        Some(canonical_path_of(root))
    } else {
        None
    };
    stack.push((root.to_path_buf(), root_canon, root_writable));

    while let Some((current, current_canon, dir_writable)) = stack.pop() {
        #[cfg(unix)]
        {
            use std::ffi::CStr;
            use std::os::unix::ffi::OsStrExt;
            let Some(dir) = open_dir_cpath(&current) else {
                continue;
            };
            let dirfd = unsafe { libc::dirfd(dir.0) };
            if dirfd < 0 {
                continue;
            }
            loop {
                let dent = unsafe { libc::readdir(dir.0) };
                if dent.is_null() {
                    break;
                }
                let name_cstr = unsafe { CStr::from_ptr((*dent).d_name.as_ptr()) };
                let name_bytes = name_cstr.to_bytes();
                if name_bytes == b"." || name_bytes == b".." {
                    continue;
                }
                let d_type = unsafe { (*dent).d_type };
                if d_type == libc::DT_LNK {
                    continue;
                }
                if d_type == libc::DT_DIR {
                    let name_os = std::ffi::OsStr::from_bytes(name_bytes);
                    let child_canon = current_canon.as_ref().map(|c| c.join(name_os));
                    let child_protected = child_canon
                        .as_ref()
                        .is_some_and(|c| protected.contains(c));
                    let child_path = current.join(name_os);
                    let sub_writable = !child_protected
                        && dir_writable
                        && (can_use_root || is_path_writable(&child_path));
                    stack.push((child_path, child_canon, sub_writable));
                    continue;
                }
                if d_type != libc::DT_REG && d_type != libc::DT_UNKNOWN {
                    continue;
                }
                let mut st: libc::stat = unsafe { std::mem::zeroed() };
                if unsafe {
                    libc::fstatat(dirfd, (*dent).d_name.as_ptr(), &mut st, libc::AT_SYMLINK_NOFOLLOW)
                } != 0
                {
                    continue;
                }
                let fmt = (st.st_mode as u32) & (libc::S_IFMT as u32);
                if fmt == (libc::S_IFLNK as u32) {
                    continue;
                }
                let name_os = std::ffi::OsStr::from_bytes(name_bytes);
                let child_canon = current_canon.as_ref().map(|c| c.join(name_os));
                let child_protected = child_canon
                    .as_ref()
                    .is_some_and(|c| protected.contains(c));
                if fmt == (libc::S_IFDIR as u32) {
                    let child_path = current.join(name_os);
                    let sub_writable = !child_protected
                        && dir_writable
                        && (can_use_root || is_path_writable(&child_path));
                    stack.push((child_path, child_canon, sub_writable));
                } else if fmt == (libc::S_IFREG as u32) {
                    let len = (st.st_size as i64).max(0) as u64;
                    if !child_protected && dir_writable {
                        stats.cleanable_bytes = stats.cleanable_bytes.saturating_add(len);
                        stats.cleanable_files = stats.cleanable_files.saturating_add(1);
                    } else {
                        stats.unremovable_bytes = stats.unremovable_bytes.saturating_add(len);
                        stats.unremovable_files = stats.unremovable_files.saturating_add(1);
                    }
                }
            }
        }
        #[cfg(not(unix))]
        {
            let Ok(read_dir) = fs::read_dir(&current) else {
                continue;
            };
            for entry in read_dir {
                let Ok(entry) = entry else {
                    continue;
                };
                let child_path = entry.path();
                let Ok(child_meta) = fs::symlink_metadata(&child_path) else {
                    continue;
                };
                if child_meta.file_type().is_symlink() {
                    continue;
                }
                let child_canon = current_canon.as_ref().map(|c| c.join(entry.file_name()));
                let child_protected = child_canon
                    .as_ref()
                    .is_some_and(|c| protected.contains(c));
                if child_meta.is_dir() {
                    let sub_writable = !child_protected
                        && dir_writable
                        && (can_use_root || is_path_writable(&child_path));
                    stack.push((child_path, child_canon, sub_writable));
                } else if child_meta.is_file() {
                    let len = child_meta.len();
                    if !child_protected && dir_writable {
                        stats.cleanable_bytes = stats.cleanable_bytes.saturating_add(len);
                        stats.cleanable_files = stats.cleanable_files.saturating_add(1);
                    } else {
                        stats.unremovable_bytes = stats.unremovable_bytes.saturating_add(len);
                        stats.unremovable_files = stats.unremovable_files.saturating_add(1);
                    }
                }
            }
        }
    }
    stats
}

fn decode_protected_set(bytes: &[u8]) -> Result<HashSet<PathBuf>, i32> {
    if bytes.is_empty() {
        return Ok(HashSet::new());
    }
    let mut set = HashSet::new();
    let mut at = 0usize;
    while at < bytes.len() {
        if at + 4 > bytes.len() {
            return Err(STATUS_COMPATIBILITY);
        }
        let len = u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap()) as usize;
        at += 4;
        if len == 0 || len > MAX_PATH_BYTES || at + len > bytes.len() {
            return Err(STATUS_COMPATIBILITY);
        }
        let s = std::str::from_utf8(&bytes[at..at + len]).map_err(|_| STATUS_COMPATIBILITY)?;
        at += len;
        if s.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        set.insert(canonical_path_of(Path::new(s)));
    }
    Ok(set)
}

/// # Safety
/// `path_utf8` must point to `path_len` readable UTF-8 bytes and `out_stats` must point to
/// 2 writable `u64` slots (`bytes`, `files`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_storage_measure_path(
    path_utf8: *const u8,
    path_len: usize,
    out_stats: *mut u64,
) -> i32 {
    if out_stats.is_null() || path_utf8.is_null() || path_len == 0 || path_len > MAX_PATH_BYTES {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Caller guarantees `path_len` readable bytes for this synchronous call.
        let raw = unsafe { slice::from_raw_parts(path_utf8, path_len) };
        let path_str = std::str::from_utf8(raw).map_err(|_| STATUS_COMPATIBILITY)?;
        if path_str.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        let stats = measure_path(Path::new(path_str));
        // SAFETY: Caller provides writable 2-element `[u64; 2]` storage.
        let out = unsafe { slice::from_raw_parts_mut(out_stats, 2) };
        out[0] = stats.bytes;
        out[1] = stats.files;
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

/// # Safety
/// `path_utf8` must point to `path_len` readable UTF-8 bytes, `protected_packed` must point to
/// `protected_len` readable bytes when `protected_len > 0`, and `out_stats` must point to
/// 4 writable `u64` slots (`cleanable_bytes`, `cleanable_files`, `unremovable_bytes`, `unremovable_files`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn sx_storage_measure_cleanable(
    path_utf8: *const u8,
    path_len: usize,
    protected_packed: *const u8,
    protected_len: usize,
    can_use_root: u8,
    out_stats: *mut u64,
) -> i32 {
    if out_stats.is_null()
        || path_utf8.is_null()
        || path_len == 0
        || path_len > MAX_PATH_BYTES
        || (protected_len > 0 && protected_packed.is_null())
        || protected_len > MAX_PROTECTED_BYTES
    {
        return STATUS_REQUEST_ERROR;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: Caller guarantees `path_len` readable bytes for this synchronous call.
        let raw = unsafe { slice::from_raw_parts(path_utf8, path_len) };
        let path_str = std::str::from_utf8(raw).map_err(|_| STATUS_COMPATIBILITY)?;
        if path_str.contains('\0') {
            return Err(STATUS_COMPATIBILITY);
        }
        let packed = if protected_len == 0 {
            &[]
        } else {
            // SAFETY: Caller guarantees `protected_len` readable bytes.
            unsafe { slice::from_raw_parts(protected_packed, protected_len) }
        };
        let protected = decode_protected_set(packed)?;
        let stats = measure_cleanable_path(Path::new(path_str), &protected, can_use_root != 0);
        // SAFETY: Caller provides writable 4-element `[u64; 4]` storage.
        let out = unsafe { slice::from_raw_parts_mut(out_stats, 4) };
        out[0] = stats.cleanable_bytes;
        out[1] = stats.cleanable_files;
        out[2] = stats.unremovable_bytes;
        out[3] = stats.unremovable_files;
        Ok(())
    }));
    match result {
        Ok(Ok(())) => STATUS_OK,
        Ok(Err(code)) => code,
        Err(_) => STATUS_PANIC,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sx-storage-scan-{tag}-{nonce}"));
        fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    #[test]
    fn measure_path_counts_nested_regular_files_and_skips_missing() {
        let dir = temp_dir("measure");
        fs::create_dir_all(dir.join("a/b")).unwrap();
        fs::write(dir.join("root.bin"), vec![1u8; 120]).unwrap();
        fs::write(dir.join("a/mid.bin"), vec![2u8; 340]).unwrap();
        fs::write(dir.join("a/b/leaf.bin"), vec![3u8; 540]).unwrap();

        let stats = measure_path(&dir);
        assert_eq!(stats, DirStats { bytes: 1000, files: 3 });
        assert_eq!(measure_path(&dir.join("root.bin")), DirStats { bytes: 120, files: 1 });
        assert_eq!(measure_path(&dir.join("does-not-exist")), DirStats::default());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn measure_cleanable_separates_protected_and_cleanable_files() {
        let dir = temp_dir("cleanable");
        let active = dir.join("running.log");
        let done = dir.join("done.log");
        let empty = dir.join("stale.tmp");
        fs::write(&active, vec![0u8; 1000]).unwrap();
        fs::write(&done, vec![0u8; 800]).unwrap();
        fs::write(&empty, &[]).unwrap();

        let active_str = active.to_str().unwrap();
        let mut packed = Vec::new();
        packed.extend_from_slice(&(active_str.len() as u32).to_le_bytes());
        packed.extend_from_slice(active_str.as_bytes());
        let protected = decode_protected_set(&packed).unwrap();

        let stats = measure_cleanable_path(&dir, &protected, false);
        assert_eq!(
            stats,
            CleanableStats {
                cleanable_bytes: 800,
                cleanable_files: 2,
                unremovable_bytes: 1000,
                unremovable_files: 1,
            }
        );

        let _ = fs::remove_dir_all(&dir);
    }
}
