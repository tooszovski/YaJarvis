package local.yajarvis.connected.session

import local.yajarvis.connected.state.MutationFailure
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.connected.state.MutationRefusal
import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.AiText

/**
 * Russian texts of the connected session (YJ-184). They never contain a secret, a request or a provider error text,
 * they never claim that a key or a device was checked, and they never claim physical erasure of a key.
 */
object SessionText {
    const val ENTER_BUTTON = "Ввести"
    const val REMOVE_BUTTON = "Удалить"
    const val SAVE_BUTTON = "Сохранить"
    const val CANCEL_BUTTON = "Отмена"
    const val NOTICE_ACCEPT_BUTTON = "Понятно, ввести"
    const val REPLACE_CONFIRM_BUTTON = "Заменить"
    const val REMOVE_CONFIRM_BUTTON = "Удалить ключ"
    const val RETRY_CLEANUP_BUTTON = "Повторить удаление старых ключей шифрования"
    const val STOP_BUTTON = "Остановить"
    const val PREVIEW_BUTTON = "Показать запрос"
    const val DISMISS_BUTTON = "Понятно"

    const val NO_REVEAL = "Ключ не показывается. Видно только число символов."
    const val NO_REQUEST_AFTER_SAVE = "После сохранения запрос не отправляется."

    /** The owner pilot of YJ-184: an owner-provisioned debug OAuth token (provider-evidence.md, Alice onboarding). */
    const val YANDEX_PILOT_NOTICE =
        "Пилот: тестовый OAuth-токен владельца. Это не вход в Алису и не доступ, унаследованный от колонки. " +
            "Токен вы получаете сами в Яндекс ID для своего аккаунта, с правами iot:view и iot:control. " +
            "По правилам Яндекса право iot:control разрешает управлять и устройствами, и группами умного дома; " +
            "ЯДжарвис сам ограничивается не больше чем тремя выбранными вами активными сценариями и не делает " +
            "других запросов к устройствам и группам. Токен хранится только на этом устройстве и уходит только на " +
            "api.iot.yandex.net после вашего отдельного подтверждения. При замене или удалении токена все привязки " +
            "сценариев очищаются. В приложении нет общего секрета и нет автоматического обновления токена: " +
            "истёкший токен Яндекс отклонит, и его нужно ввести заново."

    fun aiKeyNotice(provider: AiProvider): String =
        "Ключ API владельца для ${provider.label}. Ключ хранится только на этом устройстве и уходит только на " +
            "${provider.host.authority} вместе с текстом, который вы отдельно подтвердили. Оплата идёт по вашему ключу."

    fun entryNotice(slot: CredentialSlot): String =
        provider(slot)?.let { aiKeyNotice(it) } ?: YANDEX_PILOT_NOTICE

    /** The effect of a replacement, shown in the second confirmation (YJ-111 section 5). */
    fun replacementEffect(slot: CredentialSlot): String = when (val ai = provider(slot)) {
        null -> "Замена токена очистит все привязки сценариев. Старый токен будет отозван логически."
        else -> "Замена ключа ${ai.label} отменит подтверждённый, но ещё не отправленный текст. " +
            "Старый ключ будет отозван логически."
    }

    fun removalEffect(slot: CredentialSlot): String = when (val ai = provider(slot)) {
        null -> "Удаление токена очистит все привязки сценариев. "
        else -> "После удаления отправка в ${ai.label} недоступна до нового ключа. "
    } + "Старое значение будет отозвано логически: приложение сразу перестанет его использовать. " +
        "Удаление старых ключей шифрования в хранилище ключей — отдельный шаг, его результат будет показан."

    fun providerLabel(slot: CredentialSlot): String = provider(slot)?.label ?: "Яндекс, сценарии умного дома"

    fun host(slot: CredentialSlot): String = provider(slot)?.host?.authority ?: RemoteHost.YANDEX_IOT.authority

    fun status(status: CredentialStatus, floorUnknown: Boolean): String = when {
        floorUnknown -> "Хранилище не подтвердило состояние. Слот заблокирован до перезапуска приложения"
        status == CredentialStatus.MISSING -> "Не настроено"
        status == CredentialStatus.CONFIGURED_UNVERIFIED -> "Сохранено на устройстве, не проверено"
        status == CredentialStatus.REJECTED -> "Провайдер отклонил. Нужна замена"
        else -> "Хранилище недоступно для этого слота. Можно ввести заново или удалить"
    }

