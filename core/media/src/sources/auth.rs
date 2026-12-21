//! 凭据自愈：鉴权类错误（401 / 飞牛 -2）后重新登录一次并重试原请求。
//!
//! 为什么需要：Emby 官方语义是 token 长期有效（同设备重新登录只是重发同一
//! token），但部分定制服务端（实测）对「同 DeviceId
//! 重新登录」会轮换 token 并**立即作废旧 token**。一旦手里的 token 被别处
//! 的重新登录顶掉，所有带旧 token 的请求都会 401，且不会自行恢复。
//! 这里的处理：请求遇到鉴权类 401 → 重新登录 → 用新 token 重发原请求一次；
//! 重登或重试仍失败才把错误上抛。
//!
//! 重登收敛（同一实例只重登一次）：多个请求并发 401 时，第一个到达的线程
//! 做重登（leader），其余线程等新 token 出来后直接重试；leader 失败则等待
//! 者直接带上失败原因报错，不再各自发起新一轮登录，避免登录风暴。
//!
//! 防死锁 / 防挂起：
//! - leader 发 HTTP 前释放状态锁，等待者阻塞在条件变量上而不是互斥锁上；
//! - 重登流程期间本线程的后续请求不再触发重登（[`LoginGuard`] / [`login_busy`]），
//!   避免「重登里的请求又 401 → 又重登」的递归；
//! - 等待者有总时长上限 [`RECOVER_WAIT_MAX`]（重登的 HTTP 自身受客户端
//!   30 秒超时约束，这只是 leader 异常挂起时的兜底）。

