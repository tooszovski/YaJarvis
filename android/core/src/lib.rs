mod fastcmd;

/// Input and output limit in UTF-16 units. `bridge.c` and `Clarifier.LIMIT` use the same value.
const LIMIT: usize = 256;

// Failure codes. `bridge.c` and `NativeClarifier` use the same values.
/// Length above `LIMIT` or a null pointer.
const ARGUMENT: i32 = -1;
/// Input is not valid UTF-16, for example an unpaired surrogate.
const UTF16: i32 = -2;
/// The reply is longer than the output capacity.
const CAPACITY: i32 = -3;
/// The core panicked. Android drops the panic text, so only this code remains.
const PANIC: i32 = -4;

/// Writes the clarification of `input` into `output` and returns its length in UTF-16 units.
/// Returns 0 when there is no clarification and a negative failure code on error.
/// Reads at most `len` units, writes at most `capacity` units and keeps no pointer.
#[no_mangle]
unsafe extern "C" fn clarify_utf16(
    input: *const u16,
    len: usize,
    output: *mut u16,
    capacity: usize,
) -> i32 {
    if len > LIMIT || input.is_null() || output.is_null() {
        return ARGUMENT;
    }
    std::panic::catch_unwind(|| {
        let Ok(text) = String::from_utf16(std::slice::from_raw_parts(input, len)) else {
            return UTF16;
        };
        let Some(reply) = fastcmd::clarification(&text) else {
            return 0;
        };
        let units: Vec<_> = reply.encode_utf16().collect();
        if units.len() > capacity.min(LIMIT) {
            return CAPACITY;
        }
        std::ptr::copy_nonoverlapping(units.as_ptr(), output, units.len());
        units.len() as i32
    })
    .unwrap_or(PANIC)
}

#[cfg(test)]
mod tests {
    use super::*;
    use fastcmd::*;

    #[test]
    fn questions_only() {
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
        // An Alice verb with a dangling preposition asks for the rest of the command.
        assert_eq!(
            clarification("выключи свет на"),
            Some("Договори, пожалуйста. Что нужно сделать?")
        );
        for text in ["таймер на пять минут", "выключи свет на кухне", "погода", "", "🕰"] {
            assert_eq!(clarification(text), None);
        }
    }

    fn units(text: &str) -> Vec<u16> {
        text.encode_utf16().collect()
    }

    /// Calls the C ABI with a buffer of `capacity` units and returns the code and the written units.
    fn call(input: &[u16], capacity: usize) -> (i32, Vec<u16>) {
        let mut output = vec![0u16; capacity.max(1)];
        let code = unsafe { clarify_utf16(input.as_ptr(), input.len(), output.as_mut_ptr(), capacity) };
        output.truncate(code.max(0) as usize);
        (code, output)
    }

    #[test]
    fn abi_results() {
        let question = units(ALICE_TIME_QUESTION);
        let timer = units("поставь таймер");
        assert_eq!(call(&timer, LIMIT), (question.len() as i32, question.clone()));
        assert_eq!(call(&timer, question.len()), (question.len() as i32, question.clone()));
        assert_eq!(call(&timer, question.len() - 1).0, CAPACITY);
        // No clarification writes nothing, so a zero capacity is valid.
        assert_eq!(call(&units("погода"), 0), (0, vec![]));
        assert_eq!(call(&[], LIMIT), (0, vec![]));
    }

    #[test]
    fn abi_rejects_malformed_input() {
        assert_eq!(call(&[0xD800], LIMIT).0, UTF16);
        assert_eq!(call(&[0xDC00], LIMIT).0, UTF16);
        assert_eq!(call(&[0xDC00, 0xD800], LIMIT).0, UTF16);
        let mut edge = units("таймер");
        edge.resize(LIMIT, u16::from(b' '));
        assert_eq!(call(&edge, LIMIT).0, units(ALICE_TIME_QUESTION).len() as i32);
        edge.push(u16::from(b' '));
        assert_eq!(call(&edge, LIMIT).0, ARGUMENT);
        let mut output = [0u16; 1];
        unsafe {
            assert_eq!(clarify_utf16(std::ptr::null(), 0, output.as_mut_ptr(), 1), ARGUMENT);
            assert_eq!(clarify_utf16(edge.as_ptr(), 1, std::ptr::null_mut(), 1), ARGUMENT);
        }
    }
}
