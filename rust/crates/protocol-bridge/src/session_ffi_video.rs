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
    let open = || {
        let owner = unsafe { owner.as_ref() }?;
        let signal = unsafe { signal.as_ref() }?;
        let bytes = unsafe { checked_bytes(control, len, 48 * 1024) }?;
        let input = serde_json::from_slice::<Input>(bytes).ok()?;
        if !signal.0.load(Ordering::Acquire) || tokio::runtime::Handle::try_current().is_ok() {
            return None;
        }
        let (feed, foreground) = owner.foreground.interactive_permit(input.generation)?;
        let (prepared, lease) = {
            let state = owner.lock_operation_wait(Duration::from_secs(2))?;
            let SessionState::Active(session) = &*state else {
                return None;
            };
            session.prepare_video_stream(input).ok()?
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
            .ok()?;
        let playback = scope.run(
            &runtime,
            signal,
            prepared.open(|| {
                anyhow::ensure!(
                    scope.current() && signal.0.load(Ordering::Acquire),
                    "cancelled"
                );
                Ok(())
            }),
        )?;
        Some(XMVideoStream {
            scope,
            playback,
            runtime,
        })
    };
    open().map_or(std::ptr::null_mut(), |value| Box::into_raw(Box::new(value)))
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
