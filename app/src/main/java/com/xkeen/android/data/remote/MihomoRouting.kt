package com.xkeen.android.data.remote

import com.xkeen.android.domain.model.CustomRoute
import com.xkeen.android.domain.model.RoutingConfig
import com.xkeen.android.domain.model.RoutingPreset

/** Only edit the rules belonging to the requested control. Never rebuild a user's
 * rule list from a different core, or drop unfamiliar rules during a round trip. */
internal object MihomoRouting {
    const val PAUSED = "x-xkeen-paused-rules"
    private const val DIRECT = "MATCH,DIRECT"
    private const val VPN = "MATCH,PROXY"
    private const val BENCH = SubscriptionNames.BENCH_RULE
    private val country = listOf("DOMAIN-SUFFIX,ru,DIRECT", "DOMAIN-SUFFIX,su,DIRECT",
        "DOMAIN-SUFFIX,xn--p1ai,DIRECT", "GEOSITE,category-ru,DIRECT", "GEOIP,RU,DIRECT,no-resolve")
    private val defaults = country + "DOMAIN-SUFFIX,рф,DIRECT"
    private val lan = XrayConfigRemote.STANDARD_PRIVATE_RANGES.map { ip(it, "DIRECT") }
    fun standard() = lan + country + VPN
    private val youtube = XrayConfigRemote.YOUTUBE_DOMAINS.map { domain(it, "PROXY") }
    private val aqara = XrayConfigRemote.AQARA_DOMAINS.map { domain(it, "PROXY") } +
        XrayConfigRemote.AQARA_IPS.map { ip(it, "PROXY") }

    private fun domain(value: String, target: String) = "DOMAIN-SUFFIX,${value.removePrefix("domain:")},$target"
    private fun ip(value: String, target: String, source: Boolean = false): String {
        val v6 = ':' in value
        val cidr = if ('/' in value) value else value + if (v6) "/128" else "/32"
        val kind = (if (source) "SRC-" else "") + (if (v6) "IP-CIDR6" else "IP-CIDR")
        return "$kind,$cidr,$target" + if (source) "" else ",no-resolve"
    }

    private fun custom(rule: String): CustomRoute? {
        if (rule in defaults || rule in lan || rule in youtube || rule in aqara) return null
        val parts = rule.split(',')
        if (parts.size !in 3..4 || parts[2] !in setOf("DIRECT","PROXY")) return null
        val type = when (parts[0]) {
            "DOMAIN-SUFFIX" -> "domain"
            "SRC-IP-CIDR", "SRC-IP-CIDR6" -> "source"
            "IP-CIDR", "IP-CIDR6" -> "ip"
            else -> return null
        }
        if (parts.size == 4 && (type != "ip" || parts[3] != "no-resolve")) return null
        val value = if (type == "source") parts[1].removeSuffix("/32").removeSuffix("/128") else parts[1]
        return CustomRoute(value, parts[2].lowercase(), routeType = type)
    }

    private fun encode(route: CustomRoute): String {
        val value = route.value.trim()
        require(value.isNotEmpty() && value.none { it.isWhitespace() || it in ",()" || it.isISOControl() }) {
            "Проверьте адрес маршрута"
        }
        require(route.target in setOf("proxy", "direct"))
        return when (route.routeType) {
            "domain" -> domain(java.net.IDN.toASCII(value, java.net.IDN.USE_STD3_ASCII_RULES).lowercase(), route.target.uppercase())
            "source", "ip" -> ip(value, route.target.uppercase(), route.routeType == "source")
            else -> error("Неизвестный тип маршрута")
        }
    }

    private fun strings(value: Any?): List<String> {
        require(value is List<*>) { "Некорректный список правил Mihomo" }
        return value.map { requireNotNull(it as? String) { "Некорректное правило Mihomo" } }
    }

    fun effective(config: Map<String, Any?>): List<String> {
        val rules = strings(config["rules"] ?: emptyList<String>())
        if (PAUSED !in config) return rules
        require(rules.filterNot { it == BENCH } == listOf(DIRECT)) {
            "Правила изменились во время режима «Всё напрямую». Проверьте конфигурацию Mihomo"
        }
        return strings(config[PAUSED]) + DIRECT
    }

