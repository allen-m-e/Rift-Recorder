use std::ffi::c_void;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Preset {
    width: u16,
    height: u16,
    fps: u8,
    bitrate: u32,
}

fn preset(id: i32) -> Option<Preset> {
    let (width, height, fps, bitrate) = match id {
        0 => (1600, 720, 30, 4_000_000),
        1 => (1920, 864, 30, 6_000_000),
        2 => (2400, 1080, 30, 9_000_000),
        3 => (1200, 540, 30, 3_000_000),
        4 => (1600, 720, 60, 4_000_000),
        5 => (1200, 540, 60, 3_000_000),
        6 => (1920, 864, 60, 6_000_000),
        7 => (2400, 1080, 60, 9_000_000),
        _ => return None,
    };
    Some(Preset { width, height, fps, bitrate })
}

fn pack(p: Preset) -> i64 {
    debug_assert!(p.bitrate <= 0x00ff_ffff);
    (i64::from(p.width) << 48)
        | (i64::from(p.height) << 32)
        | (i64::from(p.fps) << 24)
        | i64::from(p.bitrate)
}

/// JNI entry point for a Kotlin static method. No JNI state is touched:
/// the method returns a primitive and does not dereference either argument.
#[no_mangle]
pub extern "system" fn Java_dev_logicaltea_recorder_NativePresets_packed(
    _env: *mut c_void,
    _class: *mut c_void,
    id: i32,
) -> i64 {
    preset(id).map_or(0, pack)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_match_the_android_settings_contract() {
        for (id, expected) in [
            (0, (1600, 720, 30, 4_000_000)),
            (1, (1920, 864, 30, 6_000_000)),
            (2, (2400, 1080, 30, 9_000_000)),
            (3, (1200, 540, 30, 3_000_000)),
            (4, (1600, 720, 60, 4_000_000)),
            (5, (1200, 540, 60, 3_000_000)),
            (6, (1920, 864, 60, 6_000_000)),
            (7, (2400, 1080, 60, 9_000_000)),
        ] {
            let p = preset(id).unwrap();
            assert_eq!((p.width, p.height, p.fps, p.bitrate), expected);
            assert_eq!(u32::from(p.width) * 9, u32::from(p.height) * 20);
        }
    }

    #[test]
    fn primitive_jni_layout_round_trips_all_fields() {
        for id in 0..=7 {
            let v = Java_dev_logicaltea_recorder_NativePresets_packed(
                std::ptr::null_mut(), std::ptr::null_mut(), id,
            );
            let p = preset(id).unwrap();
            assert_eq!((v >> 48) as u16, p.width);
            assert_eq!(((v >> 32) & 0xffff) as u16, p.height);
            assert_eq!(((v >> 24) & 0xff) as u8, p.fps);
            assert_eq!((v & 0x00ff_ffff) as u32, p.bitrate);
        }
    }

    #[test]
    fn smooth_rate_comparison_keeps_resolution_and_bitrate_constant() {
        let baseline = preset(0).unwrap();
        let fast = preset(4).unwrap();
        assert_eq!(fast, Preset { fps: 60, ..baseline });
    }

    #[test]
    fn invalid_ids_cannot_silently_pick_a_different_capture_quality() {
        for id in [i32::MIN, -1, 8, i32::MAX] {
            assert_eq!(Java_dev_logicaltea_recorder_NativePresets_packed(
                std::ptr::null_mut(), std::ptr::null_mut(), id,
            ), 0);
        }
    }
}
