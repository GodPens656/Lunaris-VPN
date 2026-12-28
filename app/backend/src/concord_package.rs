//! Pinned optional Concord distribution. None of the large components live in a Lunaris installer.
//! Call only after explicit user intent. No subscription-supplied URLs, latest manifests or update hooks.
//! The pinned raw Windows core is a USER process only. Never pass this package to the TUN service.
use crate::Result;
use futures_util::StreamExt;
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

pub const WINDOWS_VERSION: &str = "0.1.1+3";
pub const WINDOWS_DOWNLOAD_BYTES: u64 = 47_321_600;
pub const ANDROID_VERSION: &str = "FlClash 0.9.7 (75f4014)";
const CANCELLED: &str = "Загрузка Concord отменена.";
const BAD_DIGEST: &str = "Файл Concord не прошёл проверку целостности.";
const UNSAFE_DIR: &str = "Каталог Concord недоступен или небезопасен.";
const BAD_IMAGE: &str = "Пакет Concord не соответствует платформе или повреждён.";
const IO_ERROR: &str =
    "Не удалось записать или прочитать пакет Concord. Проверьте свободное место.";
const CHUNK: usize = 64 * 1024;

#[derive(Clone, Copy, PartialEq, Eq)]
enum ImageKind {
    PeX64,
    ElfArm64,
    ElfX64,
}

#[derive(Clone, Copy)]
struct Member {
    file: &'static str,
    bytes: u64,
    sha: &'static str,
    image: ImageKind,
    // These are exact local header offsets, not arbitrary archive-controlled paths.
    zip: Option<(&'static str, u64, u64)>,
}

struct Package {
    directory: &'static str,
    url: &'static str,
    bytes: u64,
    sha: &'static str,
    members: &'static [Member],
}

// Official GitHub release digest, file identity, and PE architecture checked independently.
const WIN_SHA: &str = "f1f4bdc92fa0b06cf4cd639998fe8493a400c2288c431529c981d642d58d674b";
static WIN: Package = Package {
    directory: "windows-x64-0.1.1.3",
    url: "https://github.com/concord-net/concord/releases/download/v0.1.1%2B3/concord-v0.1.1.3-x86_64-pc-windows-msvc.exe",
    bytes: WINDOWS_DOWNLOAD_BYTES, sha: WIN_SHA,
    members: &[Member { file:"concord.exe", bytes: WINDOWS_DOWNLOAD_BYTES, sha:WIN_SHA, image: ImageKind::PeX64, zip: None }],
};

// Upstream release v0.9.7: concord gitlink 75f4014f32e149732979cf167485820199263400.
// APK is never installed. Only the core is retained. The app supplies its small C-ABI bridge.
static ARM64: Package = Package {
    directory:"android-arm64-flclash-0.9.7",
    url:"https://github.com/concord-net/FlClash/releases/download/v0.9.7/FlClash-0.9.7-android-arm64.apk",
    bytes:49_893_320, sha:"691d481b8d6737070501470db54590cee123d3730170466b35f1615f61a8d5ce",
    members:&[
        Member { file:"libconcord.so", bytes:35_673_192, sha:"3fe271dcb0bec13a0e6006a6b19ca7ebf1a8da2eb5222a01170e5cdee573e5bc", image:ImageKind::ElfArm64,
            zip:Some(("lib/arm64-v8a/libconcord.so", 11_326_379, 16_358_604)) },

    ],
};
static AMD64: Package = Package {
    directory:"android-x64-flclash-0.9.7",
    url:"https://github.com/concord-net/FlClash/releases/download/v0.9.7/FlClash-0.9.7-android-amd64.apk",
    bytes:51_887_588, sha:"a23b66c6728c21e57736a3078ced6ac3116ade52fdd92ee62e906143f2c669d8",
    members:&[
        Member { file:"libconcord.so", bytes:40_437_232, sha:"b3d02208d033a35d4efe759fde803fa8690db40aca63252106be704902db4ca9", image:ImageKind::ElfX64,
            zip:Some(("lib/x86_64/libconcord.so", 11_727_202, 17_159_518)) },

    ],
};

fn target(android: bool) -> Result<&'static Package> {
    if android && cfg!(target_arch = "aarch64") {
        Ok(&ARM64)
    } else if android && cfg!(target_arch = "x86_64") {
        Ok(&AMD64)
    } else if !android && cfg!(all(windows, target_arch = "x86_64")) {
        Ok(&WIN)
    } else {
        Err("Concord не поддерживает эту архитектуру.".into())
    }
}
pub fn package_version(android: bool) -> &'static str {
    if android {
        ANDROID_VERSION
    } else {
        WINDOWS_VERSION
    }
}
pub fn download_bytes(android: bool) -> u64 {
    target(android).map_or(0, |p| p.bytes)
}
fn check_cancel(cancel: &AtomicBool) -> Result<()> {
    if cancel.load(Ordering::Acquire) {
        Err(CANCELLED.into())
    } else {
        Ok(())
    }
}

