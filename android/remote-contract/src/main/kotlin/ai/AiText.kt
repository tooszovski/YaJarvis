package local.yajarvis.remote.ai

/** Russian UI texts of the separate screen. No promise of a ChatGPT login, of key safety or of provider storage. */
object AiText {
    const val TITLE = "Внешний AI · текст"
    const val INPUT_NOTE = "Отправляется только текст, набранный здесь. Голос, история и команды Джарвиса не передаются."
    const val CHECK_BUTTON = "Проверить отправку"
    const val STOP_BUTTON = "Остановить ожидание"

    fun sendButton(provider: AiProvider): String = "Отправить этот текст в ${provider.label}"

    fun warning(preview: RequestPreview): String {
        val model = preview.model?.let { " (${it.label})" } ?: ""
        return "Точный текст уйдёт в ${preview.provider.label}$model. " +
            "Провайдер может сохранить его и начислить оплату по вашему ключу."
    }

    fun block(reason: AiBlock): String = when (reason) {
        AiBlock.UNAVAILABLE_IN_BUILD -> "В этой сборке отправка недоступна: нет разрешения на сеть"
        AiBlock.DISABLED -> "Внешний AI выключен"
        AiBlock.MODEL_UNREVIEWED -> "Модель не проверена для этой сборки"
        AiBlock.CREDENTIAL_MISSING -> "Ключ не настроен"
        AiBlock.CREDENTIAL_REJECTED -> "Провайдер отклонил ключ. Отправка заблокирована до замены ключа"
        AiBlock.STORAGE_UNAVAILABLE -> "Хранилище ключей недоступно"
        AiBlock.NOT_FOREGROUND -> "Экран не активен. Проверьте отправку заново"
        AiBlock.BUSY -> "Уже выполняется другой запрос"
        AiBlock.STALE -> "Текст или настройки изменились. Проверьте отправку заново"
        AiBlock.EXPIRED -> "Подтверждение истекло. Проверьте отправку заново"
        AiBlock.ALREADY_USED -> "Этот текст уже отправлен"
    }

    /** The text to show. For [AiOutcome.Text] it is the answer itself, as plain text. */
    fun outcome(outcome: AiOutcome): String = when (outcome) {
        is AiOutcome.Text -> outcome.value
        // YJ-173 M3: these three come only from an answer after the send. The provider had the text and may charge.
        AiOutcome.Refused -> "Провайдер отказался отвечать; провайдер мог начислить оплату"
        AiOutcome.Incomplete -> "Ответ неполный и не показан; провайдер мог начислить оплату"
        AiOutcome.AuthenticationRejected -> "Провайдер отклонил ключ. Отправка заблокирована до замены ключа"
        AiOutcome.RateLimited -> "Провайдер ограничил частоту запросов. Повторите позже вручную"
        AiOutcome.ProtocolFailure -> "Ответ провайдера не распознан и не показан; провайдер мог начислить оплату"
        is AiOutcome.TransportFailure ->
            if (outcome.mayHaveReachedProvider) "Связь прервана; провайдер мог получить текст и начислить оплату"
            else "Не удалось связаться с провайдером. Текст не отправлен"
        is AiOutcome.Cancelled ->
            if (outcome.mayHaveReachedProvider) "Ожидание остановлено; провайдер мог получить текст и начислить оплату"
            else "Отправка отменена. Текст не отправлен"
        is AiOutcome.Blocked -> block(outcome.reason)
    }
}
