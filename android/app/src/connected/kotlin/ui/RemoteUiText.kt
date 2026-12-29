package local.yajarvis.kotlin.app.remoteui

import local.yajarvis.remote.CredentialNamespace
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.PlainText
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.AiText
import local.yajarvis.remote.scenario.BindRefusal
import local.yajarvis.remote.scenario.ScenarioText

/*
 * YJ-198 / C8a: the Russian texts of the connected screens. Result texts of the coordinators stay in AiText and
 * ScenarioText of `:remote-contract`; this file adds the texts of the entry, the consent, the gates and the notices.
 * No text claims that a device changed, that a key is valid or that a provider answered.
 */
internal object RemoteUiText {
    const val TITLE = "ЯДжарвис · Сеть"
    const val CREDENTIALS_TITLE = "Ключи и токены"
    const val ENTRY_TITLE = "Ввод ключа"
    const val SCENARIOS_TITLE = "Сценарии умного дома Яндекса"
    const val BACK = "Назад"
    const val CANCEL = "Отмена"
    const val UNDERSTOOD = "Понятно"

    fun pageTitle(page: RemotePage): String = when (page) {
        RemotePage.OVERVIEW -> TITLE
        RemotePage.CREDENTIALS -> CREDENTIALS_TITLE
        RemotePage.CREDENTIAL_ENTRY -> ENTRY_TITLE
        RemotePage.SCENARIOS -> SCENARIOS_TITLE
        RemotePage.EXTERNAL_AI -> AiText.TITLE
    }

    const val OVERVIEW_NOTE = "Каждый сетевой запрос начинается только с вашего нажатия на этих экранах и отдельного " +
        "подтверждения. Голос, распознанный текст, команды Джарвиса и веб-панель сюда не ведут."
    const val GATES_TITLE = "Состояние сборки"
    const val GATES_NOTE = "Сетевые функции включает только отдельная проверенная сборка. Этот экран их не включает."

    fun gates(gates: RuntimeGateView): List<String> = listOf(
        "Защищённое соединение: " + if (gates.transport) "включено" else "выключено",
        "Хранилище ключей: " + if (gates.vault) "включено" else "выключено",
        "Сценарии Яндекса: " + if (gates.yandex) "включены" else "выключены",
        "Внешний AI: " + if (gates.ai) "включён" else "выключен"
    )

    const val BLOCKED = "Завершение сетевой операции не подтверждено. Сетевые функции закрыты до перезапуска " +
        "приложения; локальные функции работают."

    fun work(work: RemoteWork): String = when (work) {
        RemoteWork.CREDENTIAL_WRITE -> "Записываем изменение ключа на устройстве…"
        RemoteWork.CATALOG_LOAD -> "Загружаем каталог сценариев…"
        RemoteWork.SCENARIO_LAUNCH -> "Отправляем запуск сценария…"
        RemoteWork.AI_SEND -> "Ждём ответ провайдера…"
        RemoteWork.CLEANUP -> "Завершаем сетевую операцию…"
    }

    /** Display text only: the fixed host of the contract, never a link. */
    fun host(host: RemoteHost): String = "${host.scheme}://${host.authority}"

    fun providerOf(slot: CredentialSlot): AiProvider? = AiProvider.entries.firstOrNull { it.credential == slot }

    fun hostOf(slot: CredentialSlot): String = host(providerOf(slot)?.host ?: RemoteHost.YANDEX_IOT)

    fun slotTitle(slot: CredentialSlot): String = providerOf(slot)?.let { "Ключ ${it.label}" } ?: "Токен Яндекса · сценарии"

    fun credentialStatus(status: CredentialStatus): String = when (status) {
        CredentialStatus.MISSING -> "не введён"
        CredentialStatus.CONFIGURED_UNVERIFIED -> "сохранён на устройстве, не проверен"
        CredentialStatus.REJECTED -> "отклонён провайдером, нужна замена"
        CredentialStatus.STORAGE_UNAVAILABLE -> "хранилище недоступно"
    }

