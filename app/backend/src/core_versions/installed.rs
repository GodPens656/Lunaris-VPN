//! Read-only fingerprints. Unknown/replaced files are never executed or called “current”.
//! Labels belong to these exact bytes, not to the app version or the selection setting.
use super::{Item, Local, Platform, RowId};
use crate::concord_package;
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::{ErrorKind, Read},
    path::Path,
};

struct Fingerprint(Platform, &'static str, &'static str);
// Published pins: scripts/fetch_core.py. Custom Go adapters: scripts/build_flclash_android.py.
// libbox values are the AAR's native libraries, not the hash of the enclosing AAR.
// Keep the previous release recognizable after a partial desktop upgrade.
const SING: &[Fingerprint] = &[
    Fingerprint(
        Platform::Windows,
        "221a7ecb4e3caa723f77976ed4e085d625f54d776d1425492aeef4a90cb814d6",
        "1.14.11",
    ),
    Fingerprint(
        Platform::Windows,
        "8f30682ee198855440d2a7fe070d5d3653793b2d01bb8c85eea88f93bbe7c8b9",
        "1.14.4",
    ),
];
const BOX: &[Fingerprint] = &[
    Fingerprint(
        Platform::AndroidArm64,
        "10a98212dbec0f1701c9f29c9d77cd94453fb9459eebeade9226b602a8c4e0b1",
        "1.14.10",
    ),
    Fingerprint(
        Platform::AndroidX64,
        "7ad58f0021190e80b988b22e5c529c3edad7d585fee4c9aff5a8376587d739e8",
        "1.14.10",
    ),
    Fingerprint(
        Platform::AndroidArm64,
        "5d554586b5d7643e69cd07794722f9e6658c62e04735da9193cf7f1c423aef8e",
        "1.14.4",
    ),
    Fingerprint(
        Platform::AndroidArm64,
        "f925f21c802085f67ea1cfbc35b1622a0ee4a11f9cac810fbfa02d5e9e50f6b7",
        "1.14.4",
    ),
];
const XRAY: &[Fingerprint] = &[
    Fingerprint(
        Platform::Windows,
        "ae822a90c80378365c4656b6606b3f226d36aa7cd4c1255c37fb8f031fcab3eb",
        "26.12.22",
    ),
    Fingerprint(
        Platform::AndroidArm64,
        "d52e809bb9371a3a98902352c46f39f8d13fd13a1610bf583633da4cc044a523",
        "26.12.22",
    ),
    Fingerprint(
        Platform::AndroidX64,
        "34c7aec256ba06c36b93e8fe7e251acf2da7de95ffdeb7f04bb2683bad1e6a88",
        "26.12.22",
    ),
    Fingerprint(
        Platform::Windows,
        "1ca7a2cf61ba2c5d20b21a80d405b57933939751081cb289f07bd8ddf7cc3185",
        "26.11.9",
    ),
    Fingerprint(
        Platform::AndroidArm64,
        "dbfe83c136ebb58635f5ad4e21d1df077473aa6fc4bfa1b7ee193516d0af8255",
        "26.11.9",
    ),
    Fingerprint(
        Platform::AndroidX64,
        "63ba44d391e1bfd4061fad9584ed171671b5928b91128001bf4921e8cb9b46aa",
        "26.11.9",
    ),
];
const MIHOMO: &[Fingerprint] = &[
    Fingerprint(
        Platform::Windows,
        "b52a72e207ada0074425e75e7bdf8c0cfdf30d5db507a6d9bc52acd7efa1a74b",
        "1.19.36",
    ),
    Fingerprint(
        Platform::Windows,
        "5a0231811a80b27477ebdee15684b41946d01afbd2114534e9a4b256125ca147",
        "1.19.34",
    ),
];
const BRIDGE: &[Fingerprint] = &[
    Fingerprint(
        Platform::Windows,
        "1c201d376207f4079f3f4c28cef0ec2433a2f66d00f74c7e331fb15b3664424c",
        "1.19.36",
    ),
    Fingerprint(
        Platform::AndroidArm64,
        "68b542510d6440056909948001902633136d75c48abc4a6a3cdf7168d08c4897",
        "1.19.36",
    ),
    Fingerprint(
        Platform::Windows,
        "866ee89af2ea5c47f228dc3f2f5b876439270d2997928b9b5cfcb560d109b36f",
        "1.19.34",
    ),
    Fingerprint(
        Platform::AndroidArm64,
        "ded21a295bba4812d94eccad07232a765e995d7c5a265bf841bf17a4fef65a83",
        "1.19.34",
    ),
];
const UNKNOWN: &str = "Версию файла не удалось подтвердить по контрольной сумме этой сборки.";
fn fingerprint(
    platform: Platform,
    root: Option<&Path>,
    file: &str,
    known: &[Fingerprint],
) -> Local {
    const CAP: u64 = 128 * 1024 * 1024;
    let Some(root) = root.filter(|p| p.is_absolute()) else {
        return Local::Unknown("Каталог штатных ядер недоступен.");
    };
    let path = root.join(file);
    match fs::symlink_metadata(&path) {
        Ok(m) if m.is_file() && m.len() > 0 && m.len() <= CAP => {
            #[cfg(windows)]
            {
                use std::os::windows::fs::MetadataExt;
                if m.file_attributes() & 0x400 != 0 {
                    return Local::Unknown(UNKNOWN);
                }
            }
        }
        Err(e) if e.kind() == ErrorKind::NotFound => {
            return Local::Missing("Файл не найден в этой установке.")
        }
        _ => return Local::Unknown(UNKNOWN),
    }
    let Ok(f) = fs::File::open(path) else {
        return Local::Unknown(UNKNOWN);
    };
    let mut sha = Sha256::new();
    if !matches!(std::io::copy(&mut f.take(CAP+1),&mut sha),Ok(n) if n>0 && n<=CAP) {
        return Local::Unknown(UNKNOWN);
    }
    let digest = format!("{:x}", sha.finalize());
    known
        .iter()
        .find(|f| f.0 == platform && f.1 == digest)
        .map_or(Local::Unknown(UNKNOWN), |f| Local::Verified(f.2))
}

