//! Plex playback timeline: one serial, throttled queue per playback session.
//!
//! Ownership: the player observes a position inside the selected part; Plex
//! owns the resulting watch state. This adapter only converts the observation
//! to item-global milliseconds and reports it to the exact server identity
//! captured when the session was opened. It never looks up the current UI
//! principal.
//!
//! 状态：有意先行合入的 v2 基础设施，当前未接线（never-used 警告属预期）。
//! 队列与上报逻辑已实现并带自带测试，后续 PR 接入播放会话时再启用。

use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};
use super::error::ApiError;
use super::error::validate_id;
use super::types::MediaRef;

/// Official PMS timeline request accepts a "regular" heartbeat on LAN/WAN and
/// cellular. `state` boundaries are always sent immediately.
const LAN_INTERVAL_MS: u64 = 10_000;
const CELLULAR_INTERVAL_MS: u64 = 20_000;
const MAX_EXACT_MS: u64 = 9_007_199_254_740_991;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum NetworkClass {
    Lan,
    Wan,
    Cellular,
}

impl NetworkClass {
    fn interval_ms(self) -> u64 {
        match self {
            Self::Lan | Self::Wan => LAN_INTERVAL_MS,
            Self::Cellular => CELLULAR_INTERVAL_MS,
        }
    }
}

/// Immutable identity and timeline geometry of one playback session.
///
/// `part_offset_ms` is the item-global start of the selected part. It is
/// `None` when preceding parts have no verified duration; in that case a
/// position cannot be reported without inventing an offset.
#[derive(Clone)]
pub(crate) struct Scope {
    pub media_ref: MediaRef,
    pub edition_id: String,
    pub version_id: String,
    pub part_id: String,
    pub session_id: String,
    pub network: NetworkClass,
    pub part_offset_ms: Option<u64>,
    pub part_duration_ms: Option<u64>,
    pub item_duration_ms: Option<u64>,
}

impl Scope {
    fn validate(&self) -> Result<(), ApiError> {
        self.media_ref.validate()?;
        validate_id(&self.edition_id, 512, "payload.selection.edition_id")?;
        validate_id(&self.version_id, 512, "payload.selection.version_id")?;
        validate_id(&self.part_id, 512, "payload.selection.part_id")?;
        if self.session_id.is_empty() || self.session_id.len() > 128
            || !self.session_id.bytes().all(|byte| byte.is_ascii_graphic())
        {
            return Err(ApiError::invalid("payload.session_id"));
        }
        if matches!(self.part_duration_ms, Some(0)) || matches!(self.item_duration_ms, Some(0)) {
            return Err(ApiError::new("PROVIDER_RESPONSE_INVALID", "Plex returned a zero playback duration"));
        }
        if let (Some(offset), Some(duration)) = (self.part_offset_ms, self.item_duration_ms) {
            if offset > duration {
                return Err(ApiError::new("TIMELINE_UNKNOWN", "Plex part offset is beyond the item duration"));
            }
        }
        Ok(())
    }

    fn key(&self) -> String {
        format!("/library/metadata/{}", self.media_ref.item_id)
    }
}

/// Provider-facing state. `seeking` is intentionally absent: it is a local
/// transient and must never be sent to Plex.
#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub(crate) enum EventState {
    Playing,
    Paused,
    Buffering,
    Seeking,
    Stopped,
    Ended,
}

