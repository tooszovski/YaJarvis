mod fastcmd;

#[test]
fn questions_only() {
    use fastcmd::*;
    assert_eq!(
        clarification("Эй, Джарвис, поставь таймер!"),
        Some(ALICE_TIME_QUESTION)
    );
    assert_eq!(
        clarification("напомни через пять"),
        Some(ALICE_TIME_QUESTION)
    );
    assert_eq!(clarification("включи плейлист"), Some(PLAYLIST_QUESTION));
    assert_eq!(
        clarification("включи видео на ютубе"),
        Some(YOUTUBE_QUESTION)
    );
    for text in ["таймер на пять минут", "погода", "", "🕰"] {
        assert_eq!(clarification(text), None);
    }
}

#[no_mangle]
unsafe extern "C" fn clarify_utf16(
    input: *const u16,
    len: usize,
    output: *mut u16,
    capacity: usize,
) -> i32 {
    if len > 256 || input.is_null() || output.is_null() {
        return -1;
    }
    std::panic::catch_unwind(|| {
        let Ok(text) = String::from_utf16(std::slice::from_raw_parts(input, len)) else {
            return -1;
        };
        let Some(reply) = fastcmd::clarification(&text) else {
            return 0;
        };
        let units: Vec<_> = reply.encode_utf16().collect();
        if units.len() > capacity {
            return -1;
        }
        std::ptr::copy_nonoverlapping(units.as_ptr(), output, units.len());
        units.len() as i32
    })
    .unwrap_or(-1)
}
