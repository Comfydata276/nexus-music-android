//! Pure open-vs-keep eligibility gate for the phone's live WebSocket line (P86b).
//!
//! Rule: the quiet 30 s grace and the one-host write refresh may only keep a line
//! that is already open; neither may open one, reopen one after a cut, or extend
//! a retry. A new line is opened only by a started activity (`foreground`), by the
//! local player meaning to play (`playing`), by a follower hold (`holding`, constant
//! false until a later slice supplies it), or by a valid peer-pause service
//! (`paused_service`).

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
    pub quiet_deadline_ms: Option<i64>,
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
        if !input.has_open_line {
            None
        } else if let Some(end) = input.quiet_deadline_ms {
            (end > input.at_ms).then_some(end)
        } else if input.sharing && input.refresh {
            Some(input.at_ms + WRITE_REFRESH_MS)
        } else if input.sharing {
            input.retained_until_ms.filter(|&end| end > input.at_ms)
        } else {
            None
        }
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
            quiet_deadline_ms: None,
            reply_until_ms: None,
            sharing: false,
            refresh: false,
            retained_until_ms: None,
        }
    }

    /// Oracle 1: exhaustive table over every combination of
    /// `(foreground, playing, holding, paused_service)` x `quiet_running` x `has_open_line`
    /// in one-host mode (64 cases), plus every X23 Part 1 asker.
    #[test]
    fn exhaustive_one_host_eligibility_table() {
        let at = 100_000;
        let quiet_end = at + 25_000;
        let mut checked = 0;
        for foreground in [false, true] {
            for playing in [false, true] {
                for holding in [false, true] {
                    for paused_service in [false, true] {
                        let any_open_reason = foreground || playing || holding || paused_service;
                        for quiet_running in [false, true] {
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
                                    quiet_deadline_ms: quiet_running.then_some(quiet_end),
                                    reply_until_ms: None,
                                    sharing: false,
                                    refresh: false,
                                    retained_until_ms: None,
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
                                let expected_keep = if any_open_reason {
                                    None
                                } else if has_open_line && quiet_running {
                                    Some(quiet_end)
                                } else {
                                    None
                                };
                                assert_eq!(
                                    d.keep_until_ms, expected_keep,
                                    "keep_until_ms mismatch for {input:?}"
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

    /// Oracle 1 (extended): every asker in X23 Part 1 (cold start, quiet grace, sharing
    /// write refresh, retained deadline, leave-now, stay-away, expired quiet, steer mode).
    #[test]
    fn x23_askers_and_one_host_write_refresh_never_open_without_open_line() {
        // 1. Cold headless process start (all false, no quiet, no open line) -> cannot open.
        let cold = decide(&base());
        assert_eq!(cold, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 2. Quiet grace running with NO open line (e.g. after socket cut or route change) -> cannot open or retry.
        let quiet_closed = decide(&GateInput {
            quiet_deadline_ms: Some(129_000),
            has_open_line: false,
            ..base()
        });
        assert_eq!(quiet_closed, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 3. Quiet grace running WITH open line -> may keep until quiet_deadline_ms, never may_open.
        let quiet_open = decide(&GateInput {
            quiet_deadline_ms: Some(129_000),
            has_open_line: true,
            ..base()
        });
        assert_eq!(quiet_open, GateDecision { may_open: false, keep_until_ms: Some(129_000), unlimited: false });

        // 4. Quiet grace expired even with open line AND sharing refresh -> cannot extend past 30 s.
        let quiet_expired_refresh = decide(&GateInput {
            quiet_deadline_ms: Some(100_000),
            has_open_line: true,
            sharing: true,
            refresh: true,
            retained_until_ms: Some(125_000),
            ..base()
        });
        assert_eq!(quiet_expired_refresh, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 5. One-host sharing write refresh with NO open line -> cannot open.
        let refresh_closed = decide(&GateInput {
            sharing: true,
            refresh: true,
            has_open_line: false,
            ..base()
        });
        assert_eq!(refresh_closed, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 6. One-host retained sharing deadline with NO open line -> cannot open or extend retry.
        let retained_closed = decide(&GateInput {
            sharing: true,
            refresh: false,
            retained_until_ms: Some(120_000),
            has_open_line: false,
            ..base()
        });
        assert_eq!(retained_closed, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 7. One-host sharing write refresh WITH open line and no quiet cap -> keeps open line 30 s, never opens.
        let refresh_open = decide(&GateInput {
            sharing: true,
            refresh: true,
            has_open_line: true,
            ..base()
        });
        assert_eq!(refresh_open, GateDecision { may_open: false, keep_until_ms: Some(130_000), unlimited: false });

        // 8. One-host leave_by window: keeps open line to write "leaving", never opens if closed.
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

        // 9. One-host stay_away (after swipe-away) blocks even open line or paused_service.
        let stay_away = decide(&GateInput {
            stay_away: true,
            has_open_line: true,
            quiet_deadline_ms: Some(129_000),
            paused_service: true,
            ..base()
        });
        assert_eq!(stay_away, GateDecision { may_open: false, keep_until_ms: None, unlimited: false });

        // 10. Steer mode (!one_host): unchanged (reply hold & sharing write refresh still apply).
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
    }
}