#[cfg(windows)]
fn is_link(meta: &fs::Metadata) -> bool {
    use std::os::windows::fs::MetadataExt;
    meta.file_attributes() & 0x400 != 0
}
#[cfg(not(windows))]
fn is_link(meta: &fs::Metadata) -> bool {
    meta.file_type().is_symlink()
}

// Keep ancestors pinned against rename/reparse changes across validation and use.
// On Android the root is the app's internal noBackupFilesDir, never external storage.
struct HeldDirs {
    _keep: Vec<File>,
}
impl HeldDirs {
    fn new() -> Self {
        Self { _keep: Vec::new() }
    }
    fn hold(&mut self, p: &Path) -> Result<()> {
        let md = fs::symlink_metadata(p).map_err(|_| UNSAFE_DIR)?;
        if !md.is_dir() || is_link(&md) {
            return Err(UNSAFE_DIR.into());
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            // FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE, no FILE_SHARE_DELETE;
            // open link itself, never follow Windows junctions (incl. junctions to files).
            let f = OpenOptions::new()
                .access_mode(0x80)
                .share_mode(3)
                .custom_flags(0x0200_0000 | 0x0020_0000)
                .open(p)
                .map_err(|_| UNSAFE_DIR)?;
            let md = f.metadata().map_err(|_| UNSAFE_DIR)?;
            if !md.is_dir() || is_link(&md) {
                return Err(UNSAFE_DIR.into());
            }
            self._keep.push(f);
        }
        Ok(())
    }
}
fn checked_dir(p: &Path, create: bool) -> Result<()> {
    if create {
        match fs::create_dir(p) {
            Ok(()) => {}
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
            Err(_) => return Err(UNSAFE_DIR.into()),
        }
    }
    let md = fs::symlink_metadata(p).map_err(|_| UNSAFE_DIR)?;
    if !md.is_dir() || is_link(&md) {
        return Err(UNSAFE_DIR.into());
    }
    Ok(())
}
fn base(root: &Path, create: bool) -> Result<(PathBuf, HeldDirs)> {
    if !root.is_absolute()
        || root
            .components()
            .any(|c| matches!(c, std::path::Component::ParentDir))
    {
        return Err(UNSAFE_DIR.into());
    }
    let mut held = HeldDirs::new();
    #[cfg(windows)]
    {
        // Bound to a local absolute drive path, not UNC/device namespace or remote SMB.
        // Lock each component from the drive root. On non-Windows /data may be managed by Android.
        use std::path::{Component, Prefix};
        if !matches!(root.components().next(),Some(Component::Prefix(p)) if matches!(p.kind(),Prefix::Disk(_) | Prefix::VerbatimDisk(_)))
        {
            return Err(UNSAFE_DIR.into());
        }
        let mut ancestors: Vec<&Path> = root.ancestors().collect();
        ancestors.reverse();
        for p in ancestors {
            held.hold(p)?;
        }
    }
    #[cfg(not(windows))]
    held.hold(root)?;
    let mut b = root.to_path_buf();
    for component in ["optional-cores", "concord"] {
        b.push(component);
        checked_dir(&b, create)?;
        held.hold(&b)?;
    }
    Ok((b, held))
}

