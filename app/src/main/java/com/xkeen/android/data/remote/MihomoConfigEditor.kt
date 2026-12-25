package com.xkeen.android.data.remote

import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.domain.model.RoutingConfig
import com.xkeen.android.domain.model.RoutingPreset
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.representer.Representer

/** Edits the existing document, preserving settings outside the requested sections. */
internal class MihomoConfigEditor {
    private val loader = LoaderOptions().apply { isAllowDuplicateKeys = false }
    private val dumper = DumperOptions().apply {
        defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        isPrettyFlow = true
    }
    private val yaml = Yaml(SafeConstructor(loader), Representer(dumper), dumper, loader)

    fun groups(raw: String): List<String> = maps(document(raw)["proxy-groups"]).filter {
        it["type"] in setOf("select", "url-test", "fallback", "load-balance") && name(it) !in SubscriptionNames.GROUPS
    }.map { name(it) }

    fun hasGroup(raw: String, group: String): Boolean = maps(document(raw)["proxy-groups"]).any { name(it) == group }

    /** URL of the app-managed subscription provider, or null when none is configured. */
    fun subscriptionUrl(raw: String): String? {
        val providers = document(raw)["proxy-providers"] as? Map<*, *> ?: return null
        return ((providers[SubscriptionNames.PROVIDER] as? Map<*, *>)?.get("url") as? String)?.takeIf { it.isNotBlank() }
    }

    fun secondSubscriptionUrl(raw: String): String? {
        val config = document(raw)
        val providers = config["proxy-providers"] as? Map<*, *> ?: return null
        val second = providers[SubscriptionNames.SECOND] as? Map<*, *> ?: return null
        if (!ownsSecond(config)) return null
        return (second["url"] as? String)?.takeIf { it.isNotBlank() }
    }

    private fun ownsSecond(config: Map<String, Any?>): Boolean =
        maps(config["proxy-groups"]).any { group ->
            name(group) in SubscriptionNames.GROUPS && isManagedGroup(group) &&
                (group["use"] as? List<*>)?.contains(SubscriptionNames.SECOND) == true
        }

    fun excludesRussia(raw: String): Boolean {
        val config = document(raw)
        val providers = map(config["proxy-providers"])
        return SubscriptionNames.providers(ownsSecond(config)).all {
            val provider = providers[it] as? Map<*, *> ?: return@all false
            RussianNodes.enabled(provider["exclude-filter"] as? String ?: "")
        }
    }

    /** Edit only owned providers. All four groups (including the probe listener) use them.
     * Discard a stale benchmark whitelist only if no eligible member of that group remains. */
    fun setRussiaFilter(raw: String, exclude: Boolean, reset: Set<String> = emptySet()): String {
        val config = document(raw)
        val keys = SubscriptionNames.providers(ownsSecond(config))
        val providers = map(config["proxy-providers"])
        require(keys.all { providers[it] is Map<*, *> } &&
            maps(config["proxy-groups"]).any { name(it) == SubscriptionNames.ALL && isManagedGroup(it) }) {
            "Не найдены группы подписки XKeen. Обновите список серверов."
        }
        config["proxy-providers"] = providers.mapValues { (key, value) ->
            if (key !in keys) value else map(value).toMutableMap().apply {
                val existing = get("exclude-filter")
                require(existing == null || existing is String) { "Неизвестный формат фильтра подписки" }
                val next = RussianNodes.edit(existing as? String ?: "", exclude)
                if (next.isEmpty()) remove("exclude-filter") else put("exclude-filter", next)
            }
        }
        if (reset.isNotEmpty()) config["proxy-groups"] = maps(config["proxy-groups"]).map { group ->
            if (isManagedGroup(group) && name(group) in reset &&
                name(group) in setOf(SubscriptionNames.BEST, SubscriptionNames.GEO)) group - "filter" else group
        }
        return yaml.dump(config)
    }

