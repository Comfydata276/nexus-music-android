//! Absolute volume for peers that have no hardware-step capability.

use super::{LivePeer, Nonce, VolumeStatus};

const SEND_EVERY_MS: u64 = 250;
const UNANSWERED_MS: u64 = 6_000;

#[derive(Clone, Copy)]
pub(super) struct HardwareKey {
    pub(super) row: u64,
    pub(super) nonce: Nonce,
    pub(super) direction: i8,
    pub(super) intervals: u32,
}

#[derive(Clone, Copy)]
struct SentLevel {
    peer: LivePeer,
    nonce: Nonce,
    level: f64,
    sent_at: u64,
    settled: bool,
}

pub(super) struct PendingKeys {
    pub(super) peer: LivePeer,
    pub(super) level: f64,
    pub(super) keys: Vec<HardwareKey>,
}

#[derive(Default)]
pub(super) struct LegacyKeys {
    sent: Option<SentLevel>,
    pub(super) pending: Option<PendingKeys>,
}

impl LegacyKeys {
    pub(super) fn forget(&mut self) -> Option<PendingKeys> {
        self.sent = None;
        self.pending.take()
    }

    pub(super) fn retain_peer(&mut self, selected: Option<LivePeer>) -> Option<PendingKeys> {
        if self.sent.is_some_and(|sent| Some(sent.peer) != selected) {
            self.sent = None;
        }
        if self.pending.as_ref().is_some_and(|pending| Some(pending.peer) != selected) {
            return self.pending.take();
        }
        None
    }

    pub(super) fn deadline(&self) -> Option<u64> {
        self.pending.as_ref().map(|pending| self.sent
            .filter(|sent| sent.peer == pending.peer)
            .map_or(0, |sent| sent.sent_at.saturating_add(SEND_EVERY_MS)))
    }

    pub(super) fn sent(&mut self, peer: LivePeer, nonce: Nonce, level: f64, now_ms: u64) {
        self.sent = Some(SentLevel { peer, nonce, level, sent_at: now_ms, settled: false });
    }

    pub(super) fn reading(&mut self, peer: LivePeer, level: f64, after: Option<Nonce>,
        status: Option<(Nonce, VolumeStatus)>, now_ms: u64,
    ) -> (f64, Option<PendingKeys>) {
        let Some(sent) = self.sent.as_mut().filter(|sent| sent.peer == peer && !sent.settled) else {
            return (level, None);
        };
        let failed = status == Some((sent.nonce, VolumeStatus::Failed));
        let applied = status == Some((sent.nonce, VolumeStatus::Applied));
        let timed_out = !applied && now_ms.saturating_sub(sent.sent_at) > UNANSWERED_MS;
        if !failed && !timed_out && after != Some(sent.nonce) {
            return (sent.level, None);
        }
        sent.settled = true;
        let cancelled = (failed || (level - sent.level).abs() > 0.0000001)
            .then(|| self.pending.take()).flatten();
        (level, cancelled)
    }