impl EventState {
    fn wire(self) -> Option<&'static str> {
        match self {
            Self::Playing => Some("playing"),
            Self::Paused => Some("paused"),
            Self::Buffering => Some("buffering"),
            Self::Seeking => None,
            Self::Stopped | Self::Ended => Some("stopped"),
        }
    }

    fn is_active_heartbeat(self) -> bool {
        matches!(self, Self::Playing | Self::Buffering)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Event {
    pub session_id: String,
    pub event_seq: u64,
    pub state: EventState,
    /// Position inside the selected part, in milliseconds.
    pub position_ms: u64,
    /// Current part duration from `PlaybackPlan.duration_ms`, if known.
    #[serde(default)]
    pub duration_ms: Option<u64>,
    pub part_id: String,
}

/// A wire-ready `/:/timeline` report. Query parameters are generated here so
/// the transport helper stays a dumb authenticated POST.
#[derive(Clone, Debug)]
pub(crate) struct Report {
    pub session_id: String,
    pub key: String,
    pub rating_key: String,
    pub state: &'static str,
    pub time_ms: u64,
    pub duration_ms: Option<u64>,
    pub offline: bool,
    pub updated_ms: Option<u64>,
}

impl Report {
    pub(crate) fn parameters(&self) -> Vec<(&'static str, String)> {
        let mut parameters = vec![
            ("key", self.key.clone()),
            ("ratingKey", self.rating_key.clone()),
            ("identifier", "com.plexapp.plugins.library".to_owned()),
            ("state", self.state.to_owned()),
            ("time", self.time_ms.to_string()),
        ];
        if let Some(duration) = self.duration_ms {
            parameters.push(("duration", duration.to_string()));
        }
        if self.offline {
            parameters.push(("offline", "1".to_owned()));
            if let Some(updated) = self.updated_ms {
                parameters.push(("updated", updated.to_string()));
            }
        }
        parameters
    }
}

/// Transport boundary. The real implementation posts to the fixed, verified
/// PMS route captured with the session; tests use an in-memory sink.
pub(crate) trait Sink: Send + Sync {
    fn report(&self, request: &Report) -> Result<(), ApiError>;
}

pub(crate) struct CallbackSink<F> {
    report: F,
}

impl<F> CallbackSink<F>
where
    F: Fn(&Report) -> Result<(), ApiError> + Send + Sync,
{
    pub(crate) fn new(report: F) -> Self {
        Self { report }
    }
}

impl<F> Sink for CallbackSink<F>
where
    F: Fn(&Report) -> Result<(), ApiError> + Send + Sync,
{
    fn report(&self, request: &Report) -> Result<(), ApiError> {
        (self.report)(request)
    }
}

#[derive(Clone, Debug)]
pub(crate) struct Pending {
    pub report: Report,
    pub event_seq: u64,
    pub observed_at_ms: u64,
    pub local_position_ms: u64,
}

#[derive(Clone, Serialize)]
pub(crate) struct Snapshot {
    pub session_id: String,
    pub media_ref: MediaRef,
    pub edition_id: String,
    pub version_id: String,
    pub part_id: String,
    pub last_event_seq: Option<u64>,
    pub state: Option<&'static str>,
    pub local_position_ms: u64,
    pub item_position_ms: Option<u64>,
    pub terminal: bool,
    pub pending: bool,
    pub pending_state: Option<&'static str>,
    pub pending_local_position_ms: Option<u64>,
    pub pending_item_position_ms: Option<u64>,
    pub pending_event_seq: Option<u64>,
    pub pending_observed_at_ms: Option<u64>,
    pub part_offset_ms: Option<u64>,
    pub item_duration_ms: Option<u64>,
}

#[derive(Clone, Debug, Serialize)]
pub(crate) struct Outcome {
    pub accepted: bool,
    pub duplicate: bool,
    pub sent: bool,
    pub pending: bool,
    pub terminal: bool,
    pub state: &'static str,
    pub event_seq: u64,
    pub position_ms: u64,
    pub item_position_ms: Option<u64>,
}

pub(crate) struct Session {
    fixed: Scope,
    sink: Arc<dyn Sink>,
    inner: Mutex<Inner>,
}

#[derive(Default)]
struct Inner {
    last_seq: Option<u64>,
    last_local_position: u64,
    last_state: Option<EventState>,
    last_attempted_state: Option<&'static str>,
    last_attempted_position_ms: Option<u64>,
    last_attempt_at_ms: u64,
    seek_pending: bool,
    terminal: bool,
    pending: Option<Pending>,
}

impl Session {
    pub(crate) fn new(scope: Scope, sink: Arc<dyn Sink>) -> Result<Self, ApiError> {
        scope.validate()?;
        Ok(Self { fixed: scope, sink, inner: Mutex::new(Inner::default()) })
    }

    /// Apply one player event. Events are ordered by `event_seq`; only a
    /// strictly newer sequence may change the session. A stale duplicate is
    /// accepted as an idempotent no-op.
    pub(crate) fn event(&self, event: Event, now_ms: u64) -> Result<Outcome, ApiError> {
        if event.session_id != self.fixed.session_id {
            return Err(ApiError::invalid("payload.session_id"));
        }
        let mut inner = self.lock()?;
        if inner.last_seq.is_some_and(|seq| event.event_seq <= seq) {
            let item_position = self.fixed.part_offset_ms
                .and_then(|offset| offset.checked_add(event.position_ms))
                .filter(|value| *value <= MAX_EXACT_MS);
            return Ok(self.outcome(&inner, true, false, event.event_seq, event.position_ms, item_position));
        }
        if inner.terminal {
            return Err(ApiError::new("SESSION_CLOSED", "This playback session has already stopped"));
        }
        if event.part_id != self.fixed.part_id {
            return Err(ApiError::invalid("payload.part_id"));
        }
        if matches!(event.duration_ms, Some(0)) {
            return Err(ApiError::invalid("payload.duration_ms"));
        }
        let local = event.position_ms;
        if self.fixed.part_duration_ms.is_some_and(|duration| local > duration) {
            return Err(ApiError::invalid("payload.position_ms"));
        }
        let item_position = self.item_position(local)?;
        inner.last_seq = Some(event.event_seq);
        inner.last_local_position = local;
        inner.last_state = Some(event.state);

        if event.state == EventState::Seeking {
            // Plex has no seeking state. The next playing/paused event reports
            // the real post-seek position immediately.
            inner.seek_pending = true;
            return Ok(self.outcome(&inner, false, false, event.event_seq, local, Some(item_position)));
        }

        let Some(state) = event.state.wire() else {
            return Err(ApiError::invalid("payload.state"));
        };
        if state == "stopped" {
            inner.terminal = true;
            let report = self.report(state, item_position, false, None);
            self.send(&mut inner, &report, event.event_seq, now_ms, local)
                .map(|sent| self.outcome_sent(&inner, event.event_seq, local, Some(item_position), sent))
        } else {
            let state_changed = inner.last_attempted_state != Some(state);
            let position_changed = inner.last_attempted_position_ms != Some(item_position);
            let boundary = inner.seek_pending || (event.state == EventState::Paused && position_changed);
            let due = now_ms.saturating_sub(inner.last_attempt_at_ms) >= self.fixed.network.interval_ms();
            let heartbeat = event.state.is_active_heartbeat() && due;
            if state_changed || boundary {
                inner.seek_pending = false;
                let report = self.report(state, item_position, false, None);
                self.send(&mut inner, &report, event.event_seq, now_ms, local)
                    .map(|sent| self.outcome_sent(&inner, event.event_seq, local, Some(item_position), sent))
            } else if heartbeat {
                let report = self.report(state, item_position, false, None);
                self.send(&mut inner, &report, event.event_seq, now_ms, local)
                    .map(|sent| self.outcome_sent(&inner, event.event_seq, local, Some(item_position), sent))
            } else {
                // Coalesce: the next due heartbeat carries only this newest
                // position, never a queue of stale ones. A failed same-state
                // report keeps its latest position for the offline path.
                if let Some(pending) = inner.pending.as_mut().filter(|pending| pending.report.state == state) {
                    pending.report.time_ms = item_position;
                    pending.event_seq = event.event_seq;
                    pending.observed_at_ms = now_ms;
                    pending.local_position_ms = local;
                }
                Ok(self.outcome(&inner, false, false, event.event_seq, local, Some(item_position)))
            }
        }
    }

    /// Flush one coalesced heartbeat or retry a non-terminal pending report.
    /// A stopped report is never retried here: it is sent once and, on
    /// failure, handed to the caller as an offline pending summary.
    pub(crate) fn tick(&self, now_ms: u64) -> Result<Outcome, ApiError> {
        let mut inner = self.lock()?;
        let seq = inner.last_seq.unwrap_or(0);
        let local = inner.last_local_position;
        let item_position = if self.fixed.part_offset_ms.is_some() {
            self.item_position(local).ok()
        } else {
            None
        };
        if inner.terminal || inner.seek_pending {
            return Ok(self.outcome(&inner, false, false, seq, local, item_position));
        }
        let Some(state) = inner.last_state.and_then(EventState::wire) else {
            return Ok(self.outcome(&inner, false, false, seq, local, item_position));
        };
        let interval = self.fixed.network.interval_ms();
        let retry_pending = inner.pending.is_some()
            && now_ms.saturating_sub(inner.last_attempt_at_ms) >= interval;
        let heartbeat_due = inner.last_state.is_some_and(EventState::is_active_heartbeat)
            && now_ms.saturating_sub(inner.last_attempt_at_ms) >= interval;
        if !retry_pending && !heartbeat_due {
            return Ok(self.outcome(&inner, false, false, seq, local, item_position));
        }
        let Some(item_position) = item_position else {
            return Err(self.timeline_unknown());
        };
        let report = self.report(state, item_position, false, None);
        self.send(&mut inner, &report, seq, now_ms, local)
            .map(|sent| self.outcome_sent(&inner, seq, local, Some(item_position), sent))
    }

    pub(crate) fn snapshot(&self) -> Result<Snapshot, ApiError> {
        let inner = self.lock()?;
        let item_position = self.fixed.part_offset_ms.and_then(|offset| offset.checked_add(inner.last_local_position))
            .filter(|value| *value <= MAX_EXACT_MS);
        Ok(Snapshot {
            session_id: self.fixed.session_id.clone(),
            media_ref: self.fixed.media_ref.clone(),
            edition_id: self.fixed.edition_id.clone(),
            version_id: self.fixed.version_id.clone(),
            part_id: self.fixed.part_id.clone(),
            last_event_seq: inner.last_seq,
            state: inner.last_state.and_then(EventState::wire),
            local_position_ms: inner.last_local_position,
            item_position_ms: item_position,
            terminal: inner.terminal,
            pending: inner.pending.is_some(),
            pending_state: inner.pending.as_ref().map(|pending| pending.report.state),
            pending_local_position_ms: inner.pending.as_ref().map(|pending| pending.local_position_ms),
            pending_item_position_ms: inner.pending.as_ref().map(|pending| pending.report.time_ms),
            pending_event_seq: inner.pending.as_ref().map(|pending| pending.event_seq),
            pending_observed_at_ms: inner.pending.as_ref().map(|pending| pending.observed_at_ms),
            part_offset_ms: self.fixed.part_offset_ms,
            item_duration_ms: self.fixed.item_duration_ms,
        })
    }

    /// A failed report kept for the caller's offline review flow. At most one
    /// latest report is retained; no heartbeat history is accumulated.
    pub(crate) fn pending(&self) -> Result<Option<Pending>, ApiError> {
        Ok(self.lock()?.pending.clone())
    }

    pub(crate) fn terminal(&self) -> Result<bool, ApiError> {
        Ok(self.lock()?.terminal)
    }

    fn item_position(&self, local: u64) -> Result<u64, ApiError> {
        let Some(offset) = self.fixed.part_offset_ms else {
            return Err(self.timeline_unknown());
        };
        let position = offset.checked_add(local)
            .filter(|value| *value <= MAX_EXACT_MS)
            .ok_or_else(|| ApiError::invalid("payload.position_ms"))?;
        if self.fixed.item_duration_ms.is_some_and(|duration| position > duration) {
            return Err(ApiError::invalid("payload.position_ms"));
        }
        Ok(position)
    }

    fn report(&self, state: &'static str, item_position: u64, offline: bool, updated_ms: Option<u64>) -> Report {
        Report {
            session_id: self.fixed.session_id.clone(),
            key: self.fixed.key(),
            rating_key: self.fixed.media_ref.item_id.clone(),
            state,
            time_ms: item_position,
            duration_ms: self.fixed.item_duration_ms,
            offline,
            updated_ms,
        }
    }

    fn send(
        &self,
        inner: &mut Inner,
        report: &Report,
        event_seq: u64,
        now_ms: u64,
        local_position_ms: u64,
    ) -> Result<bool, ApiError> {
        inner.last_attempt_at_ms = now_ms;
        inner.last_attempted_state = Some(report.state);
        inner.last_attempted_position_ms = Some(report.time_ms);
        match self.sink.report(report) {
            Ok(()) => {
                inner.pending = None;
                Ok(true)
            }
            Err(error) => {
                inner.pending = Some(Pending {
                    report: report.clone(),
                    event_seq,
                    observed_at_ms: now_ms,
                    local_position_ms,
                });
                Err(error)
            }
        }
    }

    fn outcome(
        &self,
        inner: &Inner,
        duplicate: bool,
        sent: bool,
        event_seq: u64,
        local: u64,
        item_position: Option<u64>,
    ) -> Outcome {
        Outcome {
            accepted: true,
            duplicate,
            sent,
            pending: inner.pending.is_some(),
            terminal: inner.terminal,
            state: inner.last_state.and_then(EventState::wire).unwrap_or("seeking"),
            event_seq,
            position_ms: local,
            item_position_ms: item_position,
        }
    }

    fn outcome_sent(&self, inner: &Inner, event_seq: u64, local: u64, item_position: Option<u64>, sent: bool) -> Outcome {
        self.outcome(inner, false, sent, event_seq, local, item_position)
    }

    fn timeline_unknown(&self) -> ApiError {
        ApiError::new(
            "TIMELINE_UNKNOWN",
            "The Plex item timeline is incomplete; part-local position cannot be converted safely",
        )
    }

    fn lock(&self) -> Result<std::sync::MutexGuard<'_, Inner>, ApiError> {
        self.inner.lock().map_err(|_| ApiError::internal())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex as StdMutex;

    fn scope() -> Scope {
        Scope {
            media_ref: MediaRef {
                source_id: "plex-a".into(),
                principal_id: "user-a".into(),
                item_id: "101".into(),
            },
            edition_id: "plex-edition-101".into(),
            version_id: "11".into(),
            part_id: "111".into(),
            session_id: "session-a".into(),
            network: NetworkClass::Lan,
            part_offset_ms: Some(0),
            part_duration_ms: Some(7_200_000),
            item_duration_ms: Some(7_200_000),
        }
    }

    #[derive(Clone)]
    struct Recorder {
        reports: Arc<StdMutex<Vec<Report>>>,
        fail: Arc<StdMutex<Option<&'static str>>>,
    }

    impl Recorder {
        fn new() -> Self {
            Self { reports: Arc::default(), fail: Arc::default() }
        }

        fn reports(&self) -> Vec<Report> {
            self.reports.lock().unwrap().clone()
        }

        fn fail_next(&self, code: &'static str) {
            *self.fail.lock().unwrap() = Some(code);
        }
    }

    impl Sink for Recorder {
        fn report(&self, request: &Report) -> Result<(), ApiError> {
            if let Some(code) = self.fail.lock().unwrap().take() {
                return Err(ApiError::new(code, "synthetic failure"));
            }
            self.reports.lock().unwrap().push(request.clone());
            Ok(())
        }
    }

    fn event_for(session_id: &str, part_id: &str, seq: u64, state: EventState, position_ms: u64) -> Event {
        Event {
            session_id: session_id.into(),
            event_seq: seq,
            state,
            position_ms,
            duration_ms: Some(7_200_000),
            part_id: part_id.into(),
        }
    }

    fn event(seq: u64, state: EventState, position_ms: u64) -> Event {
        event_for("session-a", "111", seq, state, position_ms)
    }

    #[test]
    fn exact_milliseconds_and_single_terminal_stop() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 123_456), 0).ok().unwrap();
        session.event(event(2, EventState::Paused, 123_456), 0).ok().unwrap();
        let stop = session.event(event(3, EventState::Stopped, 123_456), 0).ok().unwrap();
        assert!(stop.sent);
        let duplicate = session.event(event(3, EventState::Stopped, 999), 0).ok().unwrap();
        assert!(duplicate.duplicate && !duplicate.sent);
        assert_eq!(session.event(event(4, EventState::Playing, 123_456), 0).err().unwrap().code, "SESSION_CLOSED");
        let reports = recorder.reports();
        assert_eq!(reports.len(), 3);
        assert_eq!(reports[0].state, "playing");
        assert_eq!(reports[0].time_ms, 123_456);
        assert_eq!(reports[0].duration_ms, Some(7_200_000));
        assert_eq!(reports[1].state, "paused");
        assert_eq!(reports[2].state, "stopped");
        assert_eq!(reports[2].time_ms, 123_456);
        assert_eq!(reports.iter().filter(|report| report.state == "stopped").count(), 1);
        assert!(session.terminal().ok().unwrap());
        assert!(!session.snapshot().ok().unwrap().pending);
    }

    #[test]
    fn multipart_positions_are_item_global() {
        let mut value = scope();
        value.version_id = "12".into();
        value.part_id = "122".into();
        value.part_offset_ms = Some(3_600_000);
        value.part_duration_ms = Some(3_600_000);
        let recorder = Recorder::new();
        let session = Session::new(value, Arc::new(recorder.clone())).ok().unwrap();
        let outcome = session.event(event_for("session-a", "122", 1, EventState::Playing, 60_000), 0).ok().unwrap();
        assert_eq!(outcome.item_position_ms, Some(3_660_000));
        assert_eq!(recorder.reports()[0].time_ms, 3_660_000);
        assert_eq!(recorder.reports()[0].duration_ms, Some(7_200_000));
    }

    #[test]
    fn unknown_part_offset_never_invents_a_global_position() {
        let mut value = scope();
        value.part_offset_ms = None;
        let recorder = Recorder::new();
        let session = Session::new(value, Arc::new(recorder.clone())).ok().unwrap();
        assert_eq!(session.event(event(1, EventState::Playing, 1000), 0).err().unwrap().code, "TIMELINE_UNKNOWN");
        assert!(recorder.reports().is_empty());
        let snapshot = session.snapshot().ok().unwrap();
        assert_eq!(snapshot.last_event_seq, None);
        assert_eq!(snapshot.item_position_ms, None);
    }

    #[test]
    fn playing_heartbeats_are_throttled_and_coalesced() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 1000), 0).ok().unwrap();
        let deferred = session.event(event(2, EventState::Playing, 2000), 1_000).ok().unwrap();
        assert!(!deferred.sent);
        session.tick(9_999).ok().unwrap();
        assert_eq!(recorder.reports().len(), 1);
        let heartbeat = session.tick(10_000).ok().unwrap();
        assert!(heartbeat.sent);
        let reports = recorder.reports();
        assert_eq!(reports.len(), 2);
        assert_eq!(reports[1].time_ms, 2000, "only the latest position is sent");
        let paused = session.event(event(3, EventState::Paused, 2500), 10_001).ok().unwrap();
        assert!(paused.sent, "a state boundary bypasses the heartbeat throttle");
        assert_eq!(recorder.reports().last().unwrap().state, "paused");
    }

    #[test]
    fn buffering_is_reported_at_the_transition_and_on_heartbeat() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 1000), 0).ok().unwrap();
        let buffering = session.event(event(2, EventState::Buffering, 1000), 100).ok().unwrap();
        assert!(buffering.sent);
        assert_eq!(recorder.reports().last().unwrap().state, "buffering");
        let deferred = session.event(event(3, EventState::Buffering, 1000), 200).ok().unwrap();
        assert!(!deferred.sent);
        session.tick(10_100).ok().unwrap();
        assert_eq!(recorder.reports().last().unwrap().state, "buffering");
        let resumed = session.event(event(4, EventState::Playing, 1200), 10_200).ok().unwrap();
        assert!(resumed.sent);
        assert_eq!(recorder.reports().last().unwrap().state, "playing");
        assert_eq!(recorder.reports().last().unwrap().time_ms, 1200);
    }

    #[test]
    fn cellular_heartbeat_interval_is_twenty_seconds() {
        let mut value = scope();
        value.network = NetworkClass::Cellular;
        let recorder = Recorder::new();
        let session = Session::new(value, Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 0), 0).ok().unwrap();
        session.event(event(2, EventState::Playing, 500), 15_000).ok().unwrap();
        assert_eq!(recorder.reports().len(), 1);
        session.tick(20_000).ok().unwrap();
        assert_eq!(recorder.reports().len(), 2);
    }

    #[test]
    fn seeking_is_local_and_never_hits_the_wire() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 1000), 0).ok().unwrap();
        let seek = session.event(event(2, EventState::Seeking, 500_000), 500).ok().unwrap();
        assert!(!seek.sent);
        session.event(event(3, EventState::Playing, 500_000), 600).ok().unwrap();
        let reports = recorder.reports();
        assert_eq!(reports.len(), 2);
        assert!(reports.iter().all(|report| report.state != "seeking"));
        assert_eq!(reports[1].state, "playing");
        assert_eq!(reports[1].time_ms, 500_000);
    }

    #[test]
    fn seeking_then_paused_is_immediate() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 0), 0).ok().unwrap();
        session.event(event(2, EventState::Seeking, 7000), 100).ok().unwrap();
        let paused = session.event(event(3, EventState::Paused, 7000), 200).ok().unwrap();
        assert!(paused.sent);
        assert_eq!(recorder.reports().last().unwrap().state, "paused");
        assert_eq!(recorder.reports().last().unwrap().time_ms, 7000);
    }

    #[test]
    fn stale_and_duplicate_sequences_do_not_reorder_positions() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(5, EventState::Playing, 5000), 0).ok().unwrap();
        let stale = session.event(event(4, EventState::Paused, 4000), 100).ok().unwrap();
        assert!(stale.duplicate && !stale.sent);
        let duplicate = session.event(event(5, EventState::Playing, 5000), 100).ok().unwrap();
        assert!(duplicate.duplicate && !duplicate.sent);
        assert_eq!(recorder.reports().len(), 1);
        assert_eq!(recorder.reports()[0].time_ms, 5000);
    }

    #[test]
    fn ended_maps_to_stopped_once() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 10_000), 0).ok().unwrap();
        let ended = session.event(event(2, EventState::Ended, 7_200_000), 10_000).ok().unwrap();
        assert!(ended.sent);
        assert_eq!(recorder.reports().last().unwrap().state, "stopped");
        assert_eq!(recorder.reports().last().unwrap().time_ms, 7_200_000);
        session.tick(20_000).ok().unwrap();
        assert_eq!(recorder.reports().iter().filter(|report| report.state == "stopped").count(), 1);
    }

    #[test]
    fn failed_stop_becomes_pending_and_is_not_retried() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 1000), 0).ok().unwrap();
        recorder.fail_next("NEEDS_AUTH");
        let error = session.event(event(2, EventState::Stopped, 123_456), 2_000).err().unwrap();
        assert_eq!(error.code, "NEEDS_AUTH");
        let pending = session.pending().ok().unwrap().unwrap();
        assert_eq!(pending.report.state, "stopped");
        assert_eq!(pending.report.time_ms, 123_456);
        assert_eq!(pending.event_seq, 2);
        assert_eq!(pending.local_position_ms, 123_456);
        recorder.reports.lock().unwrap().clear();
        session.tick(60_000).ok().unwrap();
        assert!(recorder.reports().is_empty(), "a terminal stop is sent exactly once");
        let snapshot = session.snapshot().ok().unwrap();
        assert!(snapshot.pending);
        assert_eq!(snapshot.pending_item_position_ms, Some(123_456));
        assert_eq!(snapshot.media_ref.principal_id, "user-a");
    }

    #[test]
    fn failed_heartbeat_retries_only_the_latest_position() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        recorder.fail_next("NETWORK_UNAVAILABLE");
        assert!(session.event(event(1, EventState::Playing, 1000), 0).is_err());
        assert_eq!(session.pending().ok().unwrap().unwrap().report.time_ms, 1000);
        let deferred = session.event(event(2, EventState::Playing, 2000), 1_000).ok().unwrap();
        assert!(!deferred.sent && deferred.pending, "the same-state heartbeat is throttled after a failure");
        assert_eq!(session.pending().ok().unwrap().unwrap().report.time_ms, 2000);
        let retried = session.tick(10_000).ok().unwrap();
        assert!(retried.sent);
        let reports = recorder.reports();
        assert_eq!(reports.len(), 1);
        assert_eq!(reports[0].time_ms, 2000);
        assert!(!session.snapshot().ok().unwrap().pending);
    }

    #[test]
    fn principal_and_session_identity_are_fixed_at_creation() {
        let mut b = scope();
        b.media_ref.principal_id = "user-b".into();
        b.session_id = "session-b".into();
        let recorder_a = Recorder::new();
        let recorder_b = Recorder::new();
        let a = Session::new(scope(), Arc::new(recorder_a.clone())).ok().unwrap();
        let b = Session::new(b, Arc::new(recorder_b.clone())).ok().unwrap();
        a.event(event(1, EventState::Playing, 10), 0).ok().unwrap();
        b.event(event_for("session-b", "111", 1, EventState::Playing, 20), 0).ok().unwrap();
        a.event(event(2, EventState::Stopped, 10), 1).ok().unwrap();
        assert_eq!(recorder_a.reports().last().unwrap().session_id, "session-a");
        assert_eq!(recorder_b.reports().last().unwrap().session_id, "session-b");
        assert_eq!(a.snapshot().ok().unwrap().media_ref.principal_id, "user-a");
        assert_eq!(b.snapshot().ok().unwrap().media_ref.principal_id, "user-b");
        assert_eq!(b.snapshot().ok().unwrap().state, Some("playing"));
    }

    #[test]
    fn rejects_wrong_part_and_out_of_range_positions_without_consuming_seq() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        let mut wrong_part = event(1, EventState::Playing, 100);
        wrong_part.part_id = "999".into();
        assert_eq!(session.event(wrong_part, 0).err().unwrap().code, "INVALID_ARGUMENT");
        assert_eq!(session.event(event(2, EventState::Playing, 7_200_001), 0).err().unwrap().code, "INVALID_ARGUMENT");
        assert!(session.event(event(1, EventState::Playing, 100), 0).is_ok());
        assert_eq!(recorder.reports()[0].time_ms, 100);
    }

    #[test]
    fn report_parameters_use_official_names_and_seconds_are_never_invented() {
        let report = Report {
            session_id: "session-a".into(),
            key: "/library/metadata/101".into(),
            rating_key: "101".into(),
            state: "playing",
            time_ms: 123_456,
            duration_ms: Some(7_200_000),
            offline: false,
            updated_ms: None,
        };
        let parameters = report.parameters();
        assert!(parameters.contains(&("time", "123456".to_owned())));
        assert!(parameters.contains(&("duration", "7200000".to_owned())));
        assert!(!parameters.iter().any(|(name, _)| *name == "session"));
    }

    #[test]
    fn snapshot_keeps_exact_media_and_edition_identity() {
        let recorder = Recorder::new();
        let session = Session::new(scope(), Arc::new(recorder.clone())).ok().unwrap();
        session.event(event(1, EventState::Playing, 42), 0).ok().unwrap();
        let snapshot = session.snapshot().ok().unwrap();
        assert_eq!(snapshot.session_id, "session-a");
        assert_eq!(snapshot.media_ref.source_id, "plex-a");
        assert_eq!(snapshot.media_ref.principal_id, "user-a");
        assert_eq!(snapshot.media_ref.item_id, "101");
        assert_eq!(snapshot.edition_id, "plex-edition-101");
        assert_eq!(snapshot.version_id, "11");
        assert_eq!(snapshot.part_id, "111");
        assert_eq!(snapshot.state, Some("playing"));
        assert_eq!(snapshot.item_position_ms, Some(42));
    }
}