    /** Only the download of the managed subscription should bypass the routing rules. */
    fun directSubscription(raw: String): String {
        val config = document(raw)
        val providers = map(config["proxy-providers"])
        val managed = SubscriptionNames.providers(ownsSecond(config))
        var changed = false
        config["proxy-providers"] = providers.mapValues { (key, value) ->
            if (key !in managed || value !is Map<*, *> || value["proxy"] == "DIRECT") value
            else {
                changed = true
                map(value) + ("proxy" to "DIRECT")
            }
        }
        return if (changed) yaml.dump(config) else raw
    }

    private fun userRules(config: Map<String, Any?>): List<String> {
        val rules = config["rules"] ?: emptyList<String>()
        require(rules is List<*> && rules.all { it is String }) { "Некорректный список правил Mihomo" }
        return rules.filterIsInstance<String>().filterNot { SubscriptionNames.isManagedRule(it) }
    }

    fun needsStandard(raw: String) = userRules(document(raw)).isEmpty()

    /** Import server definitions without replacing the active Mihomo document. */
    fun rebuild(existing: String, generated: String): String {
        val current = document(existing)
        val fresh = document(generated)
        val proxies = maps(current["proxies"]).associateByTo(linkedMapOf(), ::name)
        require(proxies.size == maps(current["proxies"]).size) { "В Mihomo повторяются имена серверов" }
        val imported = maps(fresh["proxies"])
        val groups = maps(current["proxy-groups"]).associateByTo(linkedMapOf(), ::name)
        require(groups.size == maps(current["proxy-groups"]).size) { "В Mihomo повторяются имена групп" }
        for (node in imported) {
            require(name(node) !in groups) { "Имя сервера совпадает с группой Mihomo" }
            proxies[name(node)] = node
        }
        for (group in maps(fresh["proxy-groups"])) {
            val key = name(group)
            require(key !in proxies) { "Имя группы совпадает с сервером Mihomo" }
            val old = groups[key]
            if (old == null) groups[key] = group
            else {
                require(old["type"] == group["type"]) { "Группа $key уже настроена иначе. Импорт отменён" }
                val members = old["proxies"] ?: emptyList<String>()
                require(members is List<*>) { "Некорректный список серверов $key" }
                groups[key] = old + ("proxies" to (members + (group["proxies"] as List<*>)).distinct())
            }
        }
        current["proxies"] = proxies.values.toList()
        current["proxy-groups"] = groups.values.toList()
        if (userRules(current).isEmpty()) {
            require(MihomoRouting.PAUSED !in current) { "Не удалось восстановить приостановленные правила" }
            val rules = userRules(fresh)
            current["rules"] = if (subscriptionUrl(existing) != null) subscriptionRules(rules) else rules
        }
        return yaml.dump(current)
    }

