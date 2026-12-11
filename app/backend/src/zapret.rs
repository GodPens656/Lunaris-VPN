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
            let bin = std::path::absolute(root.join("bin")).ok()?;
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

        pub(crate) fn args(&self, profile: &Profile) -> Result<Vec<String>> {
            let name = profile.outbound["strategy"].as_str().unwrap_or_default();
            let strategy = self
                .strategies
                .iter()
                .find(|strategy| strategy.name == name)
                .ok_or("Стратегия zapret 2 отсутствует в комплекте приложения.")?;
            strategy.args.iter().map(|arg| self.file_arg(arg)).collect()
        }

        fn file_arg(&self, arg: &str) -> Result<String> {
            let Some((option, value)) = arg.split_once('=') else {
                return Ok(arg.into());
            };
            let (marker, relative) = match option {
                "--hostlist" | "--hostlist-exclude" | "--ipset" | "--ipset-exclude" => ("", value),
                "--lua-init" if value.starts_with('@') => ("@", &value[1..]),
                _ => return Ok(arg.into()),
            };
            let path = if let Some(from_root) = relative.strip_prefix("../") {
                self.bin.parent().unwrap_or(&self.bin).join(from_root)
            } else {
                self.bin.join(relative)
            };
            if !path.is_file() {
                return Err(format!("В комплекте zapret 2 отсутствует файл {relative}."));
            }
            // winws2 handles relative list paths differently from Lua includes.
            let path = path
                .to_str()
                .ok_or("Не удалось прочитать путь к файлу zapret 2.")?
                .replace('\\', "/");
            Ok(format!("{option}={marker}{path}"))
        }
    }
}