    fun lock(lock: CredentialLock): String = when (lock) {
        CredentialLock.GATES_CLOSED ->
            "Ввод и удаление закрыты в этой сборке: защищённое соединение и хранилище ключей выключены"
        CredentialLock.REMOTE_CLOSED -> "Сетевые функции закрыты до перезапуска приложения"
        CredentialLock.STORAGE_UNAVAILABLE -> "Хранилище ключей не прочитано. Изменения закрыты до перезапуска приложения"
        CredentialLock.FLOOR_UNKNOWN -> "Состояние этого слота не подтверждено. Ввод и удаление закрыты"
    }

    const val CREDENTIALS_NOTE = "Ключи вводятся только встроенной клавиатурой этого экрана. Системная клавиатура, " +
        "буфер обмена и показ символов не используются. После сохранения запрос не отправляется."

    val ENTRY_RULES = "Допустимы латинские буквы a–z и A–Z, цифры 0–9 и символы «-», «_», «.». " +
        "От ${CredentialKeys.MIN_CHARS} до ${CredentialKeys.MAX_CHARS} символов. Символы не показываются, виден только их " +
        "счёт. Набранное стирается при отмене, кнопке «Назад», сворачивании, потере фокуса и через 2 минуты без нажатий."

    const val ENTRY_REPLACING = "В слоте уже есть значение. «Сохранить» попросит отдельно подтвердить замену."

    /*
     * YJ-207: the privacy warning before each credential entry. The key labels stay readable for TalkBack, so a screen
     * reader can speak each typed character; the count-only projection does not prevent that. Shown as static text
     * above the keyboard, not as a live region.
     */
    const val PRIVATE_ENTRY_TITLE = "Вводите ключ без посторонних"
    const val PRIVATE_ENTRY = "Клавиши этой клавиатуры подписаны, чтобы ей можно было пользоваться с TalkBack. " +
        "Поэтому TalkBack и другие службы специальных возможностей могут произносить вслух каждую нажатую клавишу, " +
        "то есть символы ключа. Счёт символов на экране от этого не защищает. " +
        "Вводите ключ, когда рядом никого нет и экран никто не видит. " +
        "Если озвучивание включено, слушайте его только в наушниках: " +
        "не выводите звук на динамик колонки или внешнюю колонку."

    /*
     * YJ-207: the scope of the Yandex token, shown before the token entry and before the catalog confirm. The three
     * slots restrict this application only; they do not narrow the rights of the token at Yandex.
     */
    const val YANDEX_SCOPE_TITLE = "Права токена Яндекса"
    const val YANDEX_SCOPE = "Для пилота вы сами получаете отладочный OAuth-токен Яндекса " +
        "с правами iot:view и iot:control. " +
        "Эти права шире трёх сценариев: токен даёт чтение и управление устройствами, группами и сценариями " +
        "вашего умного дома. " +
        "Три слота ограничивают только ЯДжарвис и не сужают права самого токена в Яндексе. " +
        "ЯДжарвис не берёт вход Алисы или колонки и не использует секрет другого приложения Яндекса: " +
        "работает только токен, который вы ввели здесь. " +
        "Удаление токена в ЯДжарвисе не отзывает его в Яндексе."

    fun count(count: Int): String = "Набрано символов: $count из ${CredentialKeys.MAX_CHARS}"

    fun replaceConsequence(slot: CredentialSlot): String =
        if (slot.namespace == CredentialNamespace.SCENARIOS) {
            "Замена токена Яндекса снимет все привязки сценариев. Каталог нужно будет загрузить заново. " +
                "Старый токен больше не используется. После сохранения запрос не отправляется."
        } else {
            val label = providerOf(slot)?.label ?: ""
            "Замена ключа $label отменит показанный, но не отправленный запрос; его нужно будет показать заново. " +
                "Старый ключ больше не используется. После сохранения запрос не отправляется."
        }

    fun removeConsequence(slot: CredentialSlot): String =
        if (slot.namespace == CredentialNamespace.SCENARIOS) {
            "Токен Яндекса будет удалён с устройства. Все привязки сценариев снимутся, запуск будет недоступен до " +
                "нового токена."
        } else {
            val label = providerOf(slot)?.label ?: ""
            "Ключ $label будет удалён с устройства. Отправка в $label будет недоступна до нового ключа."
        }