    pub(super) fn push(&mut self, peer: LivePeer, key: HardwareKey, repeat: bool, base: f64)
        -> (f64, Option<PendingKeys>) {
        if repeat && let Some(pending) = &self.pending {
            // Released peers receive one autorepeat per interval.
            return (pending.level, None);
        }
        let level = (self.pending.as_ref().map_or(base, |pending| pending.level)
            + f64::from(key.direction) / f64::from(key.intervals)).clamp(0.0, 1.0);
        if level == base {
            return (level, self.pending.take());
        }
        let pending = self.pending.get_or_insert_with(|| PendingKeys { peer, level, keys: Vec::new() });
        pending.level = level;
        pending.keys.push(key);
        (level, None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::link_phone::{DeviceId, LineId, PlaceId};

    fn peer(id: u8) -> LivePeer {
        LivePeer {
            line: LineId { account_generation: 1, line_generation: 1 },
            place: PlaceId::from_bytes([id; 16]),
            device: DeviceId::new(id.into()).unwrap(),
        }
    }

    fn key(id: u8, direction: i8) -> HardwareKey {
        HardwareKey { row: 1, nonce: Nonce::from_bytes([id; 16]), direction, intervals: 15 }
    }

    fn close(level: f64, expected: f64) {
        assert!((level - expected).abs() < 0.0000001, "{level} instead of {expected}");
    }

    #[test]
    fn three_distinct_keys_survive_an_older_full_before_the_flush() {
        let mut keys = LegacyKeys::default();
        let peer = peer(1);
        let first = key(1, -1).nonce;
        keys.sent(peer, first, 11.0 / 15.0, 0);
        for (id, at) in [(2, 50), (3, 100)] {
            let (base, dropped) = keys.reading(peer, 0.8, None, None, at);
            assert!(dropped.is_none());
            keys.push(peer, key(id, -1), false, base);
        }
        assert_eq!(keys.deadline(), Some(250));
        let (base, dropped) = keys.reading(peer, 0.8, None, None, 250);
        assert!(dropped.is_none());
        close(base, 11.0 / 15.0);
        close(keys.pending.take().unwrap().level, 0.6);
    }

    #[test]
    fn a_fresh_full_or_a_refusal_supersedes_keys_based_on_an_old_volume() {
        for (status, reading_after) in [(VolumeStatus::Applied, true), (VolumeStatus::Failed, false)] {
            let mut keys = LegacyKeys::default();
            let peer = peer(1);
            let first = key(1, -1).nonce;
            let second = key(2, -1);
            keys.sent(peer, first, 11.0 / 15.0, 0);
            keys.push(peer, second, false, 11.0 / 15.0);
            let (base, dropped) = keys.reading(peer, 0.4, reading_after.then_some(first), Some((first, status)), 250);
            close(base, 0.4);
            assert_eq!(dropped.unwrap().keys[0].nonce, second.nonce);
            let (goal, _) = keys.push(peer, key(3, -1), false, base);
            close(goal, 1.0 / 3.0);
        }
    }

    #[test]
    fn an_exact_confirmation_keeps_queued_keys_and_an_old_full_after_an_answer_keeps_the_base() {
        let mut keys = LegacyKeys::default();
        let peer = peer(1);
        let first = key(1, -1).nonce;
        keys.sent(peer, first, 11.0 / 15.0, 0);
        keys.push(peer, key(2, -1), false, 11.0 / 15.0);
        let (still, _) = keys.reading(peer, 0.8, None, Some((first, VolumeStatus::Applied)), 200);
        close(still, 11.0 / 15.0);
        let (_, dropped) = keys.reading(peer, 11.0 / 15.0, Some(first), Some((first, VolumeStatus::Applied)), 250);
        assert!(dropped.is_none() && keys.pending.is_some());
    }

    #[test]
    fn a_fresh_full_can_return_to_the_level_before_the_press() {
        let mut keys = LegacyKeys::default();
        let peer = peer(1);
        let first = key(1, -1).nonce;
        keys.sent(peer, first, 11.0 / 15.0, 0);
        let (base, _) = keys.reading(peer, 0.8, Some(first), Some((first, VolumeStatus::Applied)), 1_000);
        close(base, 0.8);
        close(keys.push(peer, key(2, -1), false, base).0, 11.0 / 15.0);
    }

    #[test]
    fn a_held_key_only_queues_one_legacy_step_per_interval() {
        let mut keys = LegacyKeys::default();
        let peer = peer(1);
        let first = key(1, -1).nonce;
        keys.sent(peer, first, 11.0 / 15.0, 0);
        for id in 2..=41 {
            close(keys.push(peer, key(id, -1), true, 11.0 / 15.0).0, 10.0 / 15.0);
        }
        let pending = keys.pending.take().unwrap();
        assert_eq!(pending.keys.len(), 1);
        close(pending.level, 10.0 / 15.0);
        assert_eq!(keys.deadline(), None);
    }

    #[test]
    fn six_seconds_only_bounds_unanswered_bases() {
        for (status, expected) in [(VolumeStatus::Sent, 0.8), (VolumeStatus::Applied, 11.0 / 15.0)] {
            let mut keys = LegacyKeys::default();
            let peer = peer(1);
            let first = key(1, -1).nonce;
            keys.sent(peer, first, 11.0 / 15.0, 0);
            close(keys.reading(peer, 0.8, None, Some((first, status)), 6_001).0, expected);
        }
    }

    #[test]
    fn a_pending_level_and_its_base_are_lost_together_when_steering_ends() {
        let mut keys = LegacyKeys::default();
        let peer = peer(1);
        let first = key(1, -1).nonce;
        let second = key(2, -1);
        keys.sent(peer, first, 11.0 / 15.0, 0);
        keys.push(peer, second, false, 11.0 / 15.0);
        assert_eq!(keys.forget().unwrap().keys[0].nonce, second.nonce);
        let (base, _) = keys.reading(peer, 0.4, None, None, 250);
        close(base, 0.4);
    }
}