    const val UNREADABLE =
        "Сохранённое значение не читается из хранилища. Запрос не отправлен. Введите ключ заново или удалите его."

    // Revocation and key cleanup (YJ-194): a logical revocation and the key store result are two separate facts.

    const val LOGICAL_REVOCATION =
        "Старое значение отозвано логически: приложение его больше не использует и не отправляет."

    fun cleanup(state: KeyCleanup): String = when (state) {
        KeyCleanup.CLEAN ->
            "Хранилище ключей сообщило, что старые ключи шифрования удалены. Физическое стирание с носителя не утверждается."
        KeyCleanup.PENDING ->
            "Удаление старых ключей шифрования не подтверждено. Старое значение всё равно не используется. " +
                "Повтор — только по вашей кнопке, автоматических повторов нет."
        KeyCleanup.NEEDS_ROTATION ->
            "Удаление старого ключа пока невозможно. Сохраните новое значение или удалите текущее, чтобы создать следующее поколение; затем повторите удаление старых ключей. Если счётчик исчерпан, восстановление недоступно в этом хранилище."
        KeyCleanup.RETRY_LIMIT ->
            "Попытки удаления старых ключей шифрования исчерпаны до перезапуска приложения. " +
                "Старое значение всё равно не используется."
    }

    // Scenarios.

    const val CATALOG_NOTICE =
        "Будет отправлен один GET-запрос на api.iot.yandex.net с вашим токеном. Ответ содержит каталог вашего умного " +
            "дома. ЯДжарвис оставит в памяти только ID, название и признак активности сценариев, пока открыт этот " +
            "экран. Ничего не запускается."
    const val CHECK_TEXT = "проверочный GET, затем не больше одного POST"
    const val CARD_VALIDITY = "Кнопка действует 30 секунд и срабатывает один раз."

    // AI.

    /** The consent block of [provider] (YJ-111 section 5). Render it from the provider of the consent prompt only. */
    fun aiConsent(provider: AiProvider): String =
        "Согласие для ${provider.label}: отправляется только точный текст, набранный на этом экране, на " +
            "${provider.host.authority}, с вашим ключом. ${AiText.consent(provider)} ${AiText.COST} " +
            "Ответ показывается только как текст: без ссылок, действий, озвучивания и истории. " +
            "Согласие выключено при каждом запуске приложения и после каждой смены провайдера."

    // Session-level notices.

    const val HIDDEN_RESULT = "Запрос, начатый до выхода с экрана, мог дойти до провайдера. Результат не показан."
    const val ALREADY_SENDING = "Запрос, начатый до этого изменения, мог уже уйти к провайдеру. Изменение его не отменяет."
    const val STAGE_REFUSED = "Хранилище не приняло ключ. Ничего не изменено, введённые символы стёрты."
    const val IDLE_ERASED = "Ввод стёрт после 120 секунд без нажатий."
    const val REMOTE_CLOSED =
        "Сетевые функции закрыты до перезапуска приложения: остановка запроса не подтвердилась за 2 секунды."
    const val NOT_STARTED = "Отменено до отправки. Ничего не отправлено."
    const val INTERNAL_FAILURE = "Внутренняя ошибка. Результат неизвестен; введённые символы стёрты."
    const val SCENARIO_FAILURE = "Внутренняя ошибка. Результат неизвестен; сценарий мог выполниться"
    const val AI_FAILURE = "Внутренняя ошибка; провайдер мог получить текст и начислить оплату"
    const val CATALOG_FAILURE = "Внутренняя ошибка. Каталог не загружен"
    const val WORKING = "Выполняется запрос…"

    /** What one write did, for the owner. */
    fun receipt(kind: WriteKind, receipt: MutationReceipt): String {
        val base = when (receipt) {
            is MutationReceipt.Applied -> applied(kind)
            is MutationReceipt.Unchanged -> "Без изменений"
            is MutationReceipt.Refused -> refusal(receipt.reason)
            is MutationReceipt.Failed -> failure(receipt.reason)
        }
        return if (receipt.alreadySending) "$base $ALREADY_SENDING" else base
    }

    private fun applied(kind: WriteKind): String = when (kind) {
        WriteKind.SAVE -> "Ключ сохранён на устройстве. Он не проверялся. $NO_REQUEST_AFTER_SAVE"
        WriteKind.REMOVE -> "Ключ удалён. $LOGICAL_REVOCATION"
        WriteKind.BIND -> "Сценарий привязан"
        WriteKind.UNBIND -> "Привязка снята"
        WriteKind.CLEAR -> "Все привязки сняты"
        WriteKind.SELECT_MODEL -> "Модель выбрана"
        WriteKind.CONSENT_ON -> "Согласие включено"
        WriteKind.CONSENT_OFF -> "Согласие выключено"
    }

