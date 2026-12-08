pub(crate) const SOURCE: &str = "zapret2";
pub(crate) const NAME: &str = "zapret 2";

#[cfg(windows)]
pub(crate) use bundle::Bundle;

#[cfg(windows)]
mod bundle {
    use super::SOURCE;
    use crate::{models::Profile, Result};
    use serde::Deserialize;
    use serde_json::json;
    use std::{
        fs,
        path::{Path, PathBuf},
    };

    #[derive(Deserialize)]
    struct Strategy {
        name: String,
        args: Vec<String>,
    }

    pub(crate) struct Bundle {
        pub(crate) bin: PathBuf,
        strategies: Vec<Strategy>,
    }

    impl Bundle {
        pub(crate) fn load(assets: &Path) -> Option<Self> {
            let root = assets.join("core/zapret2");
            let bin = root.join("bin");
            if !bin.join("winws2.exe").is_file() {
                return None;
            }
            let strategies =
                serde_json::from_slice(&fs::read(root.join("strategies.json")).ok()?).ok()?;
            Some(Self { bin, strategies })
        }

        pub(crate) fn profiles(&self) -> Vec<Profile> {
            self.strategies
                .iter()
                .map(|strategy| Profile {
                    name: strategy.name.clone(),
                    outbound: json!({"type": SOURCE, "strategy": strategy.name}),
                    source_id: Some(SOURCE.into()),
                    options: crate::models::object(),
                })
                .collect()
        }

        pub(crate) fn args(&self, profile: &Profile) -> Result<&[String]> {
            let name = profile.outbound["strategy"].as_str().unwrap_or_default();
            self.strategies
                .iter()
                .find(|strategy| strategy.name == name)
                .map(|strategy| strategy.args.as_slice())
                .ok_or_else(|| "Стратегия zapret 2 отсутствует в комплекте приложения.".into())
        }
    }
}
