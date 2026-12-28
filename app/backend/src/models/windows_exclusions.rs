//! Windows TUN process exclusions. The privileged helper treats every supplied path
//! only as a literal routing identity: no file is opened, resolved, or executed.
const MAX_PATHS: usize = 64;
const MAX_PATH_BYTES: usize = 1024;
const MAX_TOTAL_BYTES: usize = 24 * 1024;

pub(crate) fn normalize(paths: &[String]) -> Result<Vec<String>, String> {
    if paths.len() > MAX_PATHS || paths.iter().map(|p| p.len()).sum::<usize>() > MAX_TOTAL_BYTES {
        return Err("Не более 64 путей к приложениям (всего до 24 КиБ).".into());
    }
    let mut result = Vec::new();
    let mut seen = std::collections::BTreeSet::new();
    for path in paths {
        let invalid = || "Выберите локальный EXE-файл по полному пути, например C:\\Apps\\Player.exe. Ярлыки, сетевые пути и маски не поддерживаются.".to_string();
        let value = path.replace('/', "\\");
        let bytes = value.as_bytes();
        if bytes.len() < 7
            || bytes.len() > MAX_PATH_BYTES
            || !bytes[0].is_ascii_alphabetic()
            || bytes[1..3] != *b":\\"
            || !value.to_ascii_lowercase().ends_with(".exe")
            || value[3..].chars().any(|c| c.is_control() || r#"<>:"|?*"#.contains(c))
        {
            return Err(invalid());
        }
        let mut components = value[3..].split('\\').peekable();
        while let Some(part) = components.next() {
            if part.is_empty() || part.ends_with(['.', ' ']) || part.encode_utf16().count() > 255 {
                return Err(invalid());
            }
            // Device names are not paths to application images.
            let stem = part.split('.').next().unwrap_or("").trim_end().to_ascii_uppercase();
            if matches!(stem.as_str(), "CON" | "NUL" | "PRN" | "AUX" | "CONIN$" | "CONOUT$")
                || ["COM", "LPT"].iter().any(|&prefix| {
                    stem.strip_prefix(prefix).is_some_and(|s| {
                        matches!(s, "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³")
                    })
                })
                || (components.peek().is_none() && part.eq_ignore_ascii_case(".exe"))
            {
                return Err(invalid());
            }
        }
        if seen.insert(value.to_lowercase()) {
            result.push(value);
        }
    }
    Ok(result)
}

/// sing-box's plain process_path compares case-sensitively even on Windows.
/// Compile our own literal, anchored patterns; never accept expressions from the UI.
#[cfg(any(windows, test))]
pub(crate) fn exact_patterns(paths: &[String]) -> Result<Vec<String>, String> {
    normalize(paths).map(|paths| paths.iter().map(|p| {
        let mut pattern = String::from("(?i)^");
        for ch in p.chars() {
            if r"\.+*?()|[]{}^$".contains(ch) {
                pattern.push('\\');
            }
            pattern.push(ch);
        }
        pattern.push('$');
        pattern
    }).collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn list(paths: &[&str]) -> Vec<String> { paths.iter().map(|s| s.to_string()).collect() }

    #[test]
    fn exact_local_paths_only_and_default_empty() {
        assert_eq!(normalize(&[]).unwrap(), Vec::<String>::new());
        assert_eq!(normalize(&list(&[r"C:\Игры\Плеер (x64).exe", "c:/игры/плеер (X64).EXE", r"D:\A\Tool.exe"])).unwrap(),
            list(&[r"C:\Игры\Плеер (x64).exe", r"D:\A\Tool.exe"]));
        for p in ["", "app.exe", ".exe", r"\\server\share\a.exe", r"\\?\C:\a.exe", r"\\.\pipe\p.exe",
                  r"C:app.exe", r"C:\Apps\..\app.exe", r"C:\.\a.exe", r"C:\Apps\\a.exe", r"C:\app.exe:s.exe",
                  "C:\\A\\tool\nx.exe", r"C:\A\*.exe", r"C:\A\file.lnk", r"C:\CON\tool.exe", r"C:\LPT1.exe",
                  r"C:\Com².exe", r"C:\dir.\file.exe", r"C:\dir \file.exe", r"C:\.exe"] {
            assert!(normalize(&list(&[p])).is_err(), "{p}");
        }
        assert!(normalize(&vec![r"C:\X.exe".into(); MAX_PATHS + 1]).is_err());
        assert!(normalize(&vec!["C:\\".to_owned() + &"a".repeat(252) + ".exe"]).is_err());
        let long = format!(r"C:\{}\{}\ok.exe", "x".repeat(245), "y".repeat(245));
        assert!(normalize(&vec![long; MAX_PATHS]).is_err());
    }

    #[test]
    fn process_patterns_are_anchored_literal_and_case_insensitive() {
        assert_eq!(exact_patterns(&list(&[r"C:\Apps (x86)\a+b[1].^$x{y}.exe"])).unwrap(),
                   list(&[r"(?i)^C:\\Apps \(x86\)\\a\+b\[1\]\.\^\$x\{y\}\.exe$"]));
    }
}
