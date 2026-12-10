//! Pure open-vs-keep eligibility gate for the phone's live WebSocket line (P86b, P90).
//!
//! Rule: in one-host mode, there is no quiet grace and no sharing write-refresh hold;
//! the gate has a single finite keep, an in-progress leave (`at_ms < leave_by_ms`, <= 2 s)
//! on an already-open line. A new line is opened only by a started activity (`foreground`),
//! by the local player meaning to play (`playing`), by a follower hold (`holding`, constant
//! false until a later slice supplies it), or by a valid peer-pause service
//! (`paused_service`). Steer mode (`!one_host`) keeps reply holds and sharing refreshes.

use serde::{Deserialize, Serialize};

pub const WRITE_REFRESH_MS: i64 = 30_000;

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct GateInput {
    pub foreground: bool,
    pub playing: bool,
    /// Constant `false` until a later slice (B1r) supplies a follower hold.
    pub holding: bool,
    pub paused_service: bool,
    pub one_host: bool,
    pub stay_away: bool,
    pub has_open_line: bool,
    pub at_ms: i64,
    pub leave_by_ms: i64,
    pub reply_until_ms: Option<i64>,
    pub sharing: bool,
    pub refresh: bool,
    pub retained_until_ms: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct GateDecision {
    pub may_open: bool,
    pub keep_until_ms: Option<i64>,
    pub unlimited: bool,
}

pub fn decide(input: &GateInput) -> GateDecision {
    if input.one_host && input.at_ms < input.leave_by_ms {
        return GateDecision {
            may_open: false,
            keep_until_ms: input.has_open_line.then_some(input.leave_by_ms),
            unlimited: false,
        };
    }
    if input.one_host && input.stay_away {
        return GateDecision { may_open: false, keep_until_ms: None, unlimited: false };
    }
    if input.foreground || input.playing || input.holding || input.paused_service {
        return GateDecision { may_open: true, keep_until_ms: None, unlimited: true };
    }
    let keep_until_ms = if input.one_host {
        None
    } else if let Some(end) = input.reply_until_ms.filter(|&end| end > input.at_ms) {
        Some(end)
    } else if input.sharing && input.refresh {
        Some(input.at_ms + WRITE_REFRESH_MS)
    } else if input.sharing {
        input.retained_until_ms.filter(|&end| end > input.at_ms)
    } else {
        None
    };
    GateDecision { may_open: false, keep_until_ms, unlimited: false }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base() -> GateInput {
        GateInput {
            foreground: false,
            playing: false,
            holding: false,
            paused_service: false,
            one_host: true,
            stay_away: false,
            has_open_line: false,
            at_ms: 100_000,
            leave_by_ms: 0,
            reply_until_ms: None,
            sharing: false,
            refresh: false,
            retained_until_ms: None,
        }
    }

    /// Exhaustive table over every combination of
    /// `(foreground, playing, holding, paused_service)` x `sharing_refresh` x `has_open_line`
    /// in one-host mode (64 cases): no quiet grace and no sharing refresh keep.
    #[test]
    fn exhaustive_one_host_eligibility_table() {
        let at = 100_000;
        let mut checked = 0;
        for foreground in [false, true] {
            for playing in [false, true] {
                for holding in [false, true] {
                    for paused_service in [false, true] {
                        let any_open_reason = foreground || playing || holding || paused_service;
                        for sharing_refresh in [false, true] {
                            for has_open_line in [false, true] {
                                let input = GateInput {
                                    foreground,
                                    playing,
                                    holding,
                                    paused_service,
                                    one_host: true,
                                    stay_away: false,
                                    has_open_line,
                                    at_ms: at,
                                    leave_by_ms: 0,
                                    reply_until_ms: None,
                                    sharing: sharing_refresh,
                                    refresh: sharing_refresh,
                                    retained_until_ms: sharing_refresh.then_some(at + 20_000),
                                };
                                let d = decide(&input);
                                assert_eq!(
                                    d.may_open, any_open_reason,
                                    "may_open mismatch for {input:?}"
                                );
                                assert_eq!(
                                    d.unlimited, any_open_reason,
                                    "unlimited mismatch for {input:?}"
                                );
                                assert_eq!(
                                    d.keep_until_ms, None,
                                    "one-host has no finite keep outside leave_by for {input:?}"
                                );
                                checked += 1;
                            }
                        }
                    }
                }
            }
        }
        assert_eq!(checked, 64);
    }

    /// One-host has only the leave-in-progress keep (<= 2 s on an open line);
    /// sharing refresh/retained never keep or open in one-host; steer mode is unchanged.
    #[test]
    fn one_host_only_keeps_leave_and_steer_mode_is_unchanged() {
        // 1. Cold headless process start -> cannot open or keep.
        let cold = decide(&base());
        assert_eq!(cold, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 2. One-host sharing write refresh with open OR closed line -> never keeps or opens.
        for has_open_line in [false, true] {
            let refresh = decide(&GateInput {
                sharing: true,
                refresh: true,
                retained_until_ms: Some(125_000),
                has_open_line,
                ..base()
            });
            assert_eq!(refresh, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });
        }

        // 3. One-host leave_by window: keeps open line to write "leaving", never opens if closed.
        let leave_open = decide(&GateInput {
            leave_by_ms: 102_000,
            has_open_line: true,
            ..base()
        });
        assert_eq!(leave_open, GateDecision { may_open: false, keep_until_ms: Some(102_000), unlimited: false });
        let leave_closed = decide(&GateInput {
            leave_by_ms: 102_000,
            has_open_line: false,
            ..base()
        });
        assert_eq!(leave_closed, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 4. One-host stay_away (after leaving / swipe-away) blocks even open line or paused_service.
        let stay_away = decide(&GateInput {
            stay_away: true,
            has_open_line: true,
            paused_service: true,
            ..base()
        });
        assert_eq!(stay_away, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 5. Steer mode (!one_host): unchanged (reply hold, sharing refresh, and retained still apply).
        let steer_reply = decide(&GateInput {
            one_host: false,
            reply_until_ms: Some(109_000),
            has_open_line: true,
            ..base()
        });
        assert_eq!(steer_reply, GateDecision { may_open: false, keep_until_ms: Some(109_000), unlimited: false });
        let steer_refresh = decide(&GateInput {
            one_host: false,
            sharing: true,
            refresh: true,
            has_open_line: false,
            ..base()
        });
        assert_eq!(steer_refresh, GateDecision { may_open: false, keep_until_ms: Some(130_000), unlimited: false });
        let steer_retained = decide(&GateInput {
            one_host: false,
            sharing: true,
            refresh: false,
            retained_until_ms: Some(120_000),
            has_open_line: false,
            ..base()
        });
        assert_eq!(steer_retained, GateDecision { may_open: false, keep_until_ms: Some(120_000), unlimited: false });
    }
}
