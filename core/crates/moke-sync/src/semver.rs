// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

//! Zero-allocation arbitrary-precision SemVer 2.0.0 comparator for release update checks.

use std::cmp::Ordering;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct SemVer<'a> {
    major: &'a str,
    minor: &'a str,
    patch: &'a str,
    prerelease: Option<&'a str>,
}

fn is_ascii_digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

fn is_ident_chars(s: &str, allow_hyphen: bool) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || (allow_hyphen && b == b'-'))
}

/// Compare two non-empty ASCII decimal strings numerically without integer width limits.
fn cmp_decimal(a: &str, b: &str) -> Ordering {
    let a_norm = a.trim_start_matches('0');
    let b_norm = b.trim_start_matches('0');
    a_norm
        .len()
        .cmp(&b_norm.len())
        .then_with(|| a_norm.cmp(b_norm))
}

impl<'a> SemVer<'a> {
    fn parse(raw: &'a str) -> Option<Self> {
        let trimmed = raw.trim();
        let body = trimmed
            .strip_prefix('v')
            .or_else(|| trimmed.strip_prefix('V'))
            .unwrap_or(trimmed);

        let (without_build, build) = match body.split_once('+') {
            Some((lhs, rhs)) => (lhs, Some(rhs)),
            None => (body, None),
        };
        if let Some(b) = build
            && (b.is_empty() || !b.split('.').all(|seg| is_ident_chars(seg, true)))
        {
            return None;
        }

        let (core, prerelease) = match without_build.split_once('-') {
            Some((lhs, rhs)) => (lhs, Some(rhs)),
            None => (without_build, None),
        };
        if let Some(pre) = prerelease
            // Matches `[0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*` in UpdateChecker.kt.
            && (pre.is_empty() || !pre.split('.').all(|seg| is_ident_chars(seg, false)))
        {
            return None;
        }

        let mut nums = core.split('.');
        let major = nums.next()?;
        let minor = nums.next()?;
        let patch = nums.next()?;
        if nums.next().is_some()
            || !is_ascii_digits(major)
            || !is_ascii_digits(minor)
            || !is_ascii_digits(patch)
        {
            return None;
        }

        Some(Self {
            major,
            minor,
            patch,
            prerelease,
        })
    }
}

impl Ord for SemVer<'_> {
    fn cmp(&self, other: &Self) -> Ordering {
        cmp_decimal(self.major, other.major)
            .then_with(|| cmp_decimal(self.minor, other.minor))
            .then_with(|| cmp_decimal(self.patch, other.patch))
            .then_with(|| match (self.prerelease, other.prerelease) {
                (None, None) => Ordering::Equal,
                (None, Some(_)) => Ordering::Greater,
                (Some(_), None) => Ordering::Less,
                (Some(lp), Some(rp)) => {
                    let mut li = lp.split('.');
                    let mut ri = rp.split('.');
                    loop {
                        match (li.next(), ri.next()) {
                            (None, None) => return Ordering::Equal,
                            (None, Some(_)) => return Ordering::Less,
                            (Some(_), None) => return Ordering::Greater,
                            (Some(l), Some(r)) => {
                                let ord = match (is_ascii_digits(l), is_ascii_digits(r)) {
                                    (true, true) => cmp_decimal(l, r),
                                    (true, false) => Ordering::Less,
                                    (false, true) => Ordering::Greater,
                                    (false, false) => l.cmp(r),
                                };
                                if ord != Ordering::Equal {
                                    return ord;
                                }
                            }
                        }
                    }
                }
            })
    }
}

impl PartialOrd for SemVer<'_> {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// Returns `true` when `candidate` is strictly newer than `current` per SemVer 2.0.0.
/// Unparseable version strings never report an update (`false`).
pub fn is_version_newer(candidate: &str, current: &str) -> bool {
    let Some(left) = SemVer::parse(candidate) else {
        return false;
    };
    let Some(right) = SemVer::parse(current) else {
        return false;
    };
    left > right
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReleaseCandidate {
    pub tag: String,
    pub url: String,
    pub prerelease: bool,
    pub draft: bool,
}

/// Select the highest-precedence non-draft release from `entries`, honoring `include_prerelease`.
pub fn pick_latest_release(
    entries: &[ReleaseCandidate],
    include_prerelease: bool,
) -> Option<ReleaseCandidate> {
    let usable: Vec<&ReleaseCandidate> = entries
        .iter()
        .filter(|e| !e.draft && (include_prerelease || !e.prerelease) && !e.tag.trim().is_empty())
        .collect();

    let mut best: Option<(&ReleaseCandidate, SemVer<'_>)> = None;
    for item in &usable {
        if let Some(ver) = SemVer::parse(&item.tag)
            && best.as_ref().is_none_or(|(_, cur)| ver > *cur)
        {
            best = Some((item, ver));
        }
    }
    best.map(|(e, _)| (*e).clone())
        .or_else(|| usable.first().map(|e| (*e).clone()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_all_update_checker_cases() {
        assert!(is_version_newer("0.1.17", "0.1.16"));
        assert!(!is_version_newer("0.1.16", "0.1.16"));
        assert!(is_version_newer("0.1.17", "0.1.17-rc.1"));
        assert!(!is_version_newer("0.1.17-rc.1", "0.1.17"));
        assert!(is_version_newer("0.1.17-rc.3", "0.1.17-rc.2"));
        assert!(is_version_newer("0.1.17-rc.2", "0.1.17-rc.1"));
        assert!(is_version_newer("0.1.17-beta.11", "0.1.17-beta.2"));
        assert!(is_version_newer("0.1.17-rc.1", "0.1.17-rc"));
        assert!(!is_version_newer("0.1.17-1", "0.1.17-alpha"));
        assert!(!is_version_newer("0.1.16", "0.1.17-rc.1"));
        assert!(!is_version_newer("latest", "0.1.16"));
        assert!(!is_version_newer("0.1.17", "debug"));
        // Huge numbers beyond u64::MAX
        assert!(is_version_newer(
            "1.0.99999999999999999999999999999",
            "1.0.99999999999999999999999999998"
        ));
    }

    #[test]
    fn picks_highest_semver_ignoring_drafts_and_prerelease_filter() {
        let entries = vec![
            ReleaseCandidate {
                tag: "v0.2.6-rc.1".into(),
                url: "u-rc".into(),
                prerelease: true,
                draft: false,
            },
            ReleaseCandidate {
                tag: "v0.2.5".into(),
                url: "u-25".into(),
                prerelease: false,
                draft: false,
            },
            ReleaseCandidate {
                tag: "v0.2.7".into(),
                url: "u-draft".into(),
                prerelease: false,
                draft: true,
            },
        ];
        assert_eq!(pick_latest_release(&entries, false).unwrap().tag, "v0.2.5");
        assert_eq!(
            pick_latest_release(&entries, true).unwrap().tag,
            "v0.2.6-rc.1"
        );
    }
}
