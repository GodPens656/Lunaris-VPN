package dev.sever.client

import kotlin.test.*

class SettingsSearchTest {
    @Test fun everydayRussianAndTechnicalTermsFindRealControls() {
        fun find(query: String) = findSettingEntries(query, desktop = false, mobile = true, tutorial = true)
        assertTrue(find("ускоренный автовыбор").any { it.target == "fast_auto_server" })
        assertTrue(find("батарею").any { it.target == "mobile-wake" })
        assertTrue(find("приложение без VPN").any { it.target == "mobile-apps" })
        assertTrue(find("ПИНГ при запуске").any { it.target == "ping_on_start" })
        assertTrue(find("proxy-get").any { it.target == "probe-method" })
        assertTrue(find("новые ядра").any { it.target == "core-versions" })
        assertTrue(find("убрать сайт без впн").any { it.target == "bypass_domains" })
        assertTrue(find("напрямую для доменов рф").any { it.target == "bypass_russian_domains" })
        assertTrue(find("фрагментация").any { it.section == "profile_transport" })
    }
    @Test fun searchExcludesUnavailablePlatformSectionsAndTutorial() {
        val desktop = findSettingEntries("приложение без vpn", true, false, false)
        val android = findSettingEntries("приложение без vpn", false, true, false)
        assertTrue(desktop.any { it.target == "windows-apps" })
        assertFalse(desktop.any { it.section == "mobile-vpn" })
        assertTrue(android.any { it.target == "mobile-apps" })
        assertFalse(android.any { it.section == "desktop-app-exclusions" })
        assertTrue(findSettingEntries("трей", false, true, false).isEmpty())
        assertTrue(findSettingEntries("обучение", true, false, false).isEmpty())
        assertTrue(findSettingEntries("обучение", true, false, true).any { it.section == "tutorial" })
        assertFalse(settingSearchActive("   "))
        assertTrue(findSettingEntries("несуществующий запрос", true, false, false).isEmpty())
    }
}
