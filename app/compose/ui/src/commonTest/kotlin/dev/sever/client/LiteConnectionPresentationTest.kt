package dev.sever.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiteConnectionPresentationTest {
    private fun presentation(phase: String? = "disconnected", loaded: Boolean = true,
        startupFailed: Boolean = false, target: Boolean = true, core: Boolean = false,
        servers: Boolean = false, code: String? = null) =
        liteConnectionPresentation(loaded, startupFailed, phase, target, core, servers, code)

    @Test fun stableStatesHaveAShortCaption() {
        assertTrue(presentation().stable)
        assertEquals("Отключено", presentation().caption)
        assertTrue(presentation("connected").stable)
        assertEquals("Подключено", presentation("connected").caption)
        assertEquals("Сервер не выбран.", presentation(target = false).caption)
    }

    @Test fun automaticCoreAndServerPhasesAreVisibleAndCancellable() {
        assertEquals("Подбираем сервер…", presentation("connecting", servers = true).caption)
        assertEquals("Подбираем ядро для подключения…",
            presentation("connecting", core = true, servers = true).caption)
        assertEquals("Подключаем VPN…", presentation("connecting").caption)
        assertEquals("Отключаем VPN…", presentation("disconnecting", core = true, servers = true).caption)
        assertFalse(presentation("connecting", core = true).failure)
    }

    @Test fun eachKnownFailureHasFriendlyText() {
        mapOf("no_target" to "Сервер не выбран.", "no_servers" to "Добавьте подписку или сервер.",
            "no_eligible_servers" to "Нет подходящих серверов. Проверьте подписку.", "servers_unreachable" to "Серверы не отвечают. Проверьте интернет.",
            "requires_hybrid" to "Выберите ядро «sing-box / Xray».",
            "concord_reality_unsupported" to "Concord не поддерживает этот вариант REALITY. Выберите другое ядро.",
            "no_compatible_core" to "Этот сервер не поддерживается. Выберите другой.",
            "all_cores_failed" to "Ни один способ не сработал. Выберите другой сервер.",
            "timeout" to "Сервер не ответил вовремя. Попробуйте снова.", "permission_denied" to "Разрешите VPN на устройстве и попробуйте снова.",
            "service_incompatible" to "Обновите службу LunarisVPN в Windows.",
            "disconnect_failed" to "Не удалось отключить VPN. Попробуйте снова.",
            "traffic_blocked" to "Трафик заблокирован. Переподключитесь.").forEach { (code, text) ->
            val status = presentation("error", core = true, servers = true, code = code)
            assertEquals(text, status.caption)
            assertTrue(status.failure)
        }
    }

    @Test fun nothingFromUnknownOrOldBackendErrorCodesIsDisplayed() {
        val generic = "Не удалось подключиться. Попробуйте ещё раз."
        listOf(null, "unknown", "connection_failed", "password=not-for-ui", "vless://fake@host.invalid:1")
            .forEach { assertEquals(generic, presentation("error", code = it).caption) }
        assertEquals("Загрузка…", presentation(loaded = false).caption)
        assertTrue(presentation(loaded = false, startupFailed = true).failure)
        assertEquals("Не удалось запустить VPN. Попробуйте ещё раз.",
            presentation(loaded = false, startupFailed = true).caption)
    }
}