pub(super) fn inventory(
    platform: Platform,
    root: Option<&Path>,
    optional: Option<&Path>,
    phase: &str,
) -> Vec<Item> {
    let win = platform == Platform::Windows;
    let mut items = Vec::new();
    let mut read = |id, name, tbl| {
        items.push(Item {
            id,
            local: fingerprint(platform, root, name, tbl),
        })
    };
    if win {
        read(RowId::Sing, "sing-box.exe", SING)
    } else {
        read(RowId::Box, "libbox.so", BOX)
    }
    read(
        RowId::Xray,
        if win { "xray.exe" } else { "libxray.so" },
        XRAY,
    );
    if win {
        read(RowId::Mihomo, "mihomo.exe", MIHOMO);
        read(RowId::Adapter, "FlClashCore.exe", BRIDGE)
    } else {
        read(RowId::Mihomo, "liblunaris_mihomo.so", BRIDGE)
    }
    let local = match optional {
        None => Local::Missing("Дополнительный пакет недоступен для этой установки."),
        Some(_) if phase == "downloading" => {
            Local::Unknown("Пакет ещё скачивается; проверку можно повторить после установки.")
        }
        Some(dir) if concord_package::installed(dir, !win) => {
            Local::Verified(concord_package::package_version(!win))
        }
        Some(_) if phase == "installed" || phase == "error" => {
            Local::Unknown("Пакет Concord не установлен или не прошёл проверку целостности.")
        }
        _ => Local::Missing("Дополнительный пакет не установлен."),
    };
    items.push(Item {
        id: RowId::Concord,
        local,
    });
    items
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn missing_modified_and_exact_files_are_distinguished() {
        let d = tempfile::tempdir().unwrap();
        assert!(matches!(
            fingerprint(Platform::Windows, Some(d.path()), "sample", SING),
            Local::Missing(_)
        ));
        fs::write(d.path().join("sample"), b"abc").unwrap();
        assert!(matches!(
            fingerprint(Platform::Windows, Some(d.path()), "sample", SING),
            Local::Unknown(_)
        ));
        assert!(matches!(
            fingerprint(
                Platform::Windows,
                Some(d.path()),
                "sample",
                &[Fingerprint(
                    Platform::Windows,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    "9.8.7"
                )]
            ),
            Local::Verified("9.8.7")
        ));
    }
    #[test]
    fn local_build_pins_match_inventory() {
        assert_eq!(SING[0].2, crate::SING_BOX);
        assert_eq!(BOX[0].2, crate::LIBBOX);
        assert_eq!(XRAY[0].2, crate::XRAY);
        assert_eq!(MIHOMO[0].2, crate::MIHOMO);
        assert_eq!(BRIDGE[0].2, crate::MIHOMO);
    }
}