    /**
     * Adds (or updates) the app-managed subscription: an HTTP proxy-provider that Mihomo refreshes
     * itself, SUB-BEST (url-test over the servers picked by the router-side benchmark, via `filter`),
     * SUB-ALL (url-test over the whole subscription), the hidden SUB-BENCH selector and a loopback
     * listener used only to measure each server. PROXY gets SUB-BEST and SUB-ALL as its first members.
     */
    fun enableSubscription(raw: String, url: String, secondUrl: String = "", useDat: Boolean = false): String {
        val urls = subscriptionUrls(url, secondUrl)
        val managed = SubscriptionNames.providers(urls.size == 2)
        val config = document(raw)
        val groups = maps(config["proxy-groups"])
        val proxyNames = maps(config["proxies"]).map { name(it) }.toSet()
        groups.filter { name(it) in SubscriptionNames.GROUPS && !isManagedGroup(it) }.firstOrNull()?.let {
            throw IllegalArgumentException("В конфиге уже есть группа ${name(it)}. Переименуйте её, чтобы подключить подписку")
        }
        SubscriptionNames.GROUPS.firstOrNull { it in proxyNames }?.let {
            throw IllegalArgumentException("В конфиге уже есть сервер с именем $it. Переименуйте его, чтобы подключить подписку")
        }

        require(config["proxy-providers"] == null || config["proxy-providers"] is Map<*, *>) {
            "Некорректный список провайдеров Mihomo"
        }
        val providers = LinkedHashMap<String, Any?>()
        (config["proxy-providers"] as? Map<*, *>)?.forEach { (k, v) -> providers[k.toString()] = v }
        val hadSecond = ownsSecond(config)
        require(urls.size == 1 || hadSecond || SubscriptionNames.SECOND !in providers) {
            "Имя xk-sub-2 уже занято другим провайдером"
        }
        val old = SubscriptionNames.providers(hadSecond).map { providers[it] as? Map<*, *> }
        val sameSource = old.map { it?.get("url") } == urls
        if (hadSecond) providers.remove(SubscriptionNames.SECOND)
        urls.forEachIndexed { i, link ->
            // A cache follows its exact URL, even if the first slot is removed.
            val path = old.firstOrNull { it?.get("url") == link }?.get("path") as? String
                ?: "./providers/xk-sub-${sha256Hex(link).take(24)}.yaml"
            val item = linkedMapOf<String, Any?>(
                "type" to "http", "url" to link, "proxy" to "DIRECT", "path" to path,
                "interval" to 86400,
                "health-check" to linkedMapOf(
                    "enable" to true, "url" to SubscriptionNames.TEST_URL, "interval" to 600,
                    "timeout" to 5000, "lazy" to false
                )
            )
            if (urls.size == 2) item["override"] = mapOf("additional-prefix" to "[${i + 1}] ")
            val existing = old.firstOrNull { it?.get("url") == link }?.get("exclude-filter") as? String
            if (existing != null) item["exclude-filter"] = existing
            else if (old.all { RussianNodes.enabled(it?.get("exclude-filter") as? String ?: "") })
                item["exclude-filter"] = RussianNodes.PATTERN
            providers[managed[i]] = item
        }
        config["proxy-providers"] = providers

        val existingListeners = maps(config["listeners"])
        require(existingListeners.none { it["name"] == SubscriptionNames.LISTENER &&
            ((it["port"] as? Number)?.toInt() != SubscriptionNames.BENCH_PORT || it["listen"] != "127.0.0.1") }) {
            "Имя порта проверки уже занято в конфигурации Mihomo"
        }
        val listeners = existingListeners.filter { it["name"] != SubscriptionNames.LISTENER }
        require(listeners.none { (it["port"] as? Number)?.toInt() == SubscriptionNames.BENCH_PORT }) {
            "Порт ${SubscriptionNames.BENCH_PORT} уже занят другим listener в конфиге Mihomo"
        }
        config["listeners"] = listeners + linkedMapOf(
            "name" to SubscriptionNames.LISTENER,
            "type" to "mixed",
            "port" to SubscriptionNames.BENCH_PORT,
            "listen" to "127.0.0.1",
            "udp" to false
        )

        val oldBest = groups.firstOrNull { name(it) == SubscriptionNames.BEST }
        val best = linkedMapOf<String, Any?>(
            "name" to SubscriptionNames.BEST,
            "type" to "url-test",
            "use" to managed,
            "url" to SubscriptionNames.TEST_URL,
            "interval" to 300,
            "tolerance" to 50,
            "lazy" to false
        )
        // Keep the filter picked by the last benchmark when the settings are re-applied.
        if (sameSource) (oldBest?.get("filter") as? String)?.takeIf { it.isNotBlank() }?.let { best["filter"] = it }
        val all = linkedMapOf<String, Any?>(
            "name" to SubscriptionNames.ALL,
            "type" to "url-test",
            "use" to managed,
            "url" to SubscriptionNames.TEST_URL,
            "interval" to 600,
            "tolerance" to 50,
            "lazy" to false
        )
        val geo = linkedMapOf<String, Any?>(
            "name" to SubscriptionNames.GEO,
            "type" to "url-test",
            "use" to managed,
            "url" to SubscriptionNames.TEST_URL,
            "interval" to 300,
            "tolerance" to 50,
            "lazy" to false
        )
        if (sameSource) (groups.firstOrNull { name(it) == SubscriptionNames.GEO }?.get("filter") as? String)
            ?.takeIf { it.isNotBlank() }?.let { geo["filter"] = it }
        val bench = linkedMapOf<String, Any?>(
            "name" to SubscriptionNames.BENCH,
            "type" to "select",
            "use" to managed,
            "hidden" to true
        )

        val front = listOf(SubscriptionNames.BEST, SubscriptionNames.ALL)
        val kept = groups.filter { name(it) !in SubscriptionNames.GROUPS }
        val updated = if (kept.any { name(it) == "PROXY" }) {
            kept.map { group ->
                if (name(group) != "PROXY") group
                else group.toMutableMap().apply {
                    val members = (group["proxies"] as? List<*>).orEmpty().filterNot { it in front }
                    put("proxies", front + members)
                }
            }
        } else {
            listOf(linkedMapOf<String, Any?>("name" to "PROXY", "type" to "select", "proxies" to front)) + kept
        }
        config["proxy-groups"] = updated + listOf(best, all, geo, bench)

        val rules = userRules(config)
        if (rules.isEmpty() && useDat) config.putIfAbsent("geodata-mode", true)
        config["rules"] = subscriptionRules(rules.ifEmpty { MihomoRouting.standard() })
        return yaml.dump(config)
    }