    fun refusal(reason: MutationRefusal): String = when (reason) {
        MutationRefusal.NOT_OPEN, MutationRefusal.ALREADY_OPEN -> "Хранилище ещё не готово. Ничего не изменено"
        MutationRefusal.CLOSED -> "Хранилище закрыто до перезапуска приложения. Ничего не изменено"
        MutationRefusal.STORAGE_UNAVAILABLE -> "Хранилище недоступно. Ничего не изменено"
        MutationRefusal.BUSY -> "Хранилище занято. Ничего не изменено"
        MutationRefusal.GENERATION_EXHAUSTED -> "Счётчик изменений исчерпан. Ничего не изменено"
        MutationRefusal.STALE_GENERATION -> "Ключ уже изменился. Ничего не изменено"
        MutationRefusal.CREDENTIAL_UNUSABLE -> "Сначала сохраните токен Яндекса"
        MutationRefusal.MODEL_UNREVIEWED -> "Модель не проверена для этой сборки"
        MutationRefusal.BIND_REFUSED -> "Сценарий нельзя привязать: он не из этого каталога, выключен или уже привязан"
        MutationRefusal.STALE_CONSENT -> "Текст согласия изменился. Прочитайте его заново"
        MutationRefusal.FLOOR_UNKNOWN -> "Слот заблокирован до перезапуска приложения. Ничего не изменено"
        MutationRefusal.STAGE_UNKNOWN -> "Введённый ключ больше не ждёт сохранения. Введите его заново"
        MutationRefusal.FENCE_NOT_WRITTEN -> "Хранилище не записало изменение. Старое значение осталось как было"
    }

    /** C2 review L2: these results are "unknown" for the owner. */
    fun failure(reason: MutationFailure): String = when (reason) {
        MutationFailure.STORAGE_COMMIT_FAILED ->
            "Результат неизвестен: хранилище не подтвердило запись. Старое значение больше не используется; слот недоступен"
        MutationFailure.FENCE_UNCERTAIN ->
            "Результат неизвестен: хранилище не подтвердило изменение. Слот заблокирован до перезапуска приложения"
        MutationFailure.STORAGE_LOAD_FAILED -> "Хранилище не читается. Изменения запрещены до перезапуска приложения"
        MutationFailure.ANNOUNCE_FAILED, MutationFailure.INTERNAL_ERROR ->
            "Результат неизвестен: внутренняя ошибка. Изменения запрещены до перезапуска приложения"
    }

    fun refusal(reason: ActionRefusal): String = when (reason) {
        ActionRefusal.NOT_STARTED -> "Хранилище ещё не готово"
        ActionRefusal.STORAGE_UNAVAILABLE -> "Хранилище недоступно до перезапуска приложения"
        ActionRefusal.GATE_CLOSED -> "Недоступно в этой сборке"
        ActionRefusal.NOT_ON_SCREEN -> "Экран не активен"
        ActionRefusal.BUSY -> "Уже выполняется другой запрос"
        ActionRefusal.QUEUE_FULL -> "Слишком много действий подряд. Повторите позже вручную"
        ActionRefusal.REMOTE_CLOSED -> REMOTE_CLOSED
        ActionRefusal.AUDIO_ACTIVE -> "Сначала завершите голосовую команду или воспроизведение"
        ActionRefusal.STALE -> "Это действие уже неактуально"
        ActionRefusal.EXPIRED -> "Подтверждение истекло"
        ActionRefusal.INVALID_INPUT -> "Недопустимый ввод"
        ActionRefusal.SLOT_BLOCKED -> "Слот заблокирован до перезапуска приложения"
        ActionRefusal.DECLINED -> "Действие отклонено"
        ActionRefusal.WORKER_UNAVAILABLE -> "Внутренняя ошибка. Ничего не отправлено"
        ActionRefusal.SHUT_DOWN -> "Сеанс закрыт"
    }

    internal fun provider(slot: CredentialSlot): AiProvider? = AiProvider.entries.firstOrNull { it.credential == slot }
}

/** The kind of an owner write, for its receipt text. */
enum class WriteKind { SAVE, REMOVE, BIND, UNBIND, CLEAR, SELECT_MODEL, CONSENT_ON, CONSENT_OFF }