    fun credentialResult(result: CredentialResult): String = when (result) {
        CredentialResult.SAVED -> "Сохранено на устройстве. Запрос не отправлялся, значение не проверено."
        CredentialResult.REMOVED -> "Удалено с устройства."
        CredentialResult.CANCELLED -> "Ввод отменён, набранные символы стёрты."
        CredentialResult.ERASED_IDLE -> "Набранные символы стёрты: 2 минуты без нажатий."
        CredentialResult.ERASED_INTERRUPTED -> "Набранные символы стёрты: ввод был прерван."
        CredentialResult.REFUSED_STORAGE -> "Хранилище ключей недоступно. Ничего не изменено."
        CredentialResult.REFUSED_FLOOR -> "Состояние слота не подтверждено. Ничего не изменено."
        CredentialResult.REFUSED_BUSY -> "Идёт другая операция. Ничего не изменено."
        CredentialResult.REFUSED_CLOSED -> "Сетевые функции закрыты до перезапуска приложения. Ничего не изменено."
        CredentialResult.COMMIT_FAILED ->
            "Хранилище не записало изменение. Слот закрыт, старое значение больше не используется."
    }

    const val ALREADY_SENDING = "Один запрос со старым состоянием мог уйти до этого изменения; изменение его не отменяет."

    // --- Scenarios ---

    const val SCENARIOS_GATE_CLOSED =
        "Сценарии закрыты в этой сборке: защищённое соединение, хранилище ключей или сценарии выключены."

    fun catalogNotice(): String = "Будет один GET-запрос к ${host(RemoteHost.YANDEX_IOT)} с вашим токеном. Ответ " +
        "содержит каталог вашего умного дома. Приложение оставит только ID, название и признак активности " +
        "сценариев и только в памяти до закрытия приложения. Ничего не запускается."

    const val CATALOG_CONFIRM = "Загрузить каталог"
    const val CATALOG_LOADING = "Загружаем каталог…"

    fun skipped(count: Int): String = "Пропущено записей с недопустимым ID или названием: $count"

    const val ENTRY_INACTIVE = "выключен в приложении Яндекса"

    fun bound(slotLabel: String): String = "Привязан: $slotLabel"

    fun bindButton(slotLabel: String): String = "В «$slotLabel»"

    const val NOT_BOUND = "не привязан"
    const val LAUNCH_ASK = "Запустить…"
    const val UNBIND = "Отвязать"
    const val CLEAR_BINDINGS = "Снять все привязки"
    const val LAUNCH_TITLE = "Запуск сценария"
    const val LAUNCH_STEPS = "проверочный GET, затем не больше одного POST"
    const val LAUNCH_ONCE = "Кнопка действует 30 секунд и срабатывает один раз."
    const val LAUNCH_AGAIN = "Показать снова"

    fun bindRefusal(reason: BindRefusal): String = when (reason) {
        BindRefusal.NOT_IN_CATALOG -> "Этой записи нет в загруженном каталоге. Загрузите каталог заново"
        BindRefusal.INACTIVE -> "Сценарий выключен в приложении Яндекса"
        BindRefusal.STALE_CATALOG -> "Каталог загружен для другого токена. Загрузите каталог заново"
        BindRefusal.DUPLICATE -> "Этот сценарий уже привязан к другому слоту"
    }

    fun scenarioWriteRefusal(reason: ScenarioWriteRefusal): String = when (reason) {
        ScenarioWriteRefusal.CREDENTIAL_UNUSABLE -> "Сначала сохраните токен Яндекса"
        ScenarioWriteRefusal.STORAGE_UNAVAILABLE -> "Хранилище ключей недоступно. Ничего не изменено"
        ScenarioWriteRefusal.BUSY -> "Идёт другая операция. Ничего не изменено"
        ScenarioWriteRefusal.CLOSED -> "Сетевые функции закрыты до перезапуска приложения"
    }

    fun scenarioNotice(notice: ScenarioNotice): String = when (notice) {
        is ScenarioNotice.Refused -> ScenarioText.refusal(notice.reason)
        is ScenarioNotice.BindRefused -> bindRefusal(notice.reason)
        is ScenarioNotice.WriteRefused -> scenarioWriteRefusal(notice.reason)
        ScenarioNotice.MayHaveBeenSent -> ALREADY_SENDING
    }

