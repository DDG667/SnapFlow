pub mod engine;
pub mod pixels;

use jni::objects::{JByteArray, JClass, JDoubleArray, JIntArray, JObject, ReleaseMode};
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::engine::{match_frames, FrameSignatureRef, MatchOutcome};

#[cfg(target_os = "android")]
mod android_bitmap {
    use core::ffi::c_void;
    use jni::sys::{jobject, JNIEnv};

    pub const ANDROID_BITMAP_RESULT_SUCCESS: i32 = 0;
    pub const ANDROID_BITMAP_FORMAT_RGBA_8888: i32 = 1;

    #[repr(C)]
    #[derive(Default)]
    pub struct AndroidBitmapInfo {
        pub width: u32,
        pub height: u32,
        pub stride: u32,
        pub format: i32,
        pub flags: u32,
    }

    extern "C" {
        pub fn AndroidBitmap_getInfo(
            env: *mut JNIEnv,
            jbitmap: jobject,
            info: *mut AndroidBitmapInfo,
        ) -> i32;
        pub fn AndroidBitmap_lockPixels(
            env: *mut JNIEnv,
            jbitmap: jobject,
            addr_ptr: *mut *mut c_void,
        ) -> i32;
        pub fn AndroidBitmap_unlockPixels(env: *mut JNIEnv, jbitmap: jobject) -> i32;
    }

    pub struct BitmapLockGuard {
        env: *mut JNIEnv,
        bitmap: jobject,
    }

    impl BitmapLockGuard {
        pub unsafe fn lock(
            env: *mut JNIEnv,
            bitmap: jobject,
        ) -> Option<(Self, AndroidBitmapInfo, *mut u8)> {
            let mut info = AndroidBitmapInfo::default();
            if AndroidBitmap_getInfo(env, bitmap, &mut info) != ANDROID_BITMAP_RESULT_SUCCESS {
                return None;
            }
            if info.format != ANDROID_BITMAP_FORMAT_RGBA_8888
                || info.width == 0
                || info.height == 0
            {
                return None;
            }
            let mut ptr: *mut c_void = core::ptr::null_mut();
            if AndroidBitmap_lockPixels(env, bitmap, &mut ptr) != ANDROID_BITMAP_RESULT_SUCCESS
                || ptr.is_null()
            {
                return None;
            }
            Some((
                Self { env, bitmap },
                info,
                ptr as *mut u8,
            ))
        }
    }

