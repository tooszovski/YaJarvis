package local.yajarvis.remote.scenario

/** Russian UI texts. They never claim that a device changed state. */
object ScenarioText {
    const val CONFIRM_BUTTON = "Запустить сценарий"
    const val LOAD_BUTTON = "Загрузить сценарии"
    const val WARNING = "Сценарий выполнит умный дом Яндекса. ЯДжарвис не видит действия сценария и не проверяет устройства."
    const val ALLOWLIST_NOTE = "Разрешены только выбранные вами сценарии, не больше трёх. Это ограничение ЯДжарвиса, а не Яндекса."
    const val ACCEPTED = "Яндекс принял запрос запуска сценария. Результат устройств не проверен"
    const val UNKNOWN = "Результат неизвестен; сценарий мог выполниться"
    const val NOT_SENT = "Запрос не отправлен. Сценарий не запускался"

    fun previewTitle(preview: ScenarioPreview): String = "${preview.binding.name} · ${preview.binding.slot.label}"

    fun status(status: ScenarioStatus): String = when (status) {
        ScenarioStatus.UnavailableInBuild -> refusal(ScenarioRefusal.UNAVAILABLE_IN_BUILD)
        is ScenarioStatus.Blocked -> refusal(status.reason)
        is ScenarioStatus.Ready ->
            if (status.bindings.isEmpty()) "Сценарии не выбраны" else "Выбрано сценариев: ${status.bindings.size}"
    }

    fun refusal(reason: ScenarioRefusal): String = when (reason) {
        ScenarioRefusal.UNAVAILABLE_IN_BUILD -> "Запуск сценариев недоступен в этой сборке: нет разрешения на сеть"
        ScenarioRefusal.NOT_CONFIGURED -> "Не настроено"
        ScenarioRefusal.ACCESS_REJECTED -> "Яндекс отклонил доступ. Подключите доступ заново"
        ScenarioRefusal.STORAGE_UNAVAILABLE -> "Хранилище ключей недоступно. Сценарии отключены"
        ScenarioRefusal.NOT_FOREGROUND -> "Экран не активен. Подтвердите запуск заново"
        ScenarioRefusal.NOT_BOUND -> "Этот слот не привязан к сценарию"
        ScenarioRefusal.STALE -> "Выбор сценариев или доступ изменились. Подтвердите запуск заново"
        ScenarioRefusal.EXPIRED -> "Подтверждение истекло. Подтвердите запуск заново"
        ScenarioRefusal.ALREADY_USED -> "Этот запуск уже отправлен"
        ScenarioRefusal.BUSY -> "Уже выполняется другой запрос"
        ScenarioRefusal.CANCELLED -> "Запуск отменён"
    }

    fun failure(failure: ScenarioFailure): String = when (failure) {
        ScenarioFailure.BAD_REQUEST -> "Яндекс отклонил запрос как ошибочный"
        ScenarioFailure.ACCESS_REJECTED -> "Яндекс отклонил доступ. Новые запуски заблокированы, пока доступ не исправлен"
        ScenarioFailure.NOT_FOUND -> "Сценарий не найден. Привязка снята, выберите сценарий заново"
        ScenarioFailure.RATE_LIMITED -> "Яндекс ограничил частоту запросов. Повторите позже вручную"
        ScenarioFailure.SERVER_ERROR -> "Сервер Яндекса вернул ошибку"
        ScenarioFailure.PROVIDER_REPORTED_ERROR -> "Яндекс сообщил об ошибке"
        ScenarioFailure.MALFORMED_RESPONSE -> "Ответ Яндекса не распознан"
        ScenarioFailure.TRANSPORT -> "Нет связи с Яндексом"
        ScenarioFailure.CANCELLED -> "Остановлено"
        ScenarioFailure.SCENARIO_MISSING -> "Сценарий больше не найден в Яндексе. Привязка снята"
        ScenarioFailure.SCENARIO_INACTIVE -> "Сценарий выключен в приложении Яндекса"
    }

    fun outcome(outcome: ScenarioOutcome): String = when (outcome) {
        is ScenarioOutcome.Refused -> refusal(outcome.reason)
        is ScenarioOutcome.VerificationFailed -> "${failure(outcome.failure)}. Запуск не выполнен"
        is ScenarioOutcome.NotSent -> NOT_SENT
        is ScenarioOutcome.Accepted -> ACCEPTED
        is ScenarioOutcome.Rejected ->
            if (outcome.failure == ScenarioFailure.PROVIDER_REPORTED_ERROR) "Яндекс сообщил об ошибке. Запуск не подтверждён"
            else failure(outcome.failure)
        ScenarioOutcome.Unknown -> UNKNOWN
    }

    fun catalog(result: CatalogResult): String = when (result) {
        is CatalogResult.Loaded -> "Найдено сценариев: ${result.catalog.entries.size}"
        is CatalogResult.Failed -> failure(result.failure)
        is CatalogResult.Refused -> refusal(result.reason)
    }
}
