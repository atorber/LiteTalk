use super::*;
use crate::native_session::video_stream::{Input, Opened, WINDOW};

struct Scope {
    owner: Arc<AtomicBool>,
    feed: Arc<AtomicBool>,
    foreground: Arc<AtomicBool>,
    lease: wechat_protocol::AccountLease,
}

impl Scope {
    fn current(&self) -> bool {
        self.owner.load(Ordering::Acquire)
            && self.feed.load(Ordering::Acquire)
            && self.foreground.load(Ordering::Acquire)
            && self.lease.current()
    }

    fn run<T>(
        &self,
        runtime: &tokio::runtime::Runtime,
        signal: &XMFileTransfer,
        work: impl std::future::Future<Output = anyhow::Result<T>>,
    ) -> Option<T> {
        let current = || self.current() && signal.0.load(Ordering::Acquire);
        if !current() || tokio::runtime::Handle::try_current().is_ok() {
            return None;
        }
        let result = runtime.block_on(async {
            tokio::select! {
                biased;
                _ = async {
                    while current() { tokio::time::sleep(Duration::from_millis(50)).await; }
                } => None,
                value = tokio::time::timeout(Duration::from_secs(45), work) => value.ok()?.ok(),
            }
        });
        result.filter(|_| current())
    }
}

/// Owned by one Swift player. Never retains a borrowed session or transfer pointer.
pub struct XMVideoStream {
    scope: Scope,
    playback: Opened,
    runtime: tokio::runtime::Runtime,
}

fn sanitize_stream_error(stage: &str, err: &anyhow::Error) -> String {
    let raw = if wechat_protocol::media::RangeUnsupported::find(err).is_some() {
        "range_unsupported".to_owned()
    } else if let Some(failure) = wechat_protocol::media::CdnDownloadFailure::find(err) {
        format!("cdn_failure_{}", failure.cause.as_str())
    } else if wechat_protocol::is_session_rejected(err) {
        "session_rejected".to_owned()
    } else if let Some(sr) = wechat_protocol::ServiceRejected::find(err) {
        format!("service_rejected_{}", sr.code)
    } else if let Some(status) = wechat_protocol::CdnHttpStatus::find(err) {
        format!("cdn_http_{}", status.status)
    } else {
        let msg = err.to_string();
        if msg.contains("http://") || msg.contains("https://") {
            "transport_error".to_owned()
        } else {
            msg.chars().take(120).collect()
        }
    };
    format!("{stage}: {raw}")
}

fn write_error(err_buf: *mut u8, err_cap: usize, err_len: *mut usize, msg: &str) {
    if !err_len.is_null() {
        unsafe { *err_len = 0 };
    }
    if err_buf.is_null() || err_cap == 0 {
        return;
    }
    let bytes = msg.as_bytes();
    let n = bytes.len().min(err_cap);
    unsafe {
        std::ptr::copy_nonoverlapping(bytes.as_ptr(), err_buf, n);
        if !err_len.is_null() {
            *err_len = n;
        }
    }
}

/// # Safety
/// Inputs are live and readable until this call returns. The returned stream must
/// be freed once after its last use; no data pointer is retained.
#[no_mangle]
pub unsafe extern "C" fn xm_session_open_video_stream(
    owner: *const XMNativeSession,
    control: *const u8,
    len: usize,
    signal: *const XMFileTransfer,
) -> *mut XMVideoStream {
    unsafe {
        xm_session_open_video_stream_detail(
            owner,
            control,
            len,
            signal,
            std::ptr::null_mut(),
            0,
            std::ptr::null_mut(),
        )
    }
}

