package com.xkeen.mac

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.xkeen.android.domain.model.RouterProfile
import kotlinx.serialization.json.*

/** Profiles and credentials are one Keychain record. No temporary files or command arguments. */
internal interface Vault {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

private interface Security : Library {
    fun SecKeychainFindGenericPassword(chain: Pointer?, sl: Int, service: ByteArray,
        al: Int, account: ByteArray, length: IntByReference?, data: PointerByReference?, item: PointerByReference?): Int
    fun SecKeychainAddGenericPassword(chain: Pointer?, sl: Int, service: ByteArray, al: Int,
        account: ByteArray, length: Int, data: ByteArray, result: Pointer?): Int
    fun SecKeychainItemModifyAttributesAndData(item: Pointer, attr: Pointer?, length: Int, data: ByteArray): Int
    fun SecKeychainItemFreeContent(attr: Pointer?, data: Pointer): Int
}
private interface CF : Library { fun CFRelease(ref: Pointer) }

internal class Keychain(serviceId: String = "com.xkeen.mac") : Vault {
    private val security = Native.load("Security", Security::class.java)
    private val cf = Native.load("CoreFoundation", CF::class.java)
    private val service = serviceId.toByteArray()
    private val account = "routers-v1".toByteArray()
    private val missing = -25300
    private fun checked(code: Int) = check(code == 0) { "Связка ключей macOS недоступна ($code). Проверьте разрешение для XKeen." }
    override fun read(): ByteArray? {
        val size = IntByReference()
        val data = PointerByReference()
        val code = security.SecKeychainFindGenericPassword(null, service.size, service, account.size, account, size, data, null)
        if (code == missing) return null
        checked(code)
        return try { data.value.getByteArray(0, size.value) }
        finally { security.SecKeychainItemFreeContent(null, data.value) }
    }
    override fun write(bytes: ByteArray) {
        val item = PointerByReference()
        val code = security.SecKeychainFindGenericPassword(null, service.size, service, account.size, account, null, null, item)
        if (code == missing) {
            checked(security.SecKeychainAddGenericPassword(null, service.size, service, account.size, account, bytes.size, bytes, null))
        } else {
            checked(code)
            try { checked(security.SecKeychainItemModifyAttributesAndData(item.value, null, bytes.size, bytes)) }
            finally { cf.CFRelease(item.value) }
        }
    }
}

internal class Profiles(private val vault: Vault) {
    // null identifies a pre-1.11.11 profile. An empty value means a fresh profile
    // that must never inherit trust from the old host-only file.
    private data class Record(val profile: RouterProfile, val fingerprint: String?)

    private fun records(): List<Record> {
        val bytes = vault.read() ?: return emptyList()
        return try {
            val list = Json.parseToJsonElement(bytes.decodeToString()).jsonArray.map { value ->
                val obj = value.jsonObject
                fun str(k: String) = obj.getValue(k).jsonPrimitive.content
                val p = RouterProfile(str("id").toLong(), str("alias"), str("host"), str("username"), str("password"), str("port").toInt())
                Record(p, obj["sshFingerprint"]?.jsonPrimitive?.content)
            }
            require(list.distinctBy { it.profile.id }.size == list.size)
            // A host file cannot identify the owner among multiple legacy profiles.
            val counts = list.filter { it.fingerprint == null }.groupingBy { it.profile.endpoint() }.eachCount()
            list.map { record ->
                if (record.fingerprint == null && counts[record.profile.endpoint()] != 1)
                    record.copy(fingerprint = "") else record
            }
        } catch (_: Exception) {
            error("Не удалось прочитать профили. Сохранённые данные оставлены без изменений.")
        } finally { bytes.fill(0) }
    }

    private fun RouterProfile.endpoint() = host.lowercase() to port

    @Synchronized fun read(): List<RouterProfile> = records().map { it.profile }

    @Synchronized fun save(profiles: List<RouterProfile>) {
        require(profiles.distinctBy { it.id }.size == profiles.size)
        val old = records().associateBy { it.profile.id }
        write(profiles.map { profile ->
            val previous = old[profile.id]
            when {
                previous == null -> Record(profile, "")
                previous.fingerprint == null && previous.profile.endpoint() != profile.endpoint() -> Record(profile, "")
                else -> previous.copy(profile = profile)
            }
        })
    }

    private fun List<Record>.current(profile: RouterProfile): Record =
        singleOrNull { it.profile == profile } ?: error("Профиль изменён или удалён. Выберите роутер заново.")

    @Synchronized fun fingerprint(profile: RouterProfile): String? = records().current(profile).fingerprint

    // Re-read after the confirmation dialog so a stale attempt cannot undo edits or a deletion.
    @Synchronized fun bind(profile: RouterProfile, fingerprint: String) {
        require(fingerprint.isNotBlank())
        val list = records()
        val current = list.current(profile)
        if (current.fingerprint == fingerprint) return
        check(current.fingerprint.isNullOrEmpty()) { "Профиль уже привязан к другому SSH-ключу." }
        write(list.map { if (it == current) it.copy(fingerprint = fingerprint) else it })
    }

    @Synchronized fun bindVerified(profile: RouterProfile, mismatch: KeyMismatch, proof: String) {
        require(profile.id == mismatch.profileId && mismatch.matches(proof)) {
            "Отпечаток не совпадает. Привязка сохранена без изменений."
        }
        val list = records()
        val current = list.current(profile)
        val previous = if (mismatch.legacy) null else mismatch.expected
        check(current.fingerprint == previous) { "Ключ профиля уже изменился. Подключитесь заново." }
        write(list.map { if (it == current) it.copy(fingerprint = mismatch.received) else it })
    }

    private fun write(records: List<Record>) {
        val bytes = buildJsonArray {
            for (record in records) addJsonObject {
                val p = record.profile
                put("id", p.id); put("alias", p.alias); put("host", p.host)
                put("username", p.username); put("password", p.password); put("port", p.port)
                record.fingerprint?.let { put("sshFingerprint", it) }
            }
        }.toString().toByteArray()
        try { vault.write(bytes) } finally { bytes.fill(0) }
    }
}