    fun read(config: Map<String, Any?>, base: RoutingConfig, zona: Boolean, legacyZona: List<String>): RoutingConfig {
        val rules = effective(config)
        require(config["mode"]?.toString()?.lowercase() in listOf(null,"rule")) {
            "В Mihomo выбран другой режим. Для управления правилами нужен режим rule"
        }
        require(rules.lastOrNull() in listOf(DIRECT, VPN)) {
            if (rules.isEmpty()) "В Mihomo ещё нет маршрутов. Сначала подключите подписку или соберите конфигурацию"
            else "Пользовательские правила Mihomo. Завершающее правило не соответствует режимам приложения"
        }
        val preset = when {
            rules.lastOrNull() == DIRECT -> RoutingPreset.ALL_DIRECT
            rules.any { it == "GEOIP,RU,DIRECT,no-resolve" || it == "GEOSITE,category-ru,DIRECT" } -> RoutingPreset.RU_DIRECT
            else -> RoutingPreset.ALL_VPN
        }
        return base.copy(preset = preset, zonaDirect = zona,
            youtubeUnblock = rules.containsAll(youtube), aqaraEnabled = rules.containsAll(aqara),
            customRoutes = rules.filterNot { it in legacyZona }.mapNotNull(::custom))
    }

    fun edit(config: MutableMap<String, Any?>, before: RoutingConfig, next: RoutingConfig, subscribed: Boolean) {
        require(config["mode"]?.toString()?.lowercase() in listOf(null, "rule")) {
            "Для переключения маршрутов нужен режим rule в Mihomo"
        }
        val rules = effective(config).toMutableList()
        val bench = subscribed || BENCH in rules || BENCH in strings(config["rules"] ?: emptyList<String>())
        val paused = config.remove(PAUSED) != null
        rules.removeAll { it == BENCH }
        if (rules.lastOrNull() in listOf(DIRECT, VPN)) rules.removeAt(rules.lastIndex)
        else require(rules.isEmpty()) { "В конфигурации нет стандартного завершающего правила Mihomo. Проверьте раздел rules" }
        require(rules.none { it.trim().startsWith("MATCH,", true) || it.trim().startsWith("FINAL,", true) }) {
            "В конфигурации есть нестандартное завершающее правило. Оно сохранено без изменений"
        }
        if (before.preset != next.preset) {
            rules.removeAll { it in defaults }
            if (next.preset == RoutingPreset.RU_DIRECT) {
                rules += lan.filterNot { it in rules }
                rules += country
            }
        }
        fun feature(key: String, group: List<String>, old: Boolean, enabled: Boolean) {
            if (old == enabled) return
            if (enabled) {
                val index = rules.indexOfFirst { it in defaults }.let { if (it < 0) rules.size else it }
                val missing = group.filterNot { it in rules }
                // Remember only the entries we own, including across pause and re-subscription.
                if (missing.size < group.size) config[key] = missing else config.remove(key)
                rules.addAll(index, missing)
            } else {
                val added = config.remove(key)?.let(::strings) ?: group
                require(added.all { it in group }) { "Повреждён список правил переключателя" }
                added.distinct().forEach { rules.remove(it) }
            }
        }
        feature("x-xkeen-youtube-added", youtube, before.youtubeUnblock, next.youtubeUnblock)
        feature("x-xkeen-aqara-added", aqara, before.aqaraEnabled, next.aqaraEnabled)
        for (route in before.customRoutes - next.customRoutes.toSet()) {
            require(rules.removeAll { custom(it) == route }) { "Маршрут изменился. Обновите экран" }
        }
        for (route in next.customRoutes - before.customRoutes.toSet()) {
            val encoded = encode(route)
            require(custom(encoded) != null) { "Адрес уже входит в правила приложения" }
            val key = encoded.removeSuffix(",no-resolve").substringBeforeLast(',')
            require(rules.none { it !in SubscriptionNames.GEO_RULES &&
                it.removeSuffix(",no-resolve").substringBeforeLast(',') == key }) { "Такой маршрут уже есть" }
            val index = if (route.routeType == "source") 0 else rules.takeWhile { it.startsWith("SRC-IP-CIDR") }.size
            rules.add(index, encoded)
        }
        val prefix = if (bench) listOf(BENCH) else emptyList()
        if (next.preset == RoutingPreset.ALL_DIRECT) {
            // Save exceptions outside the active list. The measurement listener stays usable.
            config[PAUSED] = rules
            config["rules"] = prefix + DIRECT
        } else {
            if (paused && !subscribed) rules.removeAll { it in SubscriptionNames.GEO_RULES }
            if (subscribed && before.preset == RoutingPreset.ALL_DIRECT) {
                val index = rules.indexOfFirst { it in defaults || it in youtube || it in aqara }
                    .let { if (it < 0) rules.size else it }
                rules.addAll(index, SubscriptionNames.GEO_RULES.filterNot { it in rules })
            }
            config["rules"] = prefix + rules + VPN
        }
    }
}