    // --- External AI ---

    const val AI_GATE_CLOSED =
        "Отправка закрыта в этой сборке: защищённое соединение, хранилище ключей или внешний AI выключены."
    const val PROVIDER_GROUP = "Провайдер"
    const val MODEL_GROUP = "Модель"

    fun providerRow(provider: AiProvider): String = "${provider.label} · ${host(provider.host)}"

    fun providerDetails(view: AiProviderView): String =
        "Ключ: ${credentialStatus(view.keyStatus)} · проверенных моделей: ${view.reviewedModels}"

    fun noReviewedModel(provider: AiProvider): String =
        "Для ${provider.label} нет проверенной модели в этой сборке. Отправка недоступна."

    const val CONSENT_TITLE = "Согласие на отправку"

    fun consent(provider: AiProvider): String = "Отправляется только точный текст, набранный на этом экране, на адрес " +
        "${host(provider.host)} с вашим ключом ${provider.label}. Провайдер может сохранить текст и начислить оплату " +
        "по вашему ключу. Ответ показывается только как простой текст: без ссылок, действий, озвучки и копирования."

    fun consentSwitch(provider: AiProvider): String = "Разрешить отправку в ${provider.label}"

    const val CONSENT_RESET = "Согласие выключается при каждом запуске приложения и при смене провайдера."

    fun cost(note: String?): String = "Стоимость: " + (note ?: "в проверенном профиле не указана; смотрите условия провайдера")

    fun retention(note: String?): String =
        "Хранение у провайдера: " + (note ?: "в проверенном профиле не указано; смотрите условия провайдера")

    const val DRAFT_TITLE = "Текст запроса"
    const val DRAFT_EMPTY = "Текст не набран"

    fun draftCount(length: Int): String = "Символов: $length из ${PromptKeys.MAX_UNITS}"

    const val SHOW_PREVIEW = "Показать запрос"
    const val PREVIEW_TITLE = "Запрос перед отправкой"
    const val EXACT_TEXT = "Точный текст:"
    const val EDIT_AGAIN = "Изменить текст"
    const val NEW_ASK = "Новый запрос"
    const val NO_MODEL = "не выбрана"

    fun waiting(provider: AiProvider): String = "Текст отправлен в ${provider.label} или отправляется. Ожидание не " +
        "дольше 30 секунд. Остановка прекращает только ожидание: провайдер мог уже получить текст."

    fun answerTitle(provider: AiProvider): String = "Ответ ${provider.label}"

    const val RESULT_TITLE = "Результат"

    fun draftProblem(problem: PlainText.Problem): String = when (problem) {
        PlainText.Problem.EMPTY -> "Текст пуст"
        PlainText.Problem.TOO_LONG -> "Текст длиннее ${PromptKeys.MAX_UNITS} символов"
        PlainText.Problem.MALFORMED_UTF16, PlainText.Problem.CONTROL_OR_FORMAT -> "Текст содержит недопустимые символы"
    }

    fun aiNotice(notice: AiNotice): String = when (notice) {
        is AiNotice.Refused -> AiText.block(notice.reason)
        is AiNotice.DraftInvalid -> draftProblem(notice.problem)
        AiNotice.ConsentStale -> "Текст согласия изменился. Прочитайте его снова и включите заново"
        AiNotice.WriteRefused -> "Изменение не записано. Ничего не изменено"
        AiNotice.MayHaveBeenSent -> ALREADY_SENDING
    }

    // --- Keyboards ---

    const val BACKSPACE = "Стереть"
    const val CLEAR = "Очистить"
    const val SPACE = "Пробел"
    const val SAVE = "Сохранить"
    const val CONFIRM_REPLACE_TITLE = "Подтвердите замену"
    const val CONFIRM_REPLACE = "Заменить"
    const val RETURN_TO_ENTRY = "Вернуться к вводу"
    const val ENTER = "Ввести"
    const val REMOVE = "Удалить"
    const val CONFIRM_REMOVE = "Удалить с устройства"

    fun upperCase(on: Boolean): String = if (on) "Строчные" else "Заглавные"

    fun layout(latin: Boolean): String = if (latin) "Русские буквы" else "Латинские буквы"
}
