//! Keep the already loaded files (including subpackages) when a scene return
//! requires a fresh transport. No global registry, disk ticket or second launch.
use super::{checked_bytes, SessionState, XMNativeSession};
use std::{collections::HashMap, ptr, sync::Mutex};
use wechat_ext_miniprogram::MiniProgramSession;

const RETRY: u8 = 0;
const ATTACHED: u8 = 1;
const INVALID: u8 = 2;

pub struct XMMiniProgramPackage {
    installation: [u8; 16],
    cache_dir: Option<String>,
    saved: Mutex<Option<MiniProgramSession>>,
}

impl XMMiniProgramPackage {
    fn take(
        installation: [u8; 16],
        cache_dir: Option<String>,
        entries: &mut HashMap<String, MiniProgramSession>,
        id: &str,
    ) -> Option<Self> {
        let mut saved = entries.remove(id)?;
        if id.is_empty()
            || saved.session_id != id
            || saved
                .launch
                .account_username
                .as_deref()
                .unwrap_or("")
                .is_empty()
            || saved.launch.app_id.is_empty()
            || saved.launch.app_id != saved.package.app_id
            || saved.launch.app_id != saved.metadata.app_id
            || saved.launch.is_built_in_demo
        {
            return None;
        }
        // A prior consent, token or pending phone-number response is never transferable.
        saved.pending_phone_auth = None;
        Some(Self {
            installation,
            cache_dir,
            saved: Mutex::new(Some(saved)),
        })
    }

    fn attach(
        &self,
        installation: Option<[u8; 16]>,
        account: &str,
        entries: &mut HashMap<String, MiniProgramSession>,
    ) -> u8 {
        let Ok(mut saved) = self.saved.lock() else {
            return INVALID;
        };
        let Some(item) = saved.as_ref() else {
            return INVALID;
        };
        if installation != Some(self.installation)
            || account.is_empty()
            || item.launch.account_username.as_deref() != Some(account)
            || entries.contains_key(&item.session_id)
            || entries.len() >= 16
        {
            return INVALID;
        }
        let id = item.session_id.clone();
        let Some(item) = saved.take() else {
            return INVALID;
        };
        entries.insert(id, item);
        ATTACHED
    }
}

/// # Safety
/// Keep the revoked session and UTF-8 ID alive through this call. The returned
/// handle is owned by the caller and must be freed once, even if never resumed.
#[no_mangle]
pub unsafe extern "C" fn xm_session_take_miniprogram(
    handle: *const XMNativeSession,
    id: *const u8,
    len: usize,
) -> *mut XMMiniProgramPackage {
    let owner = unsafe { handle.as_ref() };
    let id = unsafe { checked_bytes(id, len, 512) }.and_then(|v| std::str::from_utf8(v).ok());
    let take = || {
        let owner = owner.filter(|o| !o.is_allowed())?;
        let installation = owner.installation?;
        let state = owner.state.lock().ok()?;
        let SessionState::Active(active) = &*state else {
            return None;
        };
        let cache = active
            .resolve_miniprogram_cache(None)
            .and_then(|cache| cache.root().to_str().map(str::to_owned));
        let sessions = active.miniprogram_sessions_handle();
        let mut entries = sessions.blocking_lock();
        XMMiniProgramPackage::take(installation, cache, &mut entries, id?)
    };
    if tokio::runtime::Handle::try_current().is_ok() {
        return ptr::null_mut();
    }
    take().map_or(ptr::null_mut(), |p| Box::into_raw(Box::new(p)))
}

/// # Safety
/// Keep both handles live through this call. The saved package is consumed on
/// success only. It cannot authorize a request or renew an expired login.
#[no_mangle]
pub unsafe extern "C" fn xm_session_restore_miniprogram(
    handle: *const XMNativeSession,
    generation: u64,
    package: *const XMMiniProgramPackage,
) -> u8 {
    let (Some(owner), Some(package)) = (unsafe { handle.as_ref() }, unsafe { package.as_ref() })
    else {
        return INVALID;
    };
    if tokio::runtime::Handle::try_current().is_ok() {
        return INVALID;
    }
    // Only try locks while holding the scene lock: never delay suspension on I/O.
    let Ok(scene) = owner.scene.try_lock() else {
        return RETRY;
    };
    if scene.paused
        || !owner.is_allowed()
        || owner.foreground.interactive_permit(generation).is_none()
    {
        return RETRY;
    }
    let Ok(state) = owner.state.try_lock() else {
        return RETRY;
    };
    let SessionState::Active(active) = &*state else {
        return INVALID;
    };
    let Ok(account) = active.bound_account() else {
        return INVALID;
    };
    let Ok(mut forwarded) = owner.miniprogram_sessions.try_lock() else {
        return RETRY;
    };
    let sessions = active.miniprogram_sessions_handle();
    let Ok(mut entries) = sessions.try_lock() else {
        return RETRY;
    };
    let outcome = package.attach(owner.installation, account, &mut entries);
    if outcome == ATTACHED {
        if active.resolve_miniprogram_cache(None).is_none() {
            let _ = active.resolve_miniprogram_cache(package.cache_dir.as_deref());
        }
        *forwarded = Some(sessions.clone());
    }
    outcome
}