fn open_regular(p: &Path) -> Result<File> {
    let a = fs::symlink_metadata(p).map_err(|_| BAD_DIGEST)?;
    if !a.is_file() || is_link(&a) {
        return Err(BAD_DIGEST.into());
    }
    let mut opts = OpenOptions::new();
    opts.read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        opts.share_mode(1).custom_flags(0x0020_0000);
    }
    #[cfg(target_os = "android")]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(0x20000);
    } // O_NOFOLLOW on the supported Linux ABIs
    let f = opts.open(p).map_err(|_| BAD_DIGEST)?;
    let md = f.metadata().map_err(|_| BAD_DIGEST)?;
    if !md.is_file() || is_link(&md) {
        return Err(BAD_DIGEST.into());
    }
    Ok(f)
}
fn exclusive(p: &Path) -> Result<File> {
    let mut opts = OpenOptions::new();
    opts.create_new(true).write(true).read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        opts.share_mode(0);
    }
    opts.open(p).map_err(|_| IO_ERROR.into())
}
fn inspect_image(f: &mut File, image: ImageKind) -> Result<()> {
    f.seek(SeekFrom::Start(0)).map_err(|_| BAD_IMAGE)?;
    let mut h = [0; 64];
    f.read_exact(&mut h).map_err(|_| BAD_IMAGE)?;
    match image {
        ImageKind::PeX64 => {
            if &h[..2] != b"MZ" {
                return Err(BAD_IMAGE.into());
            }
            let pe = u32::from_le_bytes(h[60..64].try_into().unwrap());
            if !(64..=1_048_576).contains(&pe) {
                return Err(BAD_IMAGE.into());
            }
            f.seek(SeekFrom::Start(pe.into())).map_err(|_| BAD_IMAGE)?;
            let mut s = [0; 26];
            f.read_exact(&mut s).map_err(|_| BAD_IMAGE)?;
            if &s[..4] != b"PE\0\0" || s[4..6] != [0x64, 0x86] || s[24..26] != [0x0b, 0x02] {
                return Err(BAD_IMAGE.into());
            }
        }
        ImageKind::ElfArm64 | ImageKind::ElfX64 => {
            let machine = if image == ImageKind::ElfArm64 {
                183u16
            } else {
                62u16
            };
            if &h[..6] != b"\x7fELF\x02\x01"
                || h[16..18] != [3, 0]
                || h[18..20] != machine.to_le_bytes()
            {
                return Err(BAD_IMAGE.into());
            }
        }
    }
    f.seek(SeekFrom::Start(0)).map_err(|_| BAD_IMAGE)?;
    Ok(())
}

fn stream_checked(
    mut r: impl Read,
    mut w: impl Write,
    bytes: u64,
    digest: &str,
    cancel: &AtomicBool,
) -> Result<()> {
    let mut b = [0; CHUNK];
    let mut got = 0u64;
    let mut hash = Sha256::new();
    loop {
        check_cancel(cancel)?;
        let n = r.read(&mut b).map_err(|_| BAD_DIGEST)?;
        if n == 0 {
            break;
        }
        got = got
            .checked_add(n as u64)
            .filter(|n| *n <= bytes)
            .ok_or(BAD_DIGEST)?;
        hash.update(&b[..n]);
        w.write_all(&b[..n]).map_err(|_| IO_ERROR)?;
    }
    if got != bytes || format!("{:x}", hash.finalize()) != digest {
        return Err(BAD_DIGEST.into());
    }
    check_cancel(cancel)
}

fn verified_file(p: &Path, m: &Member, cancel: &AtomicBool) -> Result<File> {
    let mut f = open_regular(p)?;
    if f.metadata().map_err(|_| BAD_DIGEST)?.len() != m.bytes {
        return Err(BAD_DIGEST.into());
    }
    inspect_image(&mut f, m.image)?;
    stream_checked(&mut f, io::sink(), m.bytes, m.sha, cancel)?;
    Ok(f)
}
struct VerifiedPack {
    _dirs: HeldDirs,
    files: Vec<File>,
    path: PathBuf,
}
fn verify_pack(root: &Path, p: &Package, cancel: &AtomicBool) -> Result<VerifiedPack> {
    let (b, mut dirs) = base(root, false)?;
    let d = b.join(p.directory);
    dirs.hold(&d)?;
    // Do not run even the correct Windows exe beside an unpinned DLL. Android
    // also rejects unexpected libraries, notably optional third-party plugins.
    for e in fs::read_dir(&d).map_err(|_| UNSAFE_DIR)? {
        let n = e.map_err(|_| UNSAFE_DIR)?.file_name();
        if !p.members.iter().any(|m| n == m.file) {
            return Err(UNSAFE_DIR.into());
        }
    }
    let mut files = Vec::new();
    for m in p.members {
        files.push(verified_file(&d.join(m.file), m, cancel)?);
    }
    Ok(VerifiedPack {
        _dirs: dirs,
        files,
        path: d,
    })
}
pub fn installed(root: &Path, android: bool) -> bool {
    target(android)
        .and_then(|p| verify_pack(root, p, &AtomicBool::new(false)))
        .is_ok()
}
pub fn windows_installed(root: &Path) -> bool {
    installed(root, false)
}
pub struct VerifiedWindowsCore {
    path: PathBuf,
    _hold: VerifiedPack,
}
impl VerifiedWindowsCore {
    pub fn path(&self) -> &Path {
        &self.path
    }
}
pub fn open_verified_windows(root: &Path) -> Result<VerifiedWindowsCore> {
    let p = target(false)?;
    let hold = verify_pack(root, p, &AtomicBool::new(false))?;
    debug_assert_eq!(hold.files.len(), 1);
    Ok(VerifiedWindowsCore {
        path: hold.path.join(p.members[0].file),
        _hold: hold,
    })
}

