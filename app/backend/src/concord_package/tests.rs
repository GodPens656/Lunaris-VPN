use super::*;

fn no() -> AtomicBool {
    AtomicBool::new(false)
}
fn sha(bytes: &[u8]) -> &'static str {
    Box::leak(format!("{:x}", Sha256::digest(bytes)).into_boxed_str())
}
fn pe() -> Vec<u8> {
    let mut b = vec![0; 256];
    b[0..2].copy_from_slice(b"MZ");
    b[60..64].copy_from_slice(&128u32.to_le_bytes());
    b[128..134].copy_from_slice(b"PE\0\0\x64\x86");
    b[152..154].copy_from_slice(&[0x0b, 2]);
    b
}
fn fake_win(bytes: &[u8]) -> Package {
    let s = sha(bytes);
    Package {
        directory: "windows-test",
        url: WIN.url,
        bytes: bytes.len() as u64,
        sha: s,
        members: Box::leak(
            vec![Member {
                file: "concord.exe",
                bytes: bytes.len() as u64,
                sha: s,
                image: ImageKind::PeX64,
                zip: None,
            }]
            .into_boxed_slice(),
        ),
    }
}
fn stage_bytes<'a>(b: &Path, p: &'a Package, bytes: &[u8]) -> Stage<'a> {
    let stage = Stage::make(b, p).unwrap();
    fs::write(stage.path.join("download.part"), bytes).unwrap();
    stage
}

