use regex_lite::Regex;
use std::sync::LazyLock;

const LEAD: &str = r"^(?:(?:эй|слушай|так|ну)\s+)?(?:(?:джарвис|jarvis|алиса)\s+)?";

macro_rules! re {
    ($name:ident, $e:expr) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| Regex::new(&$e).unwrap());
    };
}

re!(LEAD_RE, LEAD);
re!(ALICE_VERBS, r"^(?:включи|выключи|поставь|заведи|запусти|отмени|убери|удали|останови|сделай|прибавь|убавь|продолжи|напомни|разбуди|засеки|сколько осталось|какие|что (?:сейчас )?играет|громче|потише|тише|пауза|дальше|следующ|таймер|будильник)");
re!(MUSIC_PLAY, r"^(?:включи|поставь|заведи|запусти|проиграй)(?:\s|$)");
re!(YOUTUBE, r"(?:^|\s)(?:ютуб(?:е|а)?|ютьюб(?:е|а)?|youtube|youtu be)(?:\s|$)");
re!(ALICE_SCHEDULE, r"^(?:(?:разбуди|напомни|засеки)(?:\s|$)|(?:(?:поставь|заведи|запусти|включи|установи|создай)\s+)?(?:будильник|таймер|напоминание)(?:\s|$))");
re!(DURATION_WORD, r"^(?:(?:секунд|минут|час|день|дня|дней|недел|месяц|полминут|полчас)[а-я]*|сутки|суток|мин|сек|ч)$");

pub const ALICE_TIME_QUESTION: &str = "Повтори команду целиком и укажи, когда или через сколько.";
pub const YOUTUBE_QUESTION: &str = "Что включить на YouTube? Назови трек или исполнителя.";
pub const PLAYLIST_QUESTION: &str = "Какой плейлист включить? Назови его название.";

pub fn clarification(text: &str) -> Option<&'static str> {
    let bare = strip_lead(&norm_text(text));
    if classify_schedule(&bare) == AliceSchedule::Pending {
        return Some(ALICE_TIME_QUESTION);
    }
    let bare = bare.strip_prefix("пожалуйста ").unwrap_or(&bare);
    let bare = bare.strip_suffix(" пожалуйста").unwrap_or(bare);
    if MUSIC_PLAY.is_match(bare) && YOUTUBE.is_match(bare)
        && bare.split_whitespace().skip(1).all(|word| matches!(word,
            "на" | "в" | "с" | "из" | "ютуб" | "ютубе" | "ютуба" | "ютьюб" | "ютьюбе" | "ютьюба" | "youtube" |
            "трек" | "песню" | "музыку" | "ролик" | "видео" | "клип" | "плейлист" | "альбом" | "подкаст"))
    {
        return Some(YOUTUBE_QUESTION);
    }
    if MUSIC_PLAY.is_match(bare) {
        let rest: Vec<&str> = bare
            .split_whitespace()
            .skip(1)
            .filter(|w| {
                !matches!(
                    *w,
                    "мой"
                        | "свой"
                        | "сохраненный"
                        | "личный"
                        | "на"
                        | "в"
                        | "с"
                        | "из"
                        | "ютуб"
                        | "ютубе"
                        | "ютуба"
                        | "youtube"
                )
            })
            .collect();
        if !rest.is_empty() && rest.iter().all(|w| matches!(*w, "плейлист" | "плейлисты")) {
            return Some(PLAYLIST_QUESTION);
        }
    }
    let mut words = bare.split_whitespace();
    let verb = words.next()?;
    if ALICE_VERBS.is_match(bare) && matches!(words.next_back(), Some("на" | "в" | "с" | "из" | "для" | "через" | "до")) {
        return Some("Договори, пожалуйста. Что нужно сделать?");
    }
    (verb == bare && MUSIC_PLAY.is_match(bare)).then_some("Что включить?")
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum AliceSchedule {
    None,
    Pending,
    Ready,
}

fn classify_schedule(bare: &str) -> AliceSchedule {
    if !ALICE_SCHEDULE.is_match(bare) {
        return AliceSchedule::None;
    }
    let bare = bare.strip_suffix(" пожалуйста").unwrap_or(bare);
    let last = bare.split_whitespace().next_back().unwrap_or_default();
    if matches!(last, "через" | "спустя" | "на" | "в" | "к" | "до" | "после" | "перед" | "около" | "и")
        || matches!(bare, "разбуди" | "разбуди меня" | "напомни" | "напомни мне" | "поставь таймер" | "поставь будильник" | "таймер" | "будильник")
    {
        return AliceSchedule::Pending;
    }
    let timer = bare.split_whitespace().take(2).any(|word| word == "таймер");
    if timer && bare.split_whitespace().any(|w| matches!(w, "паузу" | "паузе" | "паузы")) {
        return AliceSchedule::Ready;
    }
    let mut words = bare.split_whitespace();
    let relative = words.any(|word| matches!(word, "через" | "спустя") || (timer && word == "на"));
    if relative && !words.any(|word| DURATION_WORD.is_match(word)) {
        return AliceSchedule::Pending;
    }
    AliceSchedule::Ready
}

pub fn norm_text(s: &str) -> String {
    let s = s.to_lowercase().replace('ё', "е");
    let cleaned: String = s.chars().map(|c| if c.is_alphanumeric() || c.is_whitespace() { c } else { ' ' }).collect();
    cleaned.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub fn strip_lead(n: &str) -> String {
    LEAD_RE.replace(n, "").into_owned()
}