/// # Safety
/// Null or a uniquely owned package from xm_session_take_miniprogram, with no
/// outstanding calls. May release a large previously decoded package.
#[no_mangle]
pub unsafe extern "C" fn xm_miniprogram_package_free(package: *mut XMMiniProgramPackage) {
    if !package.is_null() {
        drop(unsafe { Box::from_raw(package) });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wechat_ext_miniprogram::{MiniProgramPackage, PendingPhoneAuth};

    // The real ABI paths run against a local synthetic package. Any attempt
    // to log in, contact a CDN, report usage or run a business RPC is a failure.
    fn offline_owner(installation: u8) -> XMNativeSession {
        use crate::{native_session::NativeSession, session_vault::tests::accepted};
        use std::{sync::Arc, time::Duration};
        use wechat_protocol::{
            transport::{
                AsyncByteStream, HttpRequest, HttpResponse, HttpTransport, ProtocolTransport,
                StreamTransport, SystemClock, TransportFuture,
            },
            NativeOptions,
        };
        struct Offline;
        impl StreamTransport for Offline {
            fn connect<'a>(
                &'a self,
                _: &'a str,
                _: u16,
                _: Duration,
            ) -> TransportFuture<'a, anyhow::Result<Box<dyn AsyncByteStream>>> {
                panic!("unexpected transport in package handoff")
            }
        }
        impl HttpTransport for Offline {
            fn send(&self, _: HttpRequest) -> TransportFuture<'_, anyhow::Result<HttpResponse>> {
                panic!("unexpected HTTP request in package handoff")
            }
        }
        let transport = ProtocolTransport::new(
            Arc::new(Offline),
            Arc::new(Offline),
            Arc::new(SystemClock::new()),
        );
        let row = accepted();
        let account = row.own_username.clone();
        let active =
            NativeSession::bind(row, NativeOptions::default(), transport, &account).unwrap();
        let mut handle = XMNativeSession::new(SessionState::Active(active)).unwrap();
        handle.installation = Some([installation; 16]);
        handle
    }

    #[test]
    fn miniprogram_ffi_park_and_transport_return_preserve_the_same_session_without_relaunch() {
        use crate::session_ffi::{
            xm_session_cancel, xm_session_drain_push, xm_session_push_foreground, Request,
        };
        use base64::{engine::general_purpose::STANDARD, Engine};
        let raw = MiniProgramPackage::build_plain_wxapkg(&[
            (
                "/app-config.json",
                br#"{"pages":["pages/index/index","feature/detail"]}"#,
            ),
            ("/feature/detail.js", b"void 0;"),
        ])
        .unwrap();
        let old = offline_owner(1);
        let first = unsafe { xm_session_push_foreground(&old, 1) };
        let reply = old.call(Request::MiniProgramLaunch {
            generation: first,
            launch: wechat_ext_miniprogram::MiniProgramLaunchContext {
                app_id: "wx1234567890abcdef".into(),
                local_wxapkg_base64: Some(STANDARD.encode(raw)),
                ..Default::default()
            },
            cache_dir: None,
            launch_id: None,
        });
        assert_eq!(reply["kind"], "miniprogram_launch");
        let id = reply["sessionId"].as_str().unwrap();
        let asset = |owner: &XMNativeSession, generation| {
            owner.call_forwarded(Request::MiniProgramAsset {
                generation,
                session_id: id.into(),
                path: "/feature/detail.js".into(),
            })
        };
        let valid = asset(&old, first);
        assert_eq!(valid["bodyBase64"], STANDARD.encode(b"void 0;"));
        assert!(old.park_scene());
        assert_eq!(asset(&old, first)["error"], "cancelled");
        assert!(old.resume_scene());
        let second = unsafe { xm_session_push_foreground(&old, 1) };
        assert_ne!(first, second);
        assert_eq!(asset(&old, first)["error"], "cancelled");
        assert_eq!(asset(&old, second), valid);
        assert!(unsafe { xm_session_take_miniprogram(&old, id.as_ptr(), id.len()) }.is_null());
        unsafe {
            xm_session_cancel(&old);
            xm_session_drain_push(&old);
        }
        let ticket = unsafe { xm_session_take_miniprogram(&old, id.as_ptr(), id.len()) };
        assert!(!ticket.is_null());
        assert_eq!(asset(&old, second)["error"], "cancelled");
        let wrong = offline_owner(2);
        let tmp = unsafe { xm_session_push_foreground(&wrong, 1) };
        assert_eq!(
            unsafe { xm_session_restore_miniprogram(&wrong, tmp, ticket) },
            INVALID
        );
        let fresh = offline_owner(1);
        let next = unsafe { xm_session_push_foreground(&fresh, 1) };
        assert_eq!(asset(&fresh, next)["error"], "invalid_state");
        assert_eq!(
            unsafe { xm_session_restore_miniprogram(&fresh, next + 1, ticket) },
            RETRY
        );
        assert_eq!(
            unsafe { xm_session_restore_miniprogram(&fresh, next, ticket) },
            ATTACHED
        );
        assert_eq!(asset(&fresh, next), valid);
        assert_eq!(
            unsafe { xm_session_restore_miniprogram(&fresh, next, ticket) },
            INVALID
        );
        unsafe { xm_miniprogram_package_free(ticket) };
        let closed = fresh.call(Request::MiniProgramBridge {
            generation: next,
            session_id: id.into(),
            method: "closeSession".into(),
            params: serde_json::json!({}),
        });
        assert_eq!(closed["ok"], true);
        assert_eq!(asset(&fresh, next)["error"], "invalid_page");
    }

    fn fixture(id: &str) -> MiniProgramSession {
        let mut item = MiniProgramSession {
            session_id: id.to_owned(),
            launch: Default::default(),
            metadata: Default::default(),
            package: MiniProgramPackage {
                app_id: "wx1234567890abcdef".to_owned(),
                files: [("/feature/detail.js".into(), b"void 0;".to_vec())].into(),
                config: Default::default(),
            },
            pending_phone_auth: Some(PendingPhoneAuth::NeedsScopeConfirm {
                token: "expired".into(),
                scope: "test".into(),
                is_realtime: false,
            }),
        };
        item.launch.account_username = Some("owner".into());
        item.launch.app_id = item.package.app_id.clone();
        item.metadata.app_id = item.package.app_id.clone();
        item
    }

    #[test]
    fn miniprogram_handoff_moves_only_requested_package_and_drops_prior_consent() {
        let mut original = HashMap::from([
            ("page".into(), fixture("page")),
            ("child".into(), fixture("child")),
        ]);
        let saved = XMMiniProgramPackage::take([1; 16], None, &mut original, "page").unwrap();
        assert!(original.contains_key("child"));
        assert!(XMMiniProgramPackage::take([1; 16], None, &mut original, "page").is_none());
        let mut restored = HashMap::new();
        assert_eq!(saved.attach(Some([2; 16]), "owner", &mut restored), INVALID);
        assert_eq!(saved.attach(None, "owner", &mut restored), INVALID);
        assert_eq!(saved.attach(Some([1; 16]), "other", &mut restored), INVALID);
        assert!(restored.is_empty());
        assert_eq!(
            saved.attach(Some([1; 16]), "owner", &mut restored),
            ATTACHED
        );
        let item = restored.remove("page").unwrap();
        assert!(item.pending_phone_auth.is_none());
        assert_eq!(item.read_asset("/feature/detail.js").unwrap().1, b"void 0;");
        assert_eq!(saved.attach(Some([1; 16]), "owner", &mut restored), INVALID);
    }

    #[test]
    fn miniprogram_handoff_rejects_mismatched_apps_collisions_and_full_session_table() {
        let mut original = HashMap::from([
            ("other".into(), fixture("other")),
            ("page".into(), fixture("page")),
        ]);
        original.get_mut("other").unwrap().metadata.app_id.clear();
        assert!(XMMiniProgramPackage::take([1; 16], None, &mut original, "other").is_none());
        let saved = XMMiniProgramPackage::take([1; 16], None, &mut original, "page").unwrap();
        let mut existing = HashMap::from([("page".into(), fixture("page"))]);
        assert_eq!(saved.attach(Some([1; 16]), "owner", &mut existing), INVALID);
        assert!(existing["page"].pending_phone_auth.is_some());
        let mut full = (0..16)
            .map(|n| (n.to_string(), fixture(&n.to_string())))
            .collect();
        assert_eq!(saved.attach(Some([1; 16]), "owner", &mut full), INVALID);
        assert_eq!(full.len(), 16);
    }
}