use std::cell::Cell;
use std::sync::{Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use crate::error::{MediaError, Result};

thread_local! {
    /// 本线程是否正处在登录 / 重登流程里。
    static LOGIN_BUSY: Cell<bool> = const { Cell::new(false) };
}

/// 持有期间，本线程遇到鉴权类错误不再触发重登自愈。
///
/// 登录与重登自身也要发请求（查用户、取服务器名），那些请求再遇到 401
/// 时不能再绕回重登，否则就是递归。
pub(crate) struct LoginGuard;

impl LoginGuard {
    pub(crate) fn enter() -> Self {
        LOGIN_BUSY.with(|busy| busy.set(true));
        Self
    }
}

impl Drop for LoginGuard {
    fn drop(&mut self) {
        LOGIN_BUSY.with(|busy| busy.set(false));
    }
}

/// 本线程是否正在登录 / 重登流程里（见 [`LoginGuard`]）。
pub(crate) fn login_busy() -> bool {
    LOGIN_BUSY.with(|busy| busy.get())
}

/// 是不是「鉴权类」错误：HTTP 401（token 无效 / 过期 / 被作废）。
///
/// 这类错误原样重试没有意义（旧 token 永远过不了），只有重登拿到新
/// token 才有机会成功；与 [`crate::hub`] 的瞬时错误分类互不干扰——
/// 401 在 hub 层仍是永久错误，自愈发生在源内部、错误上抛之前。
pub(crate) fn is_auth_error(err: &MediaError) -> bool {
    matches!(err, MediaError::Api { code: 401, .. })
}

/// 等待 leader 重登结果的总时长上限。
///
/// 重登的每个 HTTP 请求都受客户端 30 秒超时约束，正常情况秒级完成；
/// 这个上限只在 leader 线程异常挂起时兜底，避免等待者无限期阻塞。
const RECOVER_WAIT_MAX: Duration = Duration::from_secs(75);

#[derive(Default)]
struct State {
    token: Option<String>,
    /// 凭据版本号：每次成功刷新（初次登录 / 重登）+1。
    /// 请求发出时记下所用版本号，401 后拿它对比：版本前进说明凭据已被
    /// 别人刷新，直接重试即可，不需要再登。
    version: u64,
    /// 是否有线程正在重登（单飞标记）。
    reloginning: bool,
    /// 最近一次重登失败的原因：等待它的请求原样上抛。
    failure: Option<String>,
}

/// 凭据持有 + 重登收敛状态机（Emby / Jellyfin / 飞牛共用）。
#[derive(Default)]
pub(crate) struct Auth {
    state: Mutex<State>,
    cv: Condvar,
}

impl Auth {
    pub(crate) fn new() -> Self {
        Self::default()
    }

    /// 当前凭据（克隆一份：请求头构造与读取都很频繁，锁粒度只到字段）。
    pub(crate) fn token(&self) -> Option<String> {
        self.lock().and_then(|state| state.token.clone())
    }

    /// 当前凭据版本号（请求发出前快照，401 后用于判断凭据是否已被刷新）。
    pub(crate) fn version(&self) -> u64 {
        self.lock().map_or(0, |state| state.version)
    }

    /// 写入凭据并前进版本号（初次登录用）。
    pub(crate) fn set(&self, token: String) {
        if let Ok(mut state) = self.state.lock() {
            state.token = Some(token);
            state.version += 1;
            state.reloginning = false;
            state.failure = None;
            self.cv.notify_all();
        }
    }

    /// 鉴权类错误后的自愈：重登一次并等待新凭据。
    ///
    /// `seen` 是失败请求发出时用的凭据版本号；`relogin` 由调用方提供
    /// （返回新 token），只在需要时由 leader 线程执行一次。
    ///
    /// 返回 `Ok(())` 表示凭据已刷新（或本来就是新的），调用方应重发原请求；
    /// 返回 `Err` 表示重登失败或等待超时，调用方把错误上抛。
    pub(crate) fn recover<F>(&self, seen: u64, relogin: F) -> Result<()>
    where
        F: FnOnce() -> Result<String>,
    {
        let mut state = self.lock_or_err()?;
        let deadline = Instant::now() + RECOVER_WAIT_MAX;
        // 是否等待过别人的重登：等待过且对方失败 → 直接报对方的错，
        // 不再自己开新一轮登录（收敛）；没等待过 → 有资格当 leader 再试。
        let mut was_waiting = false;

        loop {
            if state.version != seen {
                // 凭据已被刷新（别人重登成功，或初次登录换了 token）：直接重试。
                return Ok(());
            }

            if state.reloginning {
                // 有人正在重登：等它的结果（带总时长上限）。
                was_waiting = true;
                let remaining = deadline.saturating_duration_since(Instant::now());
                if remaining.is_zero() {
                    return Err(MediaError::Other("重新登录自愈超时".into()));
                }
                match self.cv.wait_timeout(state, remaining) {
                    Ok((guard, _)) => state = guard,
                    Err(_) => {
                        return Err(MediaError::Other("凭据状态锁 poisoned".into()))
                    }
                }
                continue;
            }

            if was_waiting {
                // leader 刚失败：把原因原样上抛，不再发起新一轮登录。
                return Err(MediaError::Other(
                    state
                        .failure
                        .clone()
                        .unwrap_or_else(|| "重新登录失败".into()),
                ));
            }

            // 没人在重登：本线程当 leader。先置「进行中」标记再放锁，
            // 这样 HTTP 期间其它 401 请求只会等待、不会冒出第二个 leader。
            state.reloginning = true;
            state.failure = None;
            drop(state);

            let outcome = {
                let _busy = LoginGuard::enter();
                relogin()
            };

            let mut state = self.lock_or_err()?;
            match &outcome {
                Ok(token) => {
                    state.token = Some(token.clone());
                    state.version += 1;
                    state.failure = None;
                }
                Err(err) => {
                    state.failure = Some(err.to_string());
                }
            }
            state.reloginning = false;
            self.cv.notify_all();
            return outcome.map(|_| ());
        }
    }

    fn lock(&self) -> Option<MutexGuard<'_, State>> {
        self.state.lock().ok()
    }

    fn lock_or_err(&self) -> Result<MutexGuard<'_, State>> {
        self.state
            .lock()
            .map_err(|_| MediaError::Other("凭据状态锁 poisoned".into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Barrier;

    /// 版本号前进后 recover 直接放行，不执行重登闭包。
    #[test]
    fn recover_skips_relogin_when_version_advanced() {
        let auth = Auth::new();
        auth.set("token-a".into());
        let seen = auth.version();
        auth.set("token-b".into());

        auth.recover(seen, || panic!("版本已前进，不该再重登")).unwrap();
        assert_eq!(auth.token().as_deref(), Some("token-b"));
    }

    /// 重登成功：新 token 写入、版本前进、等待者拿到新凭据。
    #[test]
    fn recover_relogin_updates_token() {
        let auth = Auth::new();
        auth.set("token-a".into());
        let seen = auth.version();

        auth.recover(seen, || Ok("token-b".into())).unwrap();
        assert_eq!(auth.token().as_deref(), Some("token-b"));
        assert_ne!(auth.version(), seen);
    }

    /// 重登失败：错误上抛，token 保持原样。
    #[test]
    fn recover_relogin_failure_propagates() {
        let auth = Auth::new();
        auth.set("token-a".into());
        let seen = auth.version();

        let err = auth
            .recover(seen, || Err(MediaError::Api { code: 403, msg: "LOGIN_DEVICE_LIMIT".into() }))
            .unwrap_err();
        assert!(err.to_string().contains("LOGIN_DEVICE_LIMIT"), "实际：{err}");
        assert_eq!(auth.token().as_deref(), Some("token-a"));
    }

    /// 并发收敛：N 个请求同时 401，只发生一次重登，其余等待后全部成功。
    #[test]
    fn concurrent_recover_relogins_once() {
        let auth = Auth::new();
        auth.set("old-token".into());
        let seen = auth.version();

        let logins = std::sync::atomic::AtomicUsize::new(0);
        let barrier = Barrier::new(8);
        // thread::scope：作用域线程可以借走外层引用（thread::spawn 不行，
        // 它要求 'static），收集 handle 在 scope 内 join。
        std::thread::scope(|scope| {
            for _ in 0..8 {
                scope.spawn(|| {
                    barrier.wait();
                    auth.recover(seen, || {
                        logins.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                        std::thread::sleep(Duration::from_millis(50));
                        Ok("new-token".to_string())
                    })
                });
            }
        });

        assert_eq!(logins.load(std::sync::atomic::Ordering::SeqCst), 1, "只应重登一次");
        assert_eq!(auth.token().as_deref(), Some("new-token"));
    }

    /// leader 失败时，等待者带上失败原因报错，不各自再发起登录。
    #[test]
    fn waiting_requests_share_leader_failure() {
        let auth = Auth::new();
        auth.set("old-token".into());
        let seen = auth.version();

        let logins = std::sync::atomic::AtomicUsize::new(0);
        // 4 个请求同时 401：谁先拿到锁谁当 leader（不确定），其余 3 个等待。
        // leader 的重登慢一点（300ms），确保等待者都已进入条件变量等待。
        let barrier = Barrier::new(4);
        let results = std::sync::Mutex::new(Vec::new());
        std::thread::scope(|scope| {
            for _ in 0..4 {
                scope.spawn(|| {
                    barrier.wait();
                    let outcome = auth.recover(seen, || {
                        logins.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                        std::thread::sleep(Duration::from_millis(300));
                        Err(MediaError::Other("服务器拒绝登录".into()))
                    });
                    results.lock().unwrap().push(outcome);
                });
            }
        });

        for outcome in results.into_inner().unwrap() {
            let err = outcome.unwrap_err();
            assert!(err.to_string().contains("服务器拒绝登录"), "实际：{err}");
        }
        assert_eq!(logins.load(std::sync::atomic::Ordering::SeqCst), 1, "只应重登一次");
    }
}
