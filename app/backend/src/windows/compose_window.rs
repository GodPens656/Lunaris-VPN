use super::{application_data_dir, instance_name, wide, NativeHandle};
use jni::{
    objects::JObject,
    sys::{jboolean, jint, jlong, JNI_FALSE, JNI_TRUE},
    JNIEnv,
};
use std::{mem::size_of, ptr, sync::OnceLock};
use windows_sys::Win32::{
    Foundation::{GetLastError, ERROR_ALREADY_EXISTS, HANDLE, HWND, LPARAM, WAIT_OBJECT_0},
    Graphics::Dwm::*,
    System::Threading::{CreateEventW, SetEvent, WaitForSingleObject},
    UI::{
        Accessibility::{HCF_HIGHCONTRASTON, HIGHCONTRASTW},
        WindowsAndMessaging::{
            AllowSetForegroundWindow, EnumWindows, FlashWindow, GetAncestor, GetPropW,
            GetWindowThreadProcessId, RemovePropW, SetForegroundWindow, SetPropW,
            SystemParametersInfoW, GA_ROOT, SPI_GETHIGHCONTRAST,
        },
    },
};

static ACTIVATION: OnceLock<NativeHandle> = OnceLock::new();

fn activation_name() -> &'static [u16] {
    static NAME: OnceLock<Vec<u16>> = OnceLock::new();
    NAME.get_or_init(|| {
        wide(format!(
            "{}-ComposeActivate",
            instance_name(&application_data_dir())
        ))
    })
}

unsafe extern "system" fn allow_activation(window: HWND, name: LPARAM) -> i32 {
    if unsafe { GetPropW(window, name as *const u16) }.is_null() {
        return 1;
    }
    let mut process_id = 0;
    unsafe {
        GetWindowThreadProcessId(window, &mut process_id);
        AllowSetForegroundWindow(process_id);
    }
    0
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_WindowsWindow_claimInstance(
    _env: JNIEnv,
    _object: JObject,
) -> jint {
    let name = activation_name().as_ptr();
    let (handle, exists) = unsafe {
        let handle = CreateEventW(ptr::null(), 0, 0, name);
        (handle, GetLastError() == ERROR_ALREADY_EXISTS)
    };
    if handle.is_null() {
        // The backend lock still protects the data if the activation event is unavailable.
        return -1;
    }
    let event = NativeHandle(handle as usize);
    if exists {
        unsafe {
            EnumWindows(Some(allow_activation), name as LPARAM);
            SetEvent(handle);
        }
        return 0;
    }
    let _ = ACTIVATION.set(event);
    1
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_WindowsWindow_waitForActivation(
    _env: JNIEnv,
    _object: JObject,
) -> jboolean {
    let Some(event) = ACTIVATION.get() else {
        return JNI_FALSE;
    };
    if unsafe { WaitForSingleObject(event.0 as HANDLE, 500) } == WAIT_OBJECT_0 {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

fn frame(handle: jlong) -> HWND {
    // Skiko can supply the rendering child HWND. DWM expects the top-level frame.
    unsafe { GetAncestor(handle as HWND, GA_ROOT) }
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_WindowsWindow_bind(
    _env: JNIEnv,
    _object: JObject,
    handle: jlong,
) -> jlong {
    let window = frame(handle);
    if let Some(event) = ACTIVATION.get().filter(|_| !window.is_null()) {
        unsafe { SetPropW(window, activation_name().as_ptr(), event.0 as HANDLE) };
    }
    window as jlong
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_WindowsWindow_unbind(
    _env: JNIEnv,
    _object: JObject,
    window: jlong,
) {
    unsafe { RemovePropW(window as HWND, activation_name().as_ptr()) };
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_WindowsWindow_foreground(
    _env: JNIEnv,
    _object: JObject,
    frame: jlong,
) {
    let window = frame as HWND;
    if !window.is_null() && unsafe { SetForegroundWindow(window) } == 0 {
        unsafe { FlashWindow(window, 1) };
    }
}

fn set_attribute(window: HWND, attribute: i32, value: u32) -> i32 {
    unsafe {
        DwmSetWindowAttribute(
            window,
            attribute as u32,
            (&value as *const u32).cast(),
            size_of::<u32>() as u32,
        )
    }
}

fn colorref(argb: jint) -> u32 {
    let rgb = argb as u32;
    ((rgb & 0xFF) << 16) | (rgb & 0xFF00) | ((rgb >> 16) & 0xFF)
}

#[no_mangle]
pub extern "system" fn Java_dev_sever_client_WindowsWindow_style(
    _env: JNIEnv,
    _object: JObject,
    frame: jlong,
    dark: jboolean,
    background: jint,
    foreground: jint,
) {
    let window = frame as HWND;
    if window.is_null() {
        return;
    }
    let mut contrast = HIGHCONTRASTW {
        cbSize: size_of::<HIGHCONTRASTW>() as u32,
        dwFlags: 0,
        lpszDefaultScheme: ptr::null_mut(),
    };
    unsafe {
        SystemParametersInfoW(
            SPI_GETHIGHCONTRAST,
            contrast.cbSize,
            (&mut contrast as *mut HIGHCONTRASTW).cast(),
            0,
        );
    }
    let custom_colors = contrast.dwFlags & HCF_HIGHCONTRASTON == 0;
    let dark_frame = u32::from(custom_colors && dark != JNI_FALSE);
    if set_attribute(window, DWMWA_USE_IMMERSIVE_DARK_MODE, dark_frame) < 0 {
        // Earlier Windows 10 builds used attribute 19 for the dark frame.
        set_attribute(window, 19, dark_frame);
    }
    let caption = if custom_colors {
        colorref(background)
    } else {
        DWMWA_COLOR_DEFAULT
    };
    let text = if custom_colors {
        colorref(foreground)
    } else {
        DWMWA_COLOR_DEFAULT
    };
    set_attribute(window, DWMWA_CAPTION_COLOR, caption);
    set_attribute(window, DWMWA_TEXT_COLOR, text);
    set_attribute(window, DWMWA_WINDOW_CORNER_PREFERENCE, DWMWCP_ROUND as u32);
}