fn ok_redirect(u: &url::Url) -> bool {
    u.scheme() == "https"
        && u.port_or_known_default() == Some(443)
        && u.username().is_empty()
        && u.password().is_none()
        && u.fragment().is_none()
        && matches!(
            u.host_str(),
            Some(
                "release-assets.githubusercontent.com"
                    | "objects.githubusercontent.com"
                    | "github-releases.githubusercontent.com"
            )
        )
}
async fn cancelled(cancel: &AtomicBool) {
    while !cancel.load(Ordering::Acquire) {
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}
async fn download<F: Fn(u64, u64)>(
    p: &Package,
    out: &mut File,
    cancel: &AtomicBool,
    progress: &F,
) -> Result<()> {
    check_cancel(cancel)?;
    let http = reqwest::Client::builder()
        .https_only(true)
        .user_agent("LunarisClient/optional-core")
        .redirect(reqwest::redirect::Policy::custom(|a| {
            if a.previous().len() <= 3 && ok_redirect(a.url()) {
                a.follow()
            } else {
                a.error("redirect refused")
            }
        }))
        .connect_timeout(Duration::from_secs(12))
        .timeout(Duration::from_secs(600))
        .build()
        .map_err(|_| "Не удалось подготовить безопасную загрузку.")?;
    let request = http
        .get(p.url)
        .header(reqwest::header::ACCEPT_ENCODING, "identity");
    let response = tokio::select! {
        biased; _=cancelled(cancel)=>return Err(CANCELLED.into()),
        r=request.send()=>r.map_err(|_|"Не удалось скачать Concord с GitHub. Проверьте подключение и повторите.")?
    };
    if response.status() != reqwest::StatusCode::OK {
        return Err("Пакет Concord недоступен на GitHub. Повторите позже.".into());
    }
    if response.content_length().is_some_and(|len| len != p.bytes) {
        return Err(BAD_DIGEST.into());
    }
    let mut stream = response.bytes_stream();
    let mut got = 0u64;
    let mut hash = Sha256::new();
    let mut last = 0;
    loop {
        let c = tokio::select! {
            biased; _=cancelled(cancel)=>return Err(CANCELLED.into()),
            c=stream.next()=>c
        };
        let Some(c) = c else { break };
        let c = c.map_err(|_| "Загрузка Concord прервалась. Повторите попытку.")?;
        got = got
            .checked_add(c.len() as u64)
            .filter(|n| *n <= p.bytes)
            .ok_or(BAD_DIGEST)?;
        hash.update(&c);
        out.write_all(&c).map_err(|_| IO_ERROR)?;
        if got - last >= 128 * 1024 || got == p.bytes {
            progress(got, p.bytes);
            last = got
        }
    }
    if got != p.bytes || format!("{:x}", hash.finalize()) != p.sha {
        return Err(BAD_DIGEST.into());
    }
    out.flush()
        .and_then(|_| out.sync_all())
        .map_err(|_| IO_ERROR)?;
    check_cancel(cancel)
}

// We never hand a third party archive to a path-extracting API. Full archive digest,
// fixed offsets, local-header metadata, entry name and decompressed bytes are pinned.
fn extract_zip_member(
    source: &mut File,
    m: &Member,
    target: &Path,
    cancel: &AtomicBool,
) -> Result<()> {
    let (entry, off, compressed) = m.zip.ok_or(BAD_IMAGE)?;
    source.seek(SeekFrom::Start(off)).map_err(|_| BAD_IMAGE)?;
    let mut header = [0u8; 30];
    source.read_exact(&mut header).map_err(|_| BAD_IMAGE)?;
    let u16at = |n: usize| u16::from_le_bytes([header[n], header[n + 1]]) as usize;
    let u32at = |n: usize| u32::from_le_bytes(header[n..n + 4].try_into().unwrap()) as u64;
    if &header[..4] != b"PK\x03\x04"
        || u16at(6) != 0
        || u16at(8) != 8
        || u32at(18) != compressed
        || u32at(22) != m.bytes
        || u16at(26) != entry.len()
        || u16at(28) != 0
        || entry.len() > 128
    {
        return Err(BAD_IMAGE.into());
    }
    let mut name = vec![0; entry.len()];
    source.read_exact(&mut name).map_err(|_| BAD_IMAGE)?;
    if name != entry.as_bytes() {
        return Err(BAD_IMAGE.into());
    }
    let mut output = exclusive(target)?;
    let mut decoder = flate2::read::DeflateDecoder::new(source.take(compressed));
    stream_checked(&mut decoder, &mut output, m.bytes, m.sha, cancel)?;
    if decoder.total_in() != compressed {
        return Err(BAD_IMAGE.into());
    }
    output
        .flush()
        .and_then(|_| output.sync_all())
        .map_err(|_| IO_ERROR)?;
    inspect_image(&mut output, m.image)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        output
            .set_permissions(fs::Permissions::from_mode(0o400))
            .map_err(|_| IO_ERROR)?;
    }
    Ok(())
}