    /** Removes everything [enableSubscription] added. Groups left without servers are rejected. */
    fun disableSubscription(raw: String): String {
        val config = document(raw)
        (config["proxy-providers"] as? Map<*, *>)?.let { providers ->
            val rest = providers.filterKeys { it !in SubscriptionNames.providers(ownsSecond(config)) }
            if (rest.isEmpty()) config.remove("proxy-providers") else config["proxy-providers"] = rest
        }
        maps(config["listeners"]).filter { it["name"] != SubscriptionNames.LISTENER }.let {
            if (it.isEmpty()) config.remove("listeners") else config["listeners"] = it
        }
        val groups = maps(config["proxy-groups"]).filter { name(it) !in SubscriptionNames.GROUPS }.map { group ->
            val members = group["proxies"] as? List<*> ?: return@map group
            group.toMutableMap().apply { put("proxies", members.filterNot { it in SubscriptionNames.GROUPS }) }
        }
        groups.forEach { group ->
            val members = (group["proxies"] as? List<*>).orEmpty()
            val dynamic = (group["use"] as? List<*>)?.isNotEmpty() == true ||
                group["include-all"] == true || group["include-all-proxies"] == true
            require(members.isNotEmpty() || dynamic) {
                "После отключения подписки в группе ${name(group)} не останется серверов. Сначала добавьте серверы вручную"
            }
        }
        config["proxy-groups"] = groups
        (config["rules"] as? List<*>)?.let { rules ->
            config["rules"] = rules.filterNot { SubscriptionNames.isManagedRule(it) }
        }
        return yaml.dump(config)
    }

    /**
     * Re-adds the app-managed subscription (URL and the benchmark's SUB-BEST filter) from [oldRaw]
     * to a freshly generated [newRaw]. Without this, "Собрать конфиг Mihomo" silently dropped it.
     */
    fun carrySubscription(oldRaw: String, newRaw: String): String {
        val old = runCatching { document(oldRaw) }.getOrNull() ?: return newRaw
        val url = runCatching { subscriptionUrl(oldRaw) }.getOrNull() ?: return newRaw
        val filters = maps(old["proxy-groups"])
            .filter { name(it) in SubscriptionNames.GROUPS && (it["filter"] as? String)?.isNotBlank() == true }
            .associate { name(it) to it["filter"] }
        val withSub = document(enableSubscription(newRaw, url, secondSubscriptionUrl(oldRaw).orEmpty()))
        withSub["proxy-groups"] = maps(withSub["proxy-groups"]).map { group ->
            filters[name(group)]?.let { f -> group.toMutableMap().apply { put("filter", f) } } ?: group
        }
        withSub["proxy-providers"] = map(withSub["proxy-providers"]).mapValues { (key, provider) ->
            val previous = (old["proxy-providers"] as? Map<*, *>)?.get(key) as? Map<*, *>
            val filter = previous?.get("exclude-filter") as? String
            if (key in SubscriptionNames.providers(ownsSecond(old)) && filter != null)
                map(provider) + ("exclude-filter" to filter) else provider
        }
        return yaml.dump(withSub)
    }