#[test]
fn validates_network_destinations_and_never_uses_user_urls() {
    for h in [
        "release-assets.githubusercontent.com",
        "objects.githubusercontent.com",
    ] {
        assert!(ok_redirect(
            &url::Url::parse(&format!("https://{h}/opaque?shortlived=1")).unwrap()
        ));
    }
    for u in [
        "http://release-assets.githubusercontent.com/a",
        "https://release-assets.githubusercontent.com:1443/a",
        "https://evil@release-assets.githubusercontent.com/a",
        "https://objects.githubusercontent.com.attacker.test/x",
        "https://github.com/x",
        "https://127.0.0.1/a",
        "file:///test",
    ] {
        assert!(!ok_redirect(&url::Url::parse(u).unwrap()), "{u}");
    }
    for p in [&WIN, &ARM64, &AMD64] {
        assert!(p.url.starts_with("https://github.com/concord-net/"));
        assert_eq!(p.sha.len(), 64);
    }
}
#[test]
fn denies_truncated_overlong_tampered_and_cancelled_stream() {
    let hash = sha(b"abc");
    assert!(stream_checked(&b"abc"[..], io::sink(), 3, hash, &no()).is_ok());
    for bytes in [&b"ab"[..], &b"abcd"[..], &b"abd"[..]] {
        assert!(stream_checked(bytes, io::sink(), 3, hash, &no()).is_err());
    }
    assert_eq!(
        stream_checked(&b"abc"[..], io::sink(), 3, hash, &AtomicBool::new(true)).unwrap_err(),
        CANCELLED
    );
}
#[test]
fn validates_pe_machine_and_elf_architectures() {
    let t = tempfile::tempdir().unwrap();
    let pos = t.path().join("image");
    let mut b = pe();
    fs::write(&pos, &b).unwrap();
    assert!(inspect_image(&mut File::open(&pos).unwrap(), ImageKind::PeX64).is_ok());
    b[132] = 0x4c;
    fs::write(&pos, &b).unwrap();
    assert!(inspect_image(&mut File::open(&pos).unwrap(), ImageKind::PeX64).is_err());
    let mut b = vec![0; 64];
    b[..6].copy_from_slice(b"\x7fELF\x02\x01");
    b[16] = 3;
    b[18] = 183;
    fs::write(&pos, &b).unwrap();
    assert!(inspect_image(&mut File::open(&pos).unwrap(), ImageKind::ElfArm64).is_ok());
    assert!(inspect_image(&mut File::open(&pos).unwrap(), ImageKind::ElfX64).is_err());
    b[18] = 62;
    fs::write(&pos, b).unwrap();
    assert!(inspect_image(&mut File::open(&pos).unwrap(), ImageKind::ElfX64).is_ok());
}
#[test]
fn failure_and_cancellation_leave_clean_staging_and_prior_install() {
    let t = tempfile::tempdir().unwrap();
    let root = t.path();
    let (b, _held) = base(root, true).unwrap();
    let content = pe();
    let p = fake_win(&content);
    {
        let s = stage_bytes(&b, &p, &content);
        extract(&s, &no()).unwrap();
        publish(root, &b, &s, &no()).unwrap();
    }
    let dest = b.join(p.directory);
    assert!(verify_pack(root, &p, &no()).is_ok());
    {
        let s = stage_bytes(&b, &p, b"bad");
        assert!(extract(&s, &no()).is_err());
    }
    {
        let s = stage_bytes(&b, &p, &content);
        extract(&s, &no()).unwrap();
        assert_eq!(
            publish(root, &b, &s, &AtomicBool::new(true)).unwrap_err(),
            CANCELLED
        );
    }
    assert_eq!(fs::read(dest.join("concord.exe")).unwrap(), content);
    assert_eq!(fs::read_dir(&b).unwrap().count(), 1);
    fs::write(dest.join("other.dll"), b"unexpected").unwrap();
    assert!(verify_pack(root, &p, &no()).is_err());
}
#[test]
fn repairs_known_corrupt_install_and_holds_executable_on_windows() {
    let t = tempfile::tempdir().unwrap();
    let root = t.path();
    let (b, _held) = base(root, true).unwrap();
    let content = pe();
    let p = fake_win(&content);
    let dest = b.join(p.directory);
    fs::create_dir(&dest).unwrap();
    fs::write(dest.join("concord.exe"), b"bad").unwrap();
    {
        let s = stage_bytes(&b, &p, &content);
        extract(&s, &no()).unwrap();
        publish(root, &b, &s, &no()).unwrap();
    }
    let verified = verify_pack(root, &p, &no()).unwrap();
    assert_eq!(fs::read_dir(&b).unwrap().count(), 1);
    #[cfg(windows)]
    {
        assert!(OpenOptions::new()
            .write(true)
            .open(dest.join("concord.exe"))
            .is_err());
        assert!(fs::rename(&dest, b.join("replaced")).is_err());
    }
    drop(verified);
}
#[test]
fn rejects_unexpected_install_directory_type_and_other_abis() {
    let t = tempfile::tempdir().unwrap();
    fs::write(t.path().join("optional-cores"), b"bad").unwrap();
    assert!(base(t.path(), true).is_err());
    assert!(base(Path::new("../relative"), false).is_err());
    assert!(verify_pack(t.path(), &ARM64, &no()).is_err());
}
#[test]
fn lock_serializes_two_installers() {
    let t = tempfile::tempdir().unwrap();
    let one = lock_install(t.path()).unwrap();
    assert!(lock_install(t.path()).is_err());
    drop(one);
    assert!(lock_install(t.path()).is_ok());
}
#[test]
fn apk_member_is_bounded_and_checked_before_acceptance() {
    use flate2::{write::DeflateEncoder, Compression};
    let t = tempfile::tempdir().unwrap();
    let raw: Vec<u8> = {
        let mut b = vec![0; 256];
        b[..6].copy_from_slice(b"\x7fELF\x02\x01");
        b[16] = 3;
        b[18] = 183;
        b
    };
    let mut enc = DeflateEncoder::new(vec![], Compression::fast());
    enc.write_all(&raw).unwrap();
    let def = enc.finish().unwrap();
    let name = "lib/arm64-v8a/libconcord.so";
    let mut hdr = [0u8; 30];
    hdr[..4].copy_from_slice(b"PK\x03\x04");
    hdr[8] = 8;
    hdr[18..22].copy_from_slice(&(def.len() as u32).to_le_bytes());
    hdr[22..26].copy_from_slice(&(raw.len() as u32).to_le_bytes());
    hdr[26..28].copy_from_slice(&(name.len() as u16).to_le_bytes());
    let mut zip = hdr.to_vec();
    zip.extend_from_slice(name.as_bytes());
    zip.extend_from_slice(&def);
    let z = t.path().join("apk");
    fs::write(&z, &zip).unwrap();
    let m = Member {
        file: "libconcord.so",
        bytes: raw.len() as u64,
        sha: sha(&raw),
        image: ImageKind::ElfArm64,
        zip: Some((name, 0, def.len() as u64)),
    };
    extract_zip_member(
        &mut File::open(&z).unwrap(),
        &m,
        &t.path().join("ok"),
        &no(),
    )
    .unwrap();
    assert_eq!(fs::read(t.path().join("ok")).unwrap(), raw);
    let bad = Member {
        sha: sha(b"wrong"),
        ..m
    };
    assert!(extract_zip_member(
        &mut File::open(&z).unwrap(),
        &bad,
        &t.path().join("bad"),
        &no()
    )
    .is_err());
    zip[30] = b'x';
    fs::write(&z, zip).unwrap();
    assert!(extract_zip_member(
        &mut File::open(&z).unwrap(),
        &m,
        &t.path().join("wrong-name"),
        &no()
    )
    .is_err());
}
#[test]
#[ignore = "explicit local paths for original pinned releases; never uses user's cache"]
fn verified_official_packages_offline() {
    for (p, e) in [
        (&WIN, "LUNARIS_TEST_CONCORD_WIN"),
        (&ARM64, "LUNARIS_TEST_CONCORD_ARM64"),
        (&AMD64, "LUNARIS_TEST_CONCORD_X64"),
    ] {
        let file = std::env::var_os(e).expect(e);
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path();
        assert!(verify_pack(root, p, &no()).is_err());
        let (b, _held) = base(root, true).unwrap();
        let stage = Stage::make(&b, p).unwrap();
        fs::copy(file, stage.path.join("download.part")).unwrap();
        extract(&stage, &no()).unwrap();
        publish(root, &b, &stage, &no()).unwrap();
        let verified = verify_pack(root, p, &no()).unwrap();
        assert_eq!(verified.files.len(), p.members.len());
        let dir = b.join(p.directory);
        assert_eq!(fs::read_dir(dir).unwrap().count(), p.members.len());
    }
}
#[tokio::test]
async fn cancelled_install_does_not_make_contact_or_write_any_files() {
    let t = tempfile::tempdir().unwrap();
    let c = AtomicBool::new(true);
    assert_eq!(
        install(t.path(), false, &c, |_, _| panic!(
            "network progress after cancel"
        ))
        .await
        .unwrap_err(),
        CANCELLED
    );
    assert_eq!(fs::read_dir(t.path()).unwrap().count(), 0);
}
#[cfg(windows)]
#[tokio::test]
#[ignore = "explicit online smoke test on temporary developer cache"]
async fn windows_real_download_repeat_offline_verify() {
    use std::sync::atomic::AtomicU64;
    let t = tempfile::tempdir().unwrap();
    let cancel = no();
    let interrupted = install(t.path(), false, &cancel, |got, _| {
        if got >= 128 * 1024 {
            cancel.store(true, Ordering::Release);
        }
    })
    .await;
    assert_eq!(interrupted.unwrap_err(), CANCELLED);
    assert!(!installed(t.path(), false));
    let (b, _held) = base(t.path(), false).unwrap();
    assert_eq!(
        fs::read_dir(&b)
            .unwrap()
            .map(|e| e.unwrap().file_name())
            .collect::<Vec<_>>(),
        vec![std::ffi::OsString::from(".install.lock")]
    );

    let last = AtomicU64::new(0);
    install(t.path(), false, &no(), |got, all| {
        assert_eq!(all, WINDOWS_DOWNLOAD_BYTES);
        assert!(got >= last.swap(got, Ordering::Relaxed));
    })
    .await
    .unwrap();
    let lock = open_verified_windows(t.path()).unwrap();
    assert!(lock.path().is_file());
    drop(lock);
    let repeat = AtomicU64::new(0);
    install(t.path(), false, &no(), |got, all| {
        assert_eq!(got, all);
        repeat.fetch_add(1, Ordering::Relaxed);
    })
    .await
    .unwrap();
    assert_eq!(repeat.load(Ordering::Relaxed), 1);
}

#[test]
fn abandoned_partial_download_is_removed_without_touching_other_data() {
    let t = tempfile::tempdir().unwrap();
    let (b, _held) = base(t.path(), true).unwrap();
    let _lock = lock_install(&b).unwrap();
    let d = b.join(format!(".install-{}", uuid::Uuid::new_v4()));
    fs::create_dir(&d).unwrap();
    fs::write(d.join("download.part"), b"interrupted").unwrap();
    let other = b.join(".install-manual");
    fs::create_dir(&other).unwrap();
    fs::write(other.join("download.part"), b"keep").unwrap();
    let odd = b.join(format!(".install-{}", uuid::Uuid::new_v4()));
    fs::create_dir(&odd).unwrap();
    fs::write(odd.join("unknown"), b"keep").unwrap();
    clean_abandoned_stages(&b, &WIN);
    assert!(!d.exists());
    assert!(other.join("download.part").is_file());
    assert!(odd.join("unknown").is_file());
}