struct Stage<'a> {
    path: PathBuf,
    pack: &'a Package,
}
impl<'a> Stage<'a> {
    fn make(base: &Path, p: &'a Package) -> Result<Self> {
        let path = base.join(format!(".install-{}", uuid::Uuid::new_v4()));
        fs::create_dir(&path).map_err(|_| IO_ERROR)?;
        Ok(Self { path, pack: p })
    }
}
fn clean_owned_dir(d: &Path, p: &Package) {
    // No recursive deletes and no traversing links/junctions. Remove only known
    // payload filenames in a directory this worker created or deliberately moved aside.
    let Ok(md) = fs::symlink_metadata(d) else {
        return;
    };
    if !md.is_dir() || is_link(&md) {
        return;
    }
    let mut hold = HeldDirs::new();
    if hold.hold(d).is_err() {
        return;
    }
    for name in p
        .members
        .iter()
        .map(|m| m.file)
        .chain(std::iter::once("download.part"))
    {
        let path = d.join(name);
        if fs::symlink_metadata(&path).is_ok_and(|m| m.is_file() && !is_link(&m)) {
            let _ = fs::remove_file(path);
        }
    }
    drop(hold);
    let _ = fs::remove_dir(d);
}
fn clean_abandoned_stages(b: &Path, p: &Package) {
    // Called with this app's interprocess install lock, so a valid staging UUID is no
    // longer active. Only known regular payloads may be removed; unknown data remains.
    let Ok(items) = fs::read_dir(b) else { return };
    for entry in items.flatten() {
        let name = entry.file_name();
        let Some(id) = name.to_str().and_then(|n| n.strip_prefix(".install-")) else {
            continue;
        };
        if uuid::Uuid::parse_str(id).is_ok_and(|v| v.to_string() == id) {
            clean_owned_dir(&entry.path(), p);
        }
    }
}

impl Drop for Stage<'_> {
    fn drop(&mut self) {
        clean_owned_dir(&self.path, self.pack);
    }
}

fn extract(stage: &Stage<'_>, cancel: &AtomicBool) -> Result<()> {
    let p = stage.pack;
    let tmp = stage.path.join("download.part");
    let mut source = open_regular(&tmp)?;
    stream_checked(&mut source, io::sink(), p.bytes, p.sha, cancel)?;
    check_cancel(cancel)?;
    if p.members.len() == 1 && p.members[0].zip.is_none() {
        let m = &p.members[0];
        inspect_image(&mut source, m.image)?;
        // open_regular denies replacement between hashing and path use while held.
        // On Windows a rename needs FILE_SHARE_DELETE so re-verify the installed member below.
        drop(source);
        fs::rename(&tmp, stage.path.join(m.file)).map_err(|_| IO_ERROR)?;
    } else {
        for m in p.members {
            check_cancel(cancel)?;
            extract_zip_member(&mut source, m, &stage.path.join(m.file), cancel)?;
        }
        drop(source);
        fs::remove_file(&tmp).map_err(|_| IO_ERROR)?;
    }
    for m in p.members {
        let _ = verified_file(&stage.path.join(m.file), m, cancel)?;
    }
    Ok(())
}