    impl Drop for BitmapLockGuard {
        fn drop(&mut self) {
            unsafe {
                let _ = AndroidBitmap_unlockPixels(self.env, self.bitmap);
            }
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_cplusdroid_screenshot_NativeStitchBridge_nativeMatch<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    prev_height: jint,
    cols: jint,
    prev_rgb: JByteArray<'local>,
    prev_energy: JIntArray<'local>,
    curr_height: jint,
    curr_rgb: JByteArray<'local>,
    curr_energy: JIntArray<'local>,
    safe_top: jint,
    safe_bottom: jint,
    out_ints: JIntArray<'local>,
    out_doubles: JDoubleArray<'local>,
) -> jboolean {
    if prev_height < 0 || curr_height < 0 || cols <= 0 {
        return JNI_FALSE;
    }
    let prev_h = prev_height as usize;
    let curr_h = curr_height as usize;
    let cols_u = cols as usize;

    let (prev_rgb_el, prev_en_el, curr_rgb_el, curr_en_el) = unsafe {
        let Ok(a) = env.get_array_elements(&prev_rgb, ReleaseMode::NoCopyBack) else {
            return JNI_FALSE;
        };
        let Ok(b) = env.get_array_elements(&prev_energy, ReleaseMode::NoCopyBack) else {
            return JNI_FALSE;
        };
        let Ok(c) = env.get_array_elements(&curr_rgb, ReleaseMode::NoCopyBack) else {
            return JNI_FALSE;
        };
        let Ok(d) = env.get_array_elements(&curr_energy, ReleaseMode::NoCopyBack) else {
            return JNI_FALSE;
        };
        (a, b, c, d)
    };

    let prev_rgb_bytes =
        unsafe { core::slice::from_raw_parts(prev_rgb_el.as_ptr() as *const u8, prev_rgb_el.len()) };
    let curr_rgb_bytes =
        unsafe { core::slice::from_raw_parts(curr_rgb_el.as_ptr() as *const u8, curr_rgb_el.len()) };
    let prev_en_slice =
        unsafe { core::slice::from_raw_parts(prev_en_el.as_ptr() as *const i32, prev_en_el.len()) };
    let curr_en_slice =
        unsafe { core::slice::from_raw_parts(curr_en_el.as_ptr() as *const i32, curr_en_el.len()) };

    let prev_ref = FrameSignatureRef {
        height: prev_h,
        cols: cols_u,
        rgb: prev_rgb_bytes,
        row_energy: prev_en_slice,
    };
    let curr_ref = FrameSignatureRef {
        height: curr_h,
        cols: cols_u,
        rgb: curr_rgb_bytes,
        row_energy: curr_en_slice,
    };
    if !prev_ref.is_valid() || !curr_ref.is_valid() {
        return JNI_FALSE;
    }

    let outcome = match_frames(
        &prev_ref,
        &curr_ref,
        safe_top.max(0) as usize,
        safe_bottom.max(0) as usize,
    );

    let (ints, doubles) = match outcome {
        MatchOutcome::NoMatchMoved => ([0, 0, 0, 0, 0], [0.0, 0.0]),
        MatchOutcome::Matched {
            delta_y,
            cut_y,
            active_top,
            active_bottom,
            score,
            inlier_ratio,
        } => (
            [
                1,
                delta_y as jint,
                cut_y as jint,
                active_top as jint,
                active_bottom as jint,
            ],
            [score, inlier_ratio],
        ),
        MatchOutcome::Static => ([2, 0, 0, 0, 0], [0.0, 0.0]),
        MatchOutcome::ScrolledUp => ([3, 0, 0, 0, 0], [0.0, 0.0]),
    };

    if env.set_int_array_region(&out_ints, 0, &ints).is_err()
        || env.set_double_array_region(&out_doubles, 0, &doubles).is_err()
    {
        return JNI_FALSE;
    }
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_dev_cplusdroid_screenshot_NativeStitchBridge_nativeExtractSignature<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    bitmap: JObject<'local>,
    cols: jint,
    out_rgb: JByteArray<'local>,
    out_energy: JIntArray<'local>,
) -> jboolean {
    if cols <= 0 || bitmap.is_null() {
        return JNI_FALSE;
    }

    #[cfg(target_os = "android")]
    {
        let cols_u = cols as usize;
        let raw_env = env.get_raw();
        let raw_bmp = bitmap.as_raw();
        let Some((_guard, info, ptr)) = (unsafe { android_bitmap::BitmapLockGuard::lock(raw_env, raw_bmp) })
        else {
            return JNI_FALSE;
        };

        let width = info.width as usize;
        let height = info.height as usize;
        let stride = info.stride as usize;
        let Some(min_row) = width.checked_mul(4) else {
            return JNI_FALSE;
        };
        if stride < min_row {
            return JNI_FALSE;
        }
        let Some(pixel_bytes) = (height - 1).checked_mul(stride).and_then(|v| v.checked_add(min_row))
        else {
            return JNI_FALSE;
        };
        let Some(rgb_len) = height.checked_mul(cols_u).and_then(|v| v.checked_mul(3)) else {
            return JNI_FALSE;
        };

        let pixels = unsafe { core::slice::from_raw_parts(ptr as *const u8, pixel_bytes) };
        let mut rgb_buf = vec![0u8; rgb_len];
        let mut energy_buf = vec![0i32; height];

        if !crate::engine::extract_signature_from_rgba(
            pixels,
            width,
            height,
            stride,
            cols_u,
            &mut rgb_buf,
            &mut energy_buf,
        ) {
            return JNI_FALSE;
        }

        let rgb_i8 = unsafe { core::slice::from_raw_parts(rgb_buf.as_ptr() as *const i8, rgb_buf.len()) };
        if env.set_byte_array_region(&out_rgb, 0, rgb_i8).is_err()
            || env.set_int_array_region(&out_energy, 0, &energy_buf).is_err()
        {
            return JNI_FALSE;
        }
        JNI_TRUE
    }

    #[cfg(not(target_os = "android"))]
    {
        let _ = (&env, &bitmap, &out_rgb, &out_energy);
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_cplusdroid_screenshot_NativeStitchBridge_nativeCopyRgbaChunk<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    bitmap: JObject<'local>,
    src: JByteArray<'local>,
    src_offset: jint,
    length: jint,
    dst_pixel_byte_offset: jint,
) -> jboolean {
    if bitmap.is_null() || src_offset < 0 || length < 0 || dst_pixel_byte_offset < 0 {
        return JNI_FALSE;
    }

    #[cfg(target_os = "android")]
    {
        let raw_env = env.get_raw();
        let raw_bmp = bitmap.as_raw();
        let Some((_guard, info, ptr)) =
            (unsafe { android_bitmap::BitmapLockGuard::lock(raw_env, raw_bmp) })
        else {
            return JNI_FALSE;
        };

        let width = info.width as usize;
        let height = info.height as usize;
        let stride = info.stride as usize;
        let Some(min_row) = width.checked_mul(4) else {
            return JNI_FALSE;
        };
        if stride < min_row {
            return JNI_FALSE;
        }
        let Some(dst_len) = (height - 1).checked_mul(stride).and_then(|v| v.checked_add(min_row))
        else {
            return JNI_FALSE;
        };

        let src_el = unsafe {
            let Ok(el) = env.get_array_elements(&src, ReleaseMode::NoCopyBack) else {
                return JNI_FALSE;
            };
            el
        };
        let src_all =
            unsafe { core::slice::from_raw_parts(src_el.as_ptr() as *const u8, src_el.len()) };
        let start = src_offset as usize;
        let len = length as usize;
        let Some(end) = start.checked_add(len) else {
            return JNI_FALSE;
        };
        if end > src_all.len() {
            return JNI_FALSE;
        }

        let dst = unsafe { core::slice::from_raw_parts_mut(ptr, dst_len) };
        if crate::pixels::copy_rgba_chunk_to_strided(
            &src_all[start..end],
            dst,
            width,
            height,
            stride,
            dst_pixel_byte_offset as usize,
        ) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    #[cfg(not(target_os = "android"))]
    {
        let _ = (&mut env, &bitmap, &src, src_offset, length, dst_pixel_byte_offset);
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_cplusdroid_screenshot_NativeStitchBridge_nativeExtractLuminance<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    bitmap: JObject<'local>,
    out_luma: JByteArray<'local>,
) -> jboolean {
    if bitmap.is_null() {
        return JNI_FALSE;
    }

    #[cfg(target_os = "android")]
    {
        let raw_env = env.get_raw();
        let raw_bmp = bitmap.as_raw();
        let Some((_guard, info, ptr)) =
            (unsafe { android_bitmap::BitmapLockGuard::lock(raw_env, raw_bmp) })
        else {
            return JNI_FALSE;
        };

        let width = info.width as usize;
        let height = info.height as usize;
        let stride = info.stride as usize;
        let Some(min_row) = width.checked_mul(4) else {
            return JNI_FALSE;
        };
        if stride < min_row {
            return JNI_FALSE;
        }
        let Some(pixel_bytes) =
            (height - 1).checked_mul(stride).and_then(|v| v.checked_add(min_row))
        else {
            return JNI_FALSE;
        };
        let Some(luma_len) = width.checked_mul(height) else {
            return JNI_FALSE;
        };

        let pixels = unsafe { core::slice::from_raw_parts(ptr as *const u8, pixel_bytes) };
        let mut luma = vec![0u8; luma_len];
        if !crate::pixels::extract_luma_from_rgba(pixels, width, height, stride, &mut luma) {
            return JNI_FALSE;
        }
        let luma_i8 =
            unsafe { core::slice::from_raw_parts(luma.as_ptr() as *const i8, luma.len()) };
        if env.set_byte_array_region(&out_luma, 0, luma_i8).is_err() {
            return JNI_FALSE;
        }
        JNI_TRUE
    }

    #[cfg(not(target_os = "android"))]
    {
        let _ = (&env, &bitmap, &out_luma);
        JNI_FALSE
    }
}