    private fun isManagedGroup(group: Map<String, Any?>): Boolean =
        (group["use"] as? List<*>)?.contains(SubscriptionNames.PROVIDER) == true

    fun proxyNames(raw: String): Set<String> = maps(document(raw)["proxies"])
        .filter { it["type"] !in setOf("direct", "reject", "dns", "pass") }.map { name(it) }.toSet()

    fun removeProxies(raw: String, names: Set<String>): String {
        val config = document(raw)
        val removable = proxyNames(raw)
        require(names.isNotEmpty() && removable.containsAll(names)) {
            "Можно удалить только серверы из текущего конфига. Серверы подписок изменяются в подписке"
        }
        val remaining = maps(config["proxies"]).filter { name(it) !in names }
        // With an app-managed subscription the servers can all come from it, so its group may
        // replace the deleted nodes.
        val hasSubscription = maps(config["proxy-groups"]).any { name(it) == SubscriptionNames.BEST && isManagedGroup(it) }
        val fallback = remaining.firstOrNull { name(it) in removable }?.let { name(it) }
            ?: SubscriptionNames.BEST.takeIf { hasSubscription }
        require(fallback != null) { "Оставьте хотя бы один сервер Mihomo" }
        remaining.forEach { proxy ->
            require(proxy["dialer-proxy"] !in names) {
                "${name(proxy)} использует удаляемый сервер как dialer-proxy. Удалите их вместе"
            }
        }
        config["proxies"] = remaining
        config["proxy-groups"] = maps(config["proxy-groups"]).map { group ->
            val members = group["proxies"] as? List<*> ?: return@map group
            if (members.none { it in names }) return@map group
            val kept = members.filterNot { it in names }
            val dynamic = (group["use"] as? List<*>)?.isNotEmpty() == true ||
                group["include-all"] == true || group["include-all-proxies"] == true
            group.toMutableMap().apply {
                put("proxies", if (kept.isEmpty() && !dynamic) listOf(fallback) else kept)
            }
        }
        fun rewriteRule(value: Any?): Any? {
            if (value !is String) return value
            val parts = value.split(',').toMutableList()
            var target = parts.lastIndex
            while (target > 0 && parts[target].trim() in setOf("no-resolve", "src", "dst")) target--
            if (target > 0 && parts[target].trim() in names) parts[target] = fallback
            return parts.joinToString(",")
        }
        (config["rules"] as? List<*>)?.let { rules -> config["rules"] = rules.map { rewriteRule(it) } }
        (config["sub-rules"] as? Map<*, *>)?.let { subRules ->
            config["sub-rules"] = subRules.mapValues { (_, rules) ->
                (rules as? List<*>)?.map { rewriteRule(it) } ?: rules
            }
        }
        // These fields may refer to a concrete node, outside the ordinary routing rules.
        for (key in listOf("proxy-providers", "rule-providers")) {
            (config[key] as? Map<*, *>)?.let { providers ->
                config[key] = providers.mapValues { (_, provider) ->
                    if (provider is Map<*, *> && provider["proxy"] in names) {
                        provider.toMutableMap().apply { put("proxy", fallback) }
                    } else provider
                }
            }
        }
        return yaml.dump(config)
    }