fn publish(root: &Path, b: &Path, stage: &Stage<'_>, cancel: &AtomicBool) -> Result<()> {
    check_cancel(cancel)?;
    let p = stage.pack;
    let dest = b.join(p.directory);
    let backup = match fs::symlink_metadata(&dest) {
        Ok(md) if md.is_dir() && !is_link(&md) => {
            // Keep a valid install untouched (including when another app instance finished first).
            if verify_pack(root, p, cancel).is_ok() {
                return Ok(());
            }
            check_cancel(cancel)?;
            let previous = b.join(format!(".previous-{}", uuid::Uuid::new_v4()));
            fs::rename(&dest, &previous).map_err(|_| {
                "Не удалось заменить Concord. Закройте активное подключение и повторите."
            })?;
            Some(previous)
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        _ => return Err(UNSAFE_DIR.into()),
    };
    let restore = || {
        if let Some(prev) = &backup {
            let _ = fs::rename(prev, &dest);
        }
    };
    if let Err(e) = check_cancel(cancel) {
        restore();
        return Err(e);
    }
    if fs::rename(&stage.path, &dest).is_err() {
        restore();
        return Err(IO_ERROR.into());
    }
    // Integrity recheck after directory publication prior to telling the UI it's installed.
    if let Err(e) = verify_pack(root, p, &AtomicBool::new(false)) {
        let bad = b.join(format!(".rejected-{}", uuid::Uuid::new_v4()));
        if fs::rename(&dest, &bad).is_ok() {
            restore();
            clean_owned_dir(&bad, p);
        }
        return Err(e);
    }
    if let Some(prev) = backup {
        clean_owned_dir(&prev, p);
    }
    Ok(())
}

fn lock_install(b: &Path) -> Result<File> {
    use fs2::FileExt;
    let path = b.join(".install.lock");
    let mut opts = OpenOptions::new();
    opts.read(true).write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let f = match opts.open(&path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
            let m = fs::symlink_metadata(&path).map_err(|_| UNSAFE_DIR)?;
            if !m.is_file() || is_link(&m) || m.len() != 0 {
                return Err(UNSAFE_DIR.into());
            }
            let mut opts = OpenOptions::new();
            opts.read(true).write(true);
            #[cfg(windows)]
            {
                use std::os::windows::fs::OpenOptionsExt;
                opts.custom_flags(0x0020_0000);
            }
            #[cfg(target_os = "android")]
            {
                use std::os::unix::fs::OpenOptionsExt;
                opts.custom_flags(0x20000);
            }
            opts.open(&path).map_err(|_| UNSAFE_DIR)?
        }
        Err(_) => return Err(IO_ERROR.into()),
    };
    let m = f.metadata().map_err(|_| UNSAFE_DIR)?;
    if !m.is_file() || is_link(&m) || m.len() != 0 {
        return Err(UNSAFE_DIR.into());
    }
    f.try_lock_exclusive()
        .map_err(|_| "Установка Concord уже выполняется. Дождитесь окончания и повторите.")?;
    Ok(f)
}
/// Fetch only the compiled-in artifact for this ABI. stage, checksum, validate,
/// and atomically publish all components together. Old working editions are unaffected.
pub async fn install<F>(root: &Path, android: bool, cancel: &AtomicBool, progress: F) -> Result<()>
where
    F: Fn(u64, u64) + Send + Sync,
{
    check_cancel(cancel)?;
    let p = target(android)?;
    if verify_pack(root, p, cancel).is_ok() {
        check_cancel(cancel)?;
        progress(p.bytes, p.bytes);
        return Ok(());
    }
    check_cancel(cancel)?;
    let (b, _held) = base(root, true)?;
    let _lock = lock_install(&b)?;
    clean_abandoned_stages(&b, p);
    if verify_pack(root, p, cancel).is_ok() {
        check_cancel(cancel)?;
        progress(p.bytes, p.bytes);
        return Ok(());
    }
    check_cancel(cancel)?;
    let stage = Stage::make(&b, p)?;
    progress(0, p.bytes);
    let mut tmp = exclusive(&stage.path.join("download.part"))?;
    download(p, &mut tmp, cancel, &progress).await?;
    drop(tmp);
    check_cancel(cancel)?;
    extract(&stage, cancel)?;
    publish(root, &b, &stage, cancel)?;
    Ok(())
}

#[cfg(test)]
mod tests;
