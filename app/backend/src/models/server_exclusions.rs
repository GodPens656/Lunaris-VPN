//! Explicit choices survive refreshes/edition switches. Implicit exclusions are computed
//! from current display names, never written into the user's manual exclusion list.
use super::{Profile, State};
use std::collections::HashSet;

fn russian_flag(profile: &Profile) -> bool {
    profile.name.trim_start().starts_with("🇷🇺")
}

pub(crate) struct Exclusions<'a> {
    lite: bool,
    explicit: HashSet<&'a str>,
    allowed: HashSet<&'a str>,
}

impl Exclusions<'_> {
    pub(crate) fn implicit_only(&self, p: &Profile, key: &str) -> bool {
        self.lite && russian_flag(p) && !self.allowed.contains(key) && !self.explicit.contains(key)
    }

    pub(crate) fn contains(&self, p: &Profile, key: &str) -> bool {
        self.explicit.contains(key) || self.implicit_only(p, key)
    }
}

impl State {
    pub(crate) fn exclusion_policy(&self) -> Exclusions<'_> {
        Exclusions {
            lite: self.lite_server_defaults,
            explicit: self
                .settings
                .server_exclusions
                .iter()
                .map(String::as_str)
                .collect(),
            allowed: self
                .auto_allowed_profiles
                .iter()
                .map(String::as_str)
                .collect(),
        }
    }

    /// The UI changes one row, so a concurrent import can't turn new defaults into allows.
    pub(crate) fn set_server_exclusion(&mut self, key: &str, exclude: bool) -> crate::Result<()> {
        let p = self.profiles.iter().find(|p| p.key() == key);
        if p.is_none() && (exclude || !self.settings.server_exclusions.iter().any(|k| k == key)) {
            return Err("Сервер уже удалён.".into());
        }
        let ru = p.is_some_and(russian_flag);
        self.settings.server_exclusions.retain(|k| k != key);
        self.auto_allowed_profiles.retain(|k| k != key);
        if exclude {
            self.settings.server_exclusions.push(key.to_owned());
        } else if ru {
            self.auto_allowed_profiles.push(key.to_owned());
        }
        Ok(())
    }

    /// Compatibility for API callers replacing the whole displayed list. Retaining an
    /// already implicit row is not an explicit exclusion if its flag subsequently changes.
    pub(crate) fn replace_server_exclusions(&mut self, wanted: Vec<String>) {
        let want: HashSet<&str> = wanted.iter().map(String::as_str).collect();
        let ru: Vec<String> = self
            .profiles
            .iter()
            .filter(|p| russian_flag(p))
            .map(Profile::key)
            .collect();
        let mut allowed: HashSet<String> = self.auto_allowed_profiles.drain(..).collect();
        let prior_manual: HashSet<String> = self.settings.server_exclusions.drain(..).collect();
        let mut implicit = HashSet::new();
        for key in ru {
            if self.lite_server_defaults && !allowed.contains(&key) {
                implicit.insert(key.clone());
            }
            if !want.contains(key.as_str())
                && (self.lite_server_defaults || prior_manual.contains(&key))
            {
                allowed.insert(key);
            }
        }
        allowed.retain(|k| !want.contains(k.as_str()));
        let mut seen = HashSet::new();
        self.settings.server_exclusions = wanted
            .into_iter()
            .filter(|k| {
                (!implicit.contains(k) || prior_manual.contains(k)) && seen.insert(k.clone())
            })
            .collect();
        self.auto_allowed_profiles = allowed.into_iter().collect();
        self.auto_allowed_profiles.sort_unstable();
    }

    pub(crate) fn forget_excluded_winner(&mut self) {
        let Some(key) = self.auto_server_result.as_deref() else {
            return;
        };
        let policy = self.exclusion_policy();
        if policy.explicit.contains(key)
            || (policy.lite
                && !policy.allowed.contains(key)
                && self
                    .profiles
                    .iter()
                    .any(|p| russian_flag(p) && p.key() == key))
        {
            self.auto_server_result = None;
        }
    }
}