/// # Safety
/// Inputs are live and readable until this call returns. When non-null, `err_buf`
/// must hold `err_cap` writable bytes and `err_len` receives the byte count written.
#[no_mangle]
pub unsafe extern "C" fn xm_session_open_video_stream_detail(
    owner: *const XMNativeSession,
    control: *const u8,
    len: usize,
    signal: *const XMFileTransfer,
    err_buf: *mut u8,
    err_cap: usize,
    err_len: *mut usize,
) -> *mut XMVideoStream {
    let open = || -> Result<XMVideoStream, String> {
        let owner = unsafe { owner.as_ref() }.ok_or_else(|| "session: missing".to_owned())?;
        let signal = unsafe { signal.as_ref() }.ok_or_else(|| "signal: missing".to_owned())?;
        let bytes = unsafe { checked_bytes(control, len, 48 * 1024) }
            .ok_or_else(|| "control: invalid".to_owned())?;
        let input =
            serde_json::from_slice::<Input>(bytes).map_err(|_| "control: decode".to_owned())?;
        if !signal.0.load(Ordering::Acquire) || tokio::runtime::Handle::try_current().is_ok() {
            return Err("scope: cancelled".to_owned());
        }
        let (feed, foreground) = owner
            .foreground
            .interactive_permit(input.generation)
            .ok_or_else(|| "scope: not_foreground".to_owned())?;
        let (prepared, lease) = {
            let state = owner
                .lock_operation_wait(Duration::from_secs(2))
                .ok_or_else(|| "session: busy".to_owned())?;
            let SessionState::Active(session) = &*state else {
                return Err("session: inactive".to_owned());
            };
            session
                .prepare_video_stream(input)
                .map_err(|e| sanitize_stream_error("prepare", &e))?
        };
        let scope = Scope {
            owner: owner.allowed.clone(),
            feed,
            foreground,
            lease,
        };
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| "runtime: unavailable".to_owned())?;
        let current = || scope.current() && signal.0.load(Ordering::Acquire);
        let work = prepared.open(|| {
            anyhow::ensure!(
                scope.current() && signal.0.load(Ordering::Acquire),
                "cancelled"
            );
            Ok(())
        });
        let playback = runtime.block_on(async {
            tokio::select! {
                biased;
                _ = async {
                    while current() { tokio::time::sleep(Duration::from_millis(50)).await; }
                } => Err("scope: cancelled".to_owned()),
                value = tokio::time::timeout(Duration::from_secs(45), work) => match value {
                    Ok(Ok(opened)) => Ok(opened),
                    Ok(Err(err)) => Err(sanitize_stream_error("probe", &err)),
                    Err(_) => Err("probe: timeout".to_owned()),
                },
            }
        })?;
        if !current() {
            return Err("scope: cancelled".to_owned());
        }
        Ok(XMVideoStream {
            scope,
            playback,
            runtime,
        })
    };
    match open() {
        Ok(value) => Box::into_raw(Box::new(value)),
        Err(detail) => {
            write_error(err_buf, err_cap, err_len, &detail);
            std::ptr::null_mut()
        }
    }
}

/// # Safety
/// The stream must be null or live for this call. Returns 0 for MP4, 1 for MOV.
#[no_mangle]
pub unsafe extern "C" fn xm_video_stream_format(stream: *const XMVideoStream) -> u8 {
    unsafe { stream.as_ref() }.map_or(0, |s| s.playback.format as u8)
}

/// # Safety
/// The stream must be null or live for this call. Zero also means revoked.
#[no_mangle]
pub unsafe extern "C" fn xm_video_stream_length(stream: *const XMVideoStream) -> u64 {
    unsafe { stream.as_ref() }
        .filter(|s| s.scope.current())
        .map_or(0, |s| s.playback.length)
}

/// # Safety
/// Keep stream and signal live for the call. The exclusive output buffer must
/// hold len bytes. Reads are serialized by the owner. No partial output on error.
#[no_mangle]
pub unsafe extern "C" fn xm_video_stream_read(
    stream: *const XMVideoStream,
    offset: u64,
    output: *mut u8,
    len: usize,
    signal: *const XMFileTransfer,
) -> usize {
    let (Some(stream), Some(signal)) = (unsafe { stream.as_ref() }, unsafe { signal.as_ref() })
    else {
        return 0;
    };
    if output.is_null() || !(1..=WINDOW).contains(&len) {
        return 0;
    }
    let Some(bytes) = stream.scope.run(
        &stream.runtime,
        signal,
        stream.playback.read(offset, len, || {
            anyhow::ensure!(
                stream.scope.current() && signal.0.load(Ordering::Acquire),
                "cancelled"
            );
            Ok(())
        }),
    ) else {
        return 0;
    };
    if bytes.len() != len {
        return 0;
    }
    unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), output, len) };
    len
}

/// # Safety
/// Consume the returned handle exactly once with no outstanding reads.
#[no_mangle]
pub unsafe extern "C" fn xm_video_stream_free(stream: *mut XMVideoStream) {
    if !stream.is_null() {
        drop(unsafe { Box::from_raw(stream) });
    }
}
