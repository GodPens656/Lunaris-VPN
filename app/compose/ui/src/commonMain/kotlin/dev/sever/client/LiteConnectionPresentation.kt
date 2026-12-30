package dev.sever.client

internal data class LiteConnectionPresentation(
    val caption: String,
    val stable: Boolean = false,
    val failure: Boolean = false,
)

internal fun liteConnectionFailure(code: String?): String = when (code) {
    "no_target" -> "Сервер не выбран."
    "no_servers" -> "Добавьте подписку или сервер."
    "no_eligible_servers" -> "Нет подходящих серверов. Проверьте подписку."
    "servers_unreachable" -> "Серверы не отвечают. Проверьте интернет."
    "requires_hybrid" -> "Выберите ядро «sing-box / Xray»."
    "concord_reality_unsupported" -> "Concord не поддерживает этот вариант REALITY. Выберите другое ядро."
    "no_compatible_core" -> "Этот сервер не поддерживается. Выберите другой."
    "all_cores_failed" -> "Ни один способ не сработал. Выберите другой сервер."
    "https_failed" -> "Сервер не прошёл проверку HTTPS. Проверьте интернет и выберите другой сервер."
    "device_settings" -> "Не удалось создать VPN-туннель. Отключите другой VPN и проверьте разрешение на VPN в настройках устройства."
    "system_proxy" -> "Не удалось настроить системный прокси. Закройте другие прокси-приложения и проверьте настройки прокси в Windows."
    "port_busy" -> "Локальный порт занят. Закройте другое VPN-приложение или смените порт в настройках."
    "timeout" -> "Сервер не ответил вовремя. Попробуйте снова."
    "permission_denied" -> "Разрешите VPN на устройстве и попробуйте снова."
    "service_incompatible" -> "Обновите службу LunarisVPN в Windows."
    "disconnect_failed" -> "Не удалось отключить VPN. Попробуйте снова."
    "traffic_blocked" -> "Трафик заблокирован. Переподключитесь."
    // Do not display or inspect arbitrary error messages. Codes may be absent on older backends.
    else -> "Не удалось подключиться. Попробуйте ещё раз."
}

internal fun liteConnectionPresentation(
    loaded: Boolean,
    startupFailed: Boolean,
    phase: String?,
    hasTarget: Boolean,
    selectingCore: Boolean,
    selectingServer: Boolean,
    errorCode: String?,
    coreStage: String? = null,
): LiteConnectionPresentation = when {
    !loaded && startupFailed -> LiteConnectionPresentation("Не удалось запустить VPN. Попробуйте ещё раз.", failure = true)
    !loaded -> LiteConnectionPresentation("Загрузка…")
    phase == "disconnecting" -> LiteConnectionPresentation("Отключаем VPN…")
    phase == "error" -> LiteConnectionPresentation(liteConnectionFailure(errorCode), failure = true)
    selectingCore -> LiteConnectionPresentation(coreStage ?: "Подбираем ядро для подключения…")
    selectingServer -> LiteConnectionPresentation("Подбираем сервер…")
    phase == "connecting" -> LiteConnectionPresentation("Подключаем VPN…")
    phase == "connected" -> LiteConnectionPresentation("Подключено", stable = true)
    !hasTarget -> LiteConnectionPresentation(liteConnectionFailure("no_target"))
    else -> LiteConnectionPresentation("Отключено", stable = true)
}
