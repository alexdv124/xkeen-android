package com.xkeen.mac

import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import org.jetbrains.skia.Image
import androidx.compose.ui.test.junit4.createComposeRule
import com.jcraft.jsch.HostKeyRepository
import com.xkeen.android.data.ssh.checkShell
import com.xkeen.android.data.ssh.sha256Hex
import com.xkeen.android.data.remote.*
import com.xkeen.android.domain.model.RouterProfile
import com.xkeen.android.ui.proxies.SubscriptionCard
import com.xkeen.android.ui.proxies.SubscriptionDialog
import kotlinx.coroutines.*
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.command.AbstractCommandSupport
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files

private class MemoryVault : Vault {
    private var saved: ByteArray? = null
    override fun write(bytes: ByteArray) { saved = bytes.copyOf() }
    override fun read() = saved?.copyOf()
}

class DesktopTest {
    @get:Rule val ui = createComposeRule()

    private fun snapshot(name: String) {
        val bitmap = ui.onRoot().captureToImage().asSkiaBitmap()
        val file = java.io.File("../mac/build/$name.png")
        Image.makeFromBitmap(bitmap).use { file.writeBytes(it.encodeToData()!!.bytes) }
    }

    @Test fun geoUpdateRequiresConfirmationAndOpensLastLogWithoutWriting() {
        val stub = object : com.xkeen.android.data.ssh.SshConnection {
            override suspend fun exec(cmd: String, timeout: Int): com.xkeen.android.data.ssh.SshResult {
                assertEquals(GeoUpdates.statusCommand(), cmd)
                return com.xkeen.android.data.ssh.SshResult(
                    "XK_GEO update done\nupdate stock log\nupdate Xray OK\nXK_END\n", "", 0)
            }
            override suspend fun readFile(path: String): String = error("unexpected read")
            override suspend fun writeFileB64(path: String, content: String) = error("unexpected write")
        }
        ui.setContent {
            com.xkeen.android.ui.routing.GeoUpdateCard(stub, com.xkeen.android.domain.model.ProxyCore.XRAY, false) {}
        }
        ui.onNodeWithText("Синхронизировать базы Mihomo").assertDoesNotExist()
        ui.onNodeWithText("Обновить базы XKeen").assertIsEnabled().performClick()
        ui.onNodeWithText("Отмена").performClick()
        ui.onNodeWithText("Журнал XKeen").performClick()
        ui.onNodeWithText("stock log", substring = true).assertExists()
        ui.onNodeWithText("Закрыть").performClick()
    }

