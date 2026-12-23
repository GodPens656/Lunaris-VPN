package dev.sever.client

/** Shared offline catalogue for both app targets, the settings picker and the gallery.
 * Region codes identify scenic locations; they are not a list of sovereign states. */
internal data class AtlasLandmark(val region: String, val country: String, val locality: String, val title: String)

internal val atlasLandmarks = listOf(
    AtlasLandmark("ad", "Андорра", "Андорра-ла-Велья", "Каса-де-ла-Валь"),
    AtlasLandmark("al", "Албания", "Гирокастра", "Крепость Гирокастры"),
    AtlasLandmark("am", "Армения", "Араратская долина", "Хор Вирап на фоне Арарата"),
    AtlasLandmark("at", "Австрия", "Вена", "Дворец Шёнбрунн"),
    AtlasLandmark("az", "Азербайджан", "Баку", "Девичья башня в Баку"),
    AtlasLandmark("ba", "Босния и Герцеговина", "Мостар", "Старый мост в Мостаре"),
    AtlasLandmark("be", "Бельгия", "Брюссель", "Атомиум"),
    AtlasLandmark("bg", "Болгария", "Рильские горы", "Рильский монастырь"),
    AtlasLandmark("by", "Беларусь", "Мир", "Мирский замок"),
    AtlasLandmark("ch", "Швейцария", "Окрестности Церматта", "Маттерхорн"),
    AtlasLandmark("cy", "Кипр", "Пафос", "Археологический парк Като-Пафос"),
    AtlasLandmark("cz", "Чехия", "Прага", "Карлов мост"),
    AtlasLandmark("de", "Германия", "Берлин", "Бранденбургские ворота"),
    AtlasLandmark("dk", "Дания", "Копенгаген", "Нюхавн"),
    AtlasLandmark("ee", "Эстония", "Таллин", "Старый город Таллина"),
    AtlasLandmark("es", "Испания", "Барселона", "Саграда Фамилия"),
    AtlasLandmark("fi", "Финляндия", "Хельсинки", "Кафедральный собор Хельсинки"),
    AtlasLandmark("fr", "Франция", "Париж", "Эйфелева башня"),
    AtlasLandmark("gb", "Великобритания", "Лондон", "Биг-Бен и Вестминстерский дворец"),
    AtlasLandmark("ge", "Грузия", "Степанцминда", "Гергетская церковь и Казбек"),
    AtlasLandmark("gr", "Греция", "Афины", "Афинский акрополь"),
    AtlasLandmark("hk", "Гонконг", "Виктория-Харбор", "Гавань Виктория"),
    AtlasLandmark("hr", "Хорватия", "Плитвицкие озёра", "Плитвицкие озёра"),
    AtlasLandmark("hu", "Венгрия", "Будапешт", "Здание парламента в Будапеште"),
    AtlasLandmark("ie", "Ирландия", "Графство Клэр", "Утёсы Мохер"),
    AtlasLandmark("is", "Исландия", "Юго-запад Исландии", "Водопад Гюдльфосс"),
    AtlasLandmark("it", "Италия", "Рим", "Колизей"),
    AtlasLandmark("kz", "Казахстан", "Астана", "Монумент «Байтерек»"),
    AtlasLandmark("li", "Лихтенштейн", "Вадуц", "Замок Вадуц"),
    AtlasLandmark("lt", "Литва", "Тракай", "Тракайский островной замок"),
    AtlasLandmark("lu", "Люксембург", "Люксембург", "Казематы Бок"),
    AtlasLandmark("lv", "Латвия", "Рига", "Дом Черноголовых"),
    AtlasLandmark("mc", "Монако", "Монте-Карло", "Казино Монте-Карло"),
    AtlasLandmark("md", "Молдова", "Долина Реута", "Старый Орхей"),
    AtlasLandmark("me", "Черногория", "Котор", "Старый город Котора"),
    AtlasLandmark("mk", "Северная Македония", "Охрид", "Охридское озеро"),
    AtlasLandmark("mt", "Мальта", "Валлетта", "Собор Святого Иоанна в Валлетте"),
    AtlasLandmark("nl", "Нидерланды", "Амстердам", "Каналы Амстердама и Вестеркерк"),
    AtlasLandmark("no", "Норвегия", "Гейрангер", "Гейрангер-фьорд"),
    AtlasLandmark("pl", "Польша", "Краков", "Вавельский замок"),
    AtlasLandmark("pt", "Португалия", "Лиссабон", "Башня Белен"),
    AtlasLandmark("ro", "Румыния", "Бран", "Замок Бран"),
    AtlasLandmark("rs", "Сербия", "Белград", "Белградская крепость"),
    AtlasLandmark("ru", "Россия", "Москва", "Московский Кремль"),
    AtlasLandmark("se", "Швеция", "Стокгольм", "Стокгольмская ратуша"),
    AtlasLandmark("sg", "Сингапур", "Марина-Бей", "Марина-Бэй-Сэндс"),
    AtlasLandmark("si", "Словения", "Блед", "Бледское озеро"),
    AtlasLandmark("sk", "Словакия", "Братислава", "Братиславский град над Дунаем"),
    AtlasLandmark("sm", "Сан-Марино", "Монте-Титано", "Башня Гуаита"),
    AtlasLandmark("tr", "Турция", "Стамбул", "Айя-София"),
    AtlasLandmark("ua", "Украина", "Киев", "Софийский собор в Киеве"),
    AtlasLandmark("us", "США", "Нью-Йорк", "Статуя Свободы"),
    AtlasLandmark("va", "Ватикан", "Ватикан", "Собор Святого Петра"),
    AtlasLandmark("xk", "Косово", "Дечани", "Монастырь Высокие Дечаны"),
).associateBy { it.region }

/**
 * Match flags, not country names, raw subscription links or IPs. Regional indicators are
 * paired left-to-right: the tail of 🇺🇸 and head of 🇪🇸 must never become 🇸🇪.
 */
internal fun firstAtlasLandmark(serverName: String?): AtlasLandmark? {
    val name = serverName ?: return null
    var i = 0
    while (i < name.length) {
        val a = name.regionLetter(i)
        if (a == null) { i++; continue }
        val b = name.regionLetter(i + 2)
        if (b == null) { i += 2; continue }
        atlasLandmarks["$a$b"]?.let { return it }
        i += 4
    }
    return null
}

internal fun String.regionLetter(index: Int): Char? {
    if (getOrNull(index) != '\uD83C') return null
    val letter = getOrNull(index + 1)?.code ?: return null
    return if (letter in 0xDDE6..0xDDFF) 'a' + (letter - 0xDDE6) else null
}
