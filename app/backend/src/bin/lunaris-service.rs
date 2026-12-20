#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
fn main() {
    if let Err(code) = lunaris_backend::windows::service::entry() {
        std::process::exit(code as i32);
    }
}

#[cfg(not(windows))]
fn main() {}