    fun addVless(raw: String, links: List<String>, customName: String, targetGroups: List<String>): String {
        require(links.isNotEmpty()) { "Вставьте хотя бы одну VLESS-ссылку" }
        val config = document(raw)
        val proxies = maps(config["proxies"]).toMutableList()
        val groups = maps(config["proxy-groups"])
        require(targetGroups.isNotEmpty() && targetGroups.all { it in groups(raw) }) {
            "Выберите группу Mihomo для новых серверов"
        }
        val usedNames = (proxies.map { name(it) } + groups.map { name(it) } +
            listOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE", "GLOBAL")).toMutableSet()
        val builder = MihomoConfigBuilder()
        val newNames = links.map { link ->
            val explicitName = customName.trim().takeIf { links.size == 1 }.orEmpty()
            val proxy = maps(yaml.load<Any>(builder.fromVless(link.trim(), explicitName))).single().toMutableMap()
            val base = name(proxy)
            require(explicitName.isEmpty() || base !in usedNames) { "Имя $base уже занято" }
            var unique = base
            var suffix = 2
            while (unique in usedNames) unique = "$base-${suffix++}"
            usedNames += unique
            proxy["name"] = unique
            proxies += proxy
            unique
        }
        config["proxies"] = proxies
        config["proxy-groups"] = groups.map { group ->
            if (name(group) !in targetGroups || group["include-all"] == true || group["include-all-proxies"] == true) {
                group
            } else {
                group.toMutableMap().apply {
                    val members = group["proxies"] as? List<*> ?: emptyList<Any>()
                    put("proxies", (members + newNames).distinct())
                }
            }
        }
        return yaml.dump(config)
    }

    // Keep the exception as one identifiable rule. A user's individual DIRECT rules
    // must survive switching Zona on and off, even when they cover the same host.
    private val zonaDomains = XrayConfigRemote.ZONA_DOMAINS.map { "DOMAIN-SUFFIX,${it.removePrefix("domain:")}" }
    private val zonaIps = XrayConfigRemote.ZONA_IPS.map { "IP-CIDR,$it" }
    private val zonaRule = (zonaDomains + zonaIps.map { "$it,no-resolve" })
        .joinToString(",", "OR,(", "),DIRECT") { "($it)" }
    private val legacyZona = zonaDomains.map { "$it,DIRECT" } + zonaIps.map { "$it,DIRECT,no-resolve" }

    private fun routingRules(config: Map<String, Any?>): List<String> {
        val rules = config["rules"]
        require(rules is List<*> && rules.isNotEmpty()) { "В конфигурации Mihomo нет правил маршрутизации" }
        return rules.map { requireNotNull(it as? String) { "Некорректное правило Mihomo" } }
    }

    fun routingConfig(raw: String, base: RoutingConfig): RoutingConfig {
        val config = document(raw)
        val rules = MihomoRouting.effective(config)
        val legacy = rules.containsAll(legacyZona)
        return MihomoRouting.read(config, base, zonaRule in rules || legacy, if (legacy) legacyZona else emptyList())
    }

    fun editRouting(raw: String, before: RoutingConfig, next: RoutingConfig, useDat: Boolean = false): String {
        require(routingConfig(raw, RoutingConfig(quicBlocked = before.quicBlocked)) == before) {
            "Маршруты изменились. Обновите экран"
        }
        if (before.zonaDirect != next.zonaDirect) return setZonaDirect(raw, next.zonaDirect)
        val config = document(raw)
        val groups = maps(config["proxy-groups"])
        require(next.preset == RoutingPreset.ALL_DIRECT || groups.any { name(it) == "PROXY" }) {
            "Для маршрутизации нужна группа PROXY"
        }
        val subscribed = groups.any { name(it) == SubscriptionNames.GEO && isManagedGroup(it) }
        MihomoRouting.edit(config, before, next, subscribed)
        if (useDat) config.putIfAbsent("geodata-mode", true)
        return yaml.dump(config)
    }

    fun useDat(raw: String): String = yaml.dump(document(raw).apply { putIfAbsent("geodata-mode", true) })

    fun geoMode(raw: String): Boolean? = document(raw)["geodata-mode"] as? Boolean

    fun setZonaDirect(raw: String, enabled: Boolean): String {
        val config = document(raw)
        val rules = routingRules(config).toMutableList()
        val legacy = rules.containsAll(legacyZona)
        if (enabled == (zonaRule in rules || legacy)) return raw
        if (enabled) {
            require(rules.last().trim() != "MATCH,DIRECT") { "Включён режим «Всё напрямую». Обновите экран" }
            // Keep the benchmark listener and per-device policies ahead of Zona.
            val index = rules.indexOfFirst { it != SubscriptionNames.BENCH_RULE &&
                !it.startsWith("SRC-IP-CIDR,") && !it.startsWith("SRC-IP-CIDR6,") }
            rules.add(if (index < 0) rules.size else index, zonaRule)
        } else {
            rules.removeAll { it == zonaRule }
            if (legacy) legacyZona.forEach { rules.remove(it) }
        }
        config["rules"] = rules
        return yaml.dump(config)
    }

    fun replaceRules(raw: String, rules: List<String>): String {
        val config = document(raw)
        config.remove(MihomoRouting.PAUSED)
        require(rules.none { it.endsWith(",PROXY") } || maps(config["proxy-groups"]).any { name(it) == "PROXY" }) {
            "Для пресетов маршрутизации нужна группа Mihomo с именем PROXY"
        }
        val subscribed = maps(config["proxy-groups"]).any {
            name(it) == SubscriptionNames.GEO && isManagedGroup(it)
        }
        val clean = rules.filterNot { SubscriptionNames.isManagedRule(it) }
        config["rules"] = if (subscribed) subscriptionRules(clean) else {
            val bench = (config["rules"] as? List<*>).orEmpty().filter { it == SubscriptionNames.BENCH_RULE }
            bench + clean
        }
        return yaml.dump(config)
    }

    private fun subscriptionRules(rules: List<*>): List<Any?> {
        val bench = listOf(SubscriptionNames.BENCH_RULE)
        // Reconstruct GEO rules from the subscription on the next preset change; do not
        // keep an active geo override while the user explicitly asks for all-direct.
        if (rules.lastOrNull()?.toString()?.trim() == "MATCH,DIRECT") return bench + rules
        val (direct, rest) = rules.partition { rule ->
            val parts = rule.toString().split(',').map { it.trim() }
            val target = parts.dropLastWhile { it in setOf("no-resolve", "src", "dst") }.lastOrNull()
            target == "DIRECT" && parts.firstOrNull() in setOf(
                "SRC-IP-CIDR", "SRC-IP-CIDR6", "IP-CIDR", "IP-CIDR6",
                "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX", "AND"
            ) && !(parts.firstOrNull() == "DOMAIN-SUFFIX" && parts.getOrNull(1) in setOf("ru", "su", "рф", "xn--p1ai"))
        }
        // Explicit direct routes beat geo-service defaults; broad RU GEOIP/GEOSITE
        // defaults still follow GEO, otherwise the geo-block workaround is ineffective.
        return bench + direct + SubscriptionNames.GEO_RULES + rest
    }

    private fun document(raw: String): MutableMap<String, Any?> =
        map(yaml.load<Any>(raw)).toMutableMap().apply {
            // Stock XKeen uses an unquoted off. SnakeYAML (YAML 1.1) reads it as
            // false, but Mihomo requires a mode string. Keep real flags boolean.
            if (this["find-process-mode"] == false) this["find-process-mode"] = "off"
        }

    private fun maps(value: Any?): List<Map<String, Any?>> {
        if (value == null) return emptyList()
        require(value is List<*>) { "Ожидался список в конфиге Mihomo" }
        return value.map { map(it) }
    }

    private fun map(value: Any?): Map<String, Any?> {
        require(value is Map<*, *> && value.keys.all { it is String }) { "Некорректная структура YAML Mihomo" }
        return value.entries.associate { it.key as String to it.value }
    }

    private fun name(value: Map<String, Any?>): String = (value["name"] as? String)
        ?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("У сервера или группы Mihomo отсутствует имя")
}