    @Test fun keyReviewOnlyAcceptsVerifiedFingerprint() {
        val profile = RouterProfile(7,"Test","127.0.0.1","fixture","dummy",22)
        val pin = "SHA256:" + "x".repeat(43)
        val conflict = KeyMismatch(7, "SHA256:previous",pin,true,"ssh-ed25519","Test")
        var accepted = ""
        var cancelled = false
        ui.setContent { KeyReview(profile, conflict, false, { cancelled = true }, { accepted = it }) }
        val button = ui.onNodeWithText("Привязать и подключиться")
        button.assertIsNotEnabled()
        ui.onNodeWithText("Раньше для этого адреса").assertExists()
        ui.onNode(hasSetTextAction()).performTextReplacement("SHA256:previous")
        button.assertIsNotEnabled()
        ui.onNodeWithText("Отмена").performClick()
        ui.runOnIdle { assertTrue(cancelled); assertEquals("",accepted) }
        ui.onNode(hasSetTextAction()).performTextReplacement(pin)
        button.assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(pin, accepted) }
    }

    @Test fun addRejectDuplicateAndPromoteSecond() {
        val first = "https://one.test/key"
        val second = "https://two.test/key"
        var result = emptyList<String>()
        ui.setContent {
            SubscriptionDialog(true, first, "", false, SubscriptionSettings(2,"03:10"), true, {}) { a,b,s ->
                result = listOf(a,b,s.dailyTime)
            }
        }
        ui.onNodeWithText("Добавить вторую подписку").performClick()
        ui.onNodeWithText("Сохранить").assertIsNotEnabled()
        ui.onNodeWithText("Добавить вторую подписку").assertDoesNotExist()
        val field = ui.onAllNodes(hasSetTextAction())[1]
        field.performTextReplacement(first)
        ui.onNodeWithText("Такая ссылка уже есть").assertExists()
        ui.onNodeWithText("Сохранить").assertIsNotEnabled()
        field.performTextReplacement(second)
        ui.onNodeWithText("Сохранить").performClick()
        ui.runOnIdle { assertEquals(listOf(first,second,"03:10"), result) }
        ui.onNodeWithText("Убрать первую").performClick()
        ui.onNodeWithText("Сохранить").performClick()
        ui.runOnIdle { assertEquals(listOf(second,"","03:10"), result) }
    }

    @Test fun russiaButtonPreviewsAndRequiresConfirmation() {
        val status = SubscriptionStatus(enabled = true, url = "https://one.test/sub", secondUrl = "https://two.test/sub",
            providerNames = listOf("[1] RU-01", "[1] Peru", "[2] Brussels"))
        var applied: SubscriptionStatus? = null
        ui.setContent {
            SubscriptionCard(status = status, busy = false, onConnect = {}, onSettings = {}, onAddSecond = {},
                onRefresh = {}, onRebench = {}, onGeo = {}, onDisable = {}, onRussiaFilter = { applied = it })
        }
        ui.onNodeWithText("Исключить серверы России").performClick()
        ui.onNodeWithText("Будет исключено 1 из 3").assertExists()
        ui.onNodeWithText("[1] RU-01").assertExists()
        ui.onNodeWithText("Отмена").performClick()
        ui.runOnIdle { assertNull(applied) }
        ui.onNodeWithText("Исключить серверы России").performClick()
        ui.onNodeWithText("Исключить").performClick()
        ui.runOnIdle { assertEquals(status, applied) }
    }

    @Test fun addingSecondSubscriptionProtectsFirst() {
        val first = "https://one.test/private"
        val second = "https://two.test/new"
        var saved = emptyList<String>()
        ui.setContent {
            SubscriptionDialog(false, first, "", true, SubscriptionSettings(), true, {}) { a,b,_ ->
                saved = listOf(a,b)
            }
        }
        ui.onNodeWithText("Убрать первую").assertDoesNotExist()
        ui.onNodeWithText("/private", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Сохранить").assertIsNotEnabled()
        ui.onNodeWithText("Подписка 2").performTextReplacement(second)
        ui.onNodeWithText("Сохранить").performClick()
        ui.runOnIdle { assertEquals(listOf(first, second), saved) }
    }

    @Test fun initialWindowAndProfileDialog() {
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val state = DesktopState(scope, Profiles(MemoryVault()))
        try {
            ui.setContent { Desktop(state) }
            ui.runOnIdle { state.read() }
            ui.waitUntil(5000) { state.ready }
            snapshot("welcome")
            ui.onNodeWithText("Добавить роутер").performClick()
            ui.onNodeWithText("Сохранить").assertIsNotEnabled()
            ui.onNodeWithText("Отмена").performClick()
            ui.onNodeWithText("Настройки").performClick()
            ui.onNodeWithText("Ядро прокси").assertExists()
            ui.onNodeWithText("Подготовить флешку на роутере").performClick()
            ui.onNodeWithText("Проверить комплект").assertIsNotEnabled()
            ui.onNodeWithText("Только Zapret2").performClick()
            ui.onNodeWithText("Проверить комплект").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithText("К подключению").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("К подключению").assertIsNotEnabled()
            ui.onNodeWithText("Hopper 4G+ NC-2312").performClick()
            ui.onNodeWithText("через SIM-карту", substring = true).assertExists()
            ui.onNodeWithText("К подключению").assertIsNotEnabled()
            ui.onNodeWithText("Hopper DSL NC-3611").performClick()
            ui.onNodeWithText("через SIM-карту", substring = true).assertDoesNotExist()
            ui.onNodeWithText("Закрыть").performClick()
        } finally { scope.cancel() }
    }

    @Test fun loopbackLoginAndFiveSections() {
        val folder = Files.createTempDirectory("xk-hosts")
        var approvals = 0
        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val profiles = Profiles(MemoryVault())
        val state = DesktopState(scope, profiles, Trust(folder) { _, _ -> approvals++; true })
        val ssh = SshServer.setUpDefaultServer()
        ssh.host = "127.0.0.1"
        ssh.port = 0
        ssh.keyPairProvider = SimpleGeneratorHostKeyProvider()
        ssh.setPasswordAuthenticator { user, password, _ -> user == "fixture" && password == "test-only" }
        val boot = java.util.concurrent.atomic.AtomicBoolean(false)
        ssh.setCommandFactory { _, cmd ->
            object : AbstractCommandSupport(cmd, null) {
                override fun run() {
                    val answer = when {
                        cmd == "echo xkeen-ok" -> "xkeen-ok"
                        cmd.contains("start_auto") -> if (boot.get()) "on" else "off"
                        cmd == "xkeen -auto on" -> { boot.set(true); "" }
                        cmd.startsWith("V=/opt/sbin") -> "XKEEN_CUR=2.2\nXKEEN_NEW=2.2\nAUTO=1"
                        cmd.startsWith("xkeen -status") -> "xray"
                        cmd.contains("pidof xray") -> "12 16384"
                        cmd.startsWith("cat ") -> XRAY_CONFIGS.entries.firstOrNull { it.key in cmd }?.value ?: "{}"
                        cmd.endsWith("subscription.py' status") ->
                            """{"enabled":true,"url":"https://first.test/private","secondUrl":"https://second.test/key"}"""
                        else -> ""
                    }
                    outputStream.write(answer.toByteArray())
                    outputStream.flush()
                    onExit(0)
                }
            }
        }
        try {
            ssh.start()
            val router = RouterProfile(1L, "Локальный тест", ssh.host, "fixture", "test-only", ssh.port)
            profiles.save(listOf(router))
            assertEquals(router, profiles.read().single())
            ui.setContent { Desktop(state) }
            ui.runOnIdle { state.read() }
            ui.waitUntil(5000) { state.ready }
            withBrokenSocks(ssh.port) {
                ui.onNodeWithText(router.alias).performClick()
                ui.waitUntil(15000) { !state.connecting }
                assertNotNull(state.message, state.client)
            }
            assertEquals(1, approvals)
            ui.waitUntil(15000) { ui.onAllNodesWithText("Выключен.", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.onNode(isToggleable()).assertIsEnabled().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            ui.waitUntil(10000) { boot.get() }
            ui.waitUntil(10000) { ui.onAllNodesWithText("Включён.", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(10000) {
                ui.onAllNodesWithText("Не удалось определить установленную версию").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("не установлен").assertDoesNotExist()
            assertTrue(boot.get())
            ui.onNode(hasText("Серверы") and isSelectable()).performClick()
            ui.waitUntil(15000) { ui.onAllNodesWithText("Подписки · 2 из 2").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("[1] first.test").assertExists()
            ui.onNodeWithText("[2] second.test").assertExists()
            ui.onNodeWithText("/private", substring = true).assertDoesNotExist()
            snapshot("servers")
            ui.onNodeWithText("Роутинг").performClick()
            ui.onNodeWithText("Режим маршрутизации").assertExists()
            ui.onNodeWithText("Логи").performClick()
            ui.onNodeWithText("Access").assertExists()
            ui.onNodeWithText("Настройки").performClick()
            ui.onNodeWithText("Ядро прокси").assertExists()
            ui.onNodeWithText("Отключиться").performClick()
            ui.runOnIdle { assertNull(state.client) }
        } finally {
            state.disconnect()
            scope.cancel()
            ssh.stop(true)
            folder.toFile().deleteRecursively()
        }
    }
}

class TrustTest {
    @Test fun missingKeychainRecordIsEmpty() {
        assertNull(Keychain("com.xkeen.mac.test." + java.util.UUID.randomUUID()).read())
    }

    @Test fun rejectsUnapprovedAndChangedKeys() {
        val path = Files.createTempDirectory("xk-pins")
        try {
            val key = byteArrayOf(1,2,3)
            val host = "fixture"
            val profiles = Profiles(MemoryVault())
            val p = RouterProfile(1L, "Test", host, "fixture", "test")
            profiles.save(listOf(p))
            val deny = Trust(path) { _, _ -> false }.forProfile(p,profiles)
            assertThrows(IllegalStateException::class.java) { deny.check(host,key) }
            assertEquals(HostKeyRepository.OK, Trust(path) { _, _ -> true }.forProfile(p,profiles).check(host,key))
            assertEquals(HostKeyRepository.OK, deny.check(host,key))
            assertThrows(IllegalStateException::class.java) { deny.check(host,byteArrayOf(2)) }
        } finally { path.toFile().deleteRecursively() }
    }

    @Test fun profilesAtTheSameAddressKeepSeparateKeysAfterRestartAndRename() {
        val path = Files.createTempDirectory("xk-pins")
        try {
            val vault = MemoryVault()
            val store = Profiles(vault)
            val home = RouterProfile(1, "Дом", "127.0.0.1", "fixture", "one", 222)
            val other = home.copy(id=2, alias="Друг", password="two")
            val host = "[127.0.0.1]:222"
            val approvals = mutableListOf<String>()
            val trust = Trust(path) { label, _ -> approvals.add(label); true }
            store.save(listOf(home,other))
            val a = byteArrayOf(1)
            val b = byteArrayOf(2)
            trust.forProfile(home,store).check(host,a)
            trust.forProfile(other,store).check(host,b)
            assertEquals(listOf("«Дом» (127.0.0.1:222)", "«Друг» (127.0.0.1:222)"), approvals)
            val next = Profiles(vault)
            val renamed = home.copy(alias="Домашний",password="new")
            next.save(listOf(renamed,other))
            val deny = Trust(path) { _, _ -> false }
            assertEquals(HostKeyRepository.OK,deny.forProfile(renamed,next).check(host,a))
            assertEquals(HostKeyRepository.OK,deny.forProfile(other,next).check(host,b))
            assertThrows(IllegalStateException::class.java) { trust.forProfile(renamed,next).check(host,b) }
            assertThrows(IllegalStateException::class.java) { trust.forProfile(other,next).check(host,a) }
            assertEquals(2,approvals.size)
            next.save(listOf(other))
            next.save(listOf(other,home))
            assertThrows(IllegalStateException::class.java) { deny.forProfile(home,next).check(host,a) }
            assertEquals(HostKeyRepository.OK,deny.forProfile(other,next).check(host,b))
        } finally { path.toFile().deleteRecursively() }
    }

    @Test fun oldAddressFileOnlyAppliesToTheExistingProfile() {
        val path = Files.createTempDirectory("xk-legacy")
        try {
            val old = RouterProfile(7, "old", "127.0.0.1","fixture","old",222)
            val fresh = old.copy(id=9,alias="new")
            val host = "[127.0.0.1]:222"
            val key = byteArrayOf(1,2,3)
            val oldPin = "SHA256:" + java.util.Base64.getEncoder().withoutPadding().encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(key))
            val file = Files.writeString(path.resolve(sha256Hex(host)), oldPin)
            val vault = MemoryVault()
            vault.write("""[{"id":7,"alias":"old","host":"127.0.0.1","username":"fixture","password":"old","port":222}]""".toByteArray())
            val store = Profiles(vault)
            assertEquals(old,store.read().single())
            store.save(listOf(old,fresh))
            val deny = Trust(path) { _, _ -> false }
            assertThrows(IllegalStateException::class.java) { deny.forProfile(fresh,store).check(host,key) }
            Trust(path) { _, _ -> true }.forProfile(fresh,store).check(host,byteArrayOf(4))
            assertThrows(IllegalStateException::class.java) {
                Trust(path) { _, _ -> true }.forProfile(old,store).check(host,byteArrayOf(4))
            }
            assertEquals(HostKeyRepository.OK,deny.forProfile(old,store).check(host,key))
            assertEquals(oldPin, Files.readString(file))
            Files.delete(file)
            assertEquals(HostKeyRepository.OK,deny.forProfile(old,Profiles(vault)).check(host,key))
        } finally { path.toFile().deleteRecursively() }
    }

    @Test fun migrateOnlySelectedProfileAfterIndependentVerification() {
        val folder = Files.createTempDirectory("xk-review")
        try {
            val vault = MemoryVault()
            vault.write("""[{"id":7,"alias":"A","host":"127.0.0.1","username":"fixture","password":"test","port":22}]""".toByteArray())
            val store = Profiles(vault)
            val a = store.read().single()
            val b = a.copy(id=8,alias="B")
            val old = Files.writeString(folder.resolve(sha256Hex(a.host)), "SHA256:previous")
            store.save(listOf(a,b))
            store.bind(b,"SHA256:independent")
            val repo = Trust(folder) { _,_ -> error("unexpected prompt") }.forProfile(a,store)
            val conflict = assertThrows(KeyMismatch::class.java) { repo.check(a.host,byteArrayOf(1)) }
            assertTrue(conflict.legacy)
            assertThrows(IllegalArgumentException::class.java) { store.bindVerified(a, conflict, "SHA256:wrong") }
            assertThrows(IllegalArgumentException::class.java) { store.bindVerified(b, conflict, conflict.received) }
            assertNull(store.fingerprint(a))
            store.bindVerified(a, conflict, conflict.received)
            assertEquals(HostKeyRepository.OK,repo.check(a.host,byteArrayOf(1)))
            val next = assertThrows(KeyMismatch::class.java) { repo.check(a.host,byteArrayOf(2)) }
            assertFalse(next.legacy)
            store.bindVerified(a,next,next.received)
            assertThrows(IllegalStateException::class.java) { store.bindVerified(a,conflict,conflict.received) }
            assertEquals(next.received,Profiles(vault).fingerprint(a))
            assertEquals("SHA256:independent",Profiles(vault).fingerprint(b))
            assertEquals("SHA256:previous",Files.readString(old))
        } finally { folder.toFile().deleteRecursively() }
    }

    @Test fun ambiguousLegacyProfilesRequireSeparateConfirmation() {
        val path = Files.createTempDirectory("xk-duplicate")
        try {
            val vault = MemoryVault()
            vault.write("""[
                {"id":1,"alias":"A","host":"127.0.0.1","username":"fixture","password":"old","port":22},
                {"id":2,"alias":"B","host":"127.0.0.1","username":"fixture","password":"old","port":22}
            ]""".toByteArray())
            val profiles = Profiles(vault)
            val (a,b) = profiles.read()
            Files.writeString(path.resolve(sha256Hex(a.host)), "SHA256:legacy")
            val approvals = mutableListOf<String>()
            val trust = Trust(path) { label, _ -> approvals.add(label); true }
            trust.forProfile(a,profiles).check(a.host,byteArrayOf(1))
            trust.forProfile(b,profiles).check(b.host,byteArrayOf(2))
            assertEquals(2,approvals.size)
            assertNotEquals(profiles.fingerprint(a),profiles.fingerprint(b))
        } finally { path.toFile().deleteRecursively() }
    }

    @Test fun failureToStoreTrustDoesNotGrantAccess() {
        val vault = MemoryVault()
        val p = RouterProfile(1,"Test","127.0.0.1","fixture","demo")
        Profiles(vault).save(listOf(p))
        val readOnly = Profiles(object : Vault by vault {
            override fun write(bytes: ByteArray) = error("Keychain unavailable")
        })
        val path = Files.createTempDirectory("xk-unavailable")
        try {
            val repo = Trust(path) { _, _ -> true }.forProfile(p,readOnly)
            assertThrows(IllegalStateException::class.java) { repo.check(p.host,byteArrayOf(1)) }
            assertEquals("",readOnly.fingerprint(p))
        } finally { path.toFile().deleteRecursively() }
    }

    @Test fun stalePromptCannotRecreateADeletedProfileOrOverwriteANewerPin() {
        val path = Files.createTempDirectory("xk-pins")
        try {
            val store = Profiles(MemoryVault())
            val p = RouterProfile(1,"Test","127.0.0.1","fixture","demo")
            store.save(listOf(p))
            val stale = Trust(path) { _, _ -> store.save(emptyList()); true }
            assertThrows(IllegalStateException::class.java) { stale.forProfile(p,store).check(p.host,byteArrayOf(3)) }
            assertTrue(store.read().isEmpty())
            store.save(listOf(p))
            val competing = Trust(path) { _, _ -> store.bind(p,"SHA256:another"); true }
            assertThrows(IllegalStateException::class.java) { competing.forProfile(p,store).check(p.host,byteArrayOf(4)) }
            assertEquals("SHA256:another",store.fingerprint(p))
        } finally { path.toFile().deleteRecursively() }
    }

    @Test fun twoLocalServersSamePortVerifyBeforePassword() = runBlocking {
        val path = Files.createTempDirectory("xk-switch")
        val vault = MemoryVault()
        val store = Profiles(vault)
        val approvals = mutableListOf<String>()
        val state = DesktopState(this,store,Trust(path) { label, _ -> approvals.add(label); true })
        val logins = java.util.concurrent.atomic.AtomicInteger()
        fun server(port: Int, provider: SimpleGeneratorHostKeyProvider) = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            this.port = port
            keyPairProvider = provider
            setPasswordAuthenticator { user,password,_ ->
                logins.incrementAndGet()
                user == "fixture" && password == "test-only"
            }
            setCommandFactory { _, cmd -> object : AbstractCommandSupport(cmd,null) {
                override fun run() {
                    if (cmd == "echo xkeen-ok") outputStream.write("xkeen-ok\n".toByteArray())
                    outputStream.flush()
                    onExit(0)
                }
            } }
            start()
        }
        suspend fun login(p: RouterProfile): Boolean {
            val client = state.newClient(p)
            return try { client.checkShell(); true } catch (_: Exception) { false } finally { client.close() }
        }
        val firstKey = SimpleGeneratorHostKeyProvider()
        var ssh = server(0,firstKey)
        try {
            val first = RouterProfile(1,"A",ssh.host,"fixture","test-only",ssh.port)
            val second = first.copy(id=2,alias="B")
            store.save(listOf(first,second))
            assertTrue(login(first))
            ssh.stop(true)
            ssh = server(first.port,SimpleGeneratorHostKeyProvider())
            assertFalse(login(first))
            assertEquals(1,logins.get())
            assertTrue(login(second))
            assertTrue(login(second))
            ssh.stop(true)
            ssh = server(first.port,firstKey)
            assertFalse(login(second))
            assertEquals(3,logins.get())
            assertTrue(login(first))
            assertEquals(2,approvals.size)
            state.connect(second)
            withTimeout(6000) { while (state.connecting) delay(20) }
            assertNull(state.client)
            val conflict = requireNotNull(state.mismatch) { "Missing key review: ${state.message}" }
            assertEquals(4,logins.get())
            state.confirmKey(conflict, "SHA256:incorrect")
            assertNull(state.client)
            assertEquals(4,logins.get())
            assertEquals(store.fingerprint(first), conflict.received)
            state.confirmKey(conflict,requireNotNull(store.fingerprint(first)))
            withTimeout(6000) { while (state.busy || state.connecting) delay(20) }
            assertNotNull(state.message, state.client)
            assertEquals(5,logins.get())
            state.disconnect()
        } finally { ssh.stop(true); path.toFile().deleteRecursively() }
    }
}
