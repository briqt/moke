// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Deadlines that include suspend are distinct from budgets for runnable work.
use std::time::Duration;

#[derive(Copy, Clone, Debug, Default, Eq, PartialEq)]
pub struct Sample {
    pub elapsed: Duration,
    pub runnable: Duration,
}

pub trait Clock: Send + Sync {
    fn sample(&self) -> Sample;
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Deadline {
    Elapsed(Duration),
    Runnable(Duration),
}

impl Deadline {
    pub fn remaining(self, now: Sample) -> Duration {
        match self {
            Self::Elapsed(t) => t.saturating_sub(now.elapsed),
            Self::Runnable(t) => t.saturating_sub(now.runnable),
        }
    }
}

#[derive(Default, Copy, Clone)]
pub struct ResumeFacts {
    pub permission: bool,
    pub current_generation: bool,
    pub operations_checked: bool,
    pub leases_checked: bool,
}

#[derive(Copy, Clone, Debug, Eq, PartialEq)]
pub enum Wake {
    Reconcile,
    Revoke,
    FireOnce,
    Wait(Duration),
}

impl ResumeFacts {
    pub fn wake(self, deadline: Deadline, now: Sample) -> Wake {
        if !self.permission || !self.current_generation {
            return Wake::Revoke;
        }
        if !self.operations_checked || !self.leases_checked {
            return Wake::Reconcile;
        }
        let left = deadline.remaining(now);
        if left.is_zero() {
            Wake::FireOnce
        } else {
            Wake::Wait(left)
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum ServiceTimeout {
    ReleaseSessionLocks,
    InterruptTransfers,
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn resume_checks_authority_before_expiry() {
        let now = Sample {
            elapsed: Duration::from_secs(90),
            runnable: Duration::from_secs(2),
        };
        let t = Duration::from_secs(3);
        let mut f = ResumeFacts {
            permission: true,
            current_generation: true,
            ..Default::default()
        };
        assert_eq!(f.wake(Deadline::Elapsed(t), now), Wake::Reconcile);
        f.operations_checked = true;
        f.leases_checked = true;
        assert_eq!(f.wake(Deadline::Elapsed(t), now), Wake::FireOnce);
        assert_eq!(
            f.wake(Deadline::Runnable(t), now),
            Wake::Wait(Duration::from_secs(1))
        );
        f.current_generation = false;
        assert_eq!(f.wake(Deadline::Elapsed(t), now), Wake::Revoke);
    }
}
