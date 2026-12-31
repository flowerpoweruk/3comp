//! Azahar's compressed dumps (zakuro_fs::z3ds) as CompressedDump.java reads them, so setup's copy
//! of a picked file writes out the plain one. A handle is an Open, Java's to close.

use std::os::fd::FromRawFd;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;

use jni::objects::{JByteArray, JClass};
use jni::sys::{jint, jlong};
use jni::JNIEnv;
use zakuro_fs::z3ds::{self, Z3ds};
use zakuro_fs::{FsError, RomImage};

struct Open {
    dump: Z3ds,
    position: u64,
    buffer: Vec<u8>,
}

/// The file of fd, which is closed here, when it is a compressed dump.
fn open(fd: jint) -> Result<Option<Open>, FsError> {
    // SAFETY: the caller detached the descriptor, so nothing else owns or closes it.
    let file = unsafe { std::fs::File::from_raw_fd(fd) };
    let image = RomImage::from_file(file, PathBuf::from("compressed dump"))?;
    if !z3ds::detect(image.data()) {
        return Ok(None);
    }
    Ok(Some(Open { dump: Z3ds::open(image)?, position: 0, buffer: Vec::new() }))
}

/// Runs what reads the file, with why it failed, or that it panicked, thrown as an IOException.
fn or_throw<T: Default>(env: &mut JNIEnv, run: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> T {
    let result = catch_unwind(AssertUnwindSafe(|| run(env))).unwrap_or_else(|_| Err("The compressed file can't be read.".to_owned()));
    result.unwrap_or_else(|problem| {
        let _ = env.throw_new("java/io/IOException", problem);
        T::default()
    })
}

/// A handle to fd's file, or 0 when it is not a compressed dump.
#[no_mangle]
pub extern "system" fn Java_io_github_zakuro_android_CompressedDump_nativeOpen<'a>(mut env: JNIEnv<'a>, _: JClass<'a>, fd: jint) -> jlong {
    or_throw(&mut env, |_| {
        let dump = open(fd).map_err(|e| e.to_string())?;
        Ok(dump.map_or(0, |dump| Box::into_raw(Box::new(dump)) as jlong))
    })
}

/// The size of the plain dump.
///
/// # Safety
/// handle is one nativeOpen gave and nativeClose has not had.
#[no_mangle]
pub unsafe extern "system" fn Java_io_github_zakuro_android_CompressedDump_nativeSize<'a>(_: JNIEnv<'a>, _: JClass<'a>, handle: jlong) -> jlong {
    // at most 8 GiB (z3ds)
    (*(handle as *const Open)).dump.len() as jlong
}

/// The next bytes of the plain dump into into at offset, at most length: how many, or -1 at its end.
///
/// # Safety
/// handle is one nativeOpen gave and nativeClose has not had, used by one thread at a time.
#[no_mangle]
pub unsafe extern "system" fn Java_io_github_zakuro_android_CompressedDump_nativeRead<'a>(
    mut env: JNIEnv<'a>,
    _: JClass<'a>,
    handle: jlong,
    into: JByteArray<'a>,
    offset: jint,
    length: jint,
) -> jint {
    let open = &mut *(handle as *mut Open);
    or_throw(&mut env, |env| {
        let length = usize::try_from(length).map_err(|_| format!("a read of {length} bytes"))?;
        open.buffer.resize(length, 0);
        let read = open.dump.read_at(open.position, &mut open.buffer).map_err(|e| e.to_string())?;
        if read == 0 && length != 0 {
            return Ok(-1);
        }
        env.set_byte_array_region(&into, offset, bytemuck::cast_slice(&open.buffer[..read])).map_err(|e| e.to_string())?;
        open.position += read as u64;
        Ok(read as jint)
    })
}

/// # Safety
/// handle is one nativeOpen gave, and is not used again.
#[no_mangle]
pub unsafe extern "system" fn Java_io_github_zakuro_android_CompressedDump_nativeClose<'a>(_: JNIEnv<'a>, _: JClass<'a>, handle: jlong) {
    drop(Box::from_raw(handle as *mut Open));
}
