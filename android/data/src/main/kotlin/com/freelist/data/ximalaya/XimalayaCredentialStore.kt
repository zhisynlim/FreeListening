package com.freelist.data.ximalaya

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

private val Context.ximalayaCredentialsDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "ximalaya_credentials")

/**
 * 喜马拉雅极速版登录信息（Cookie）本地存储。
 * 最多保存 3 个账号，列表首位为主账号；旧版单账号数据读取时自动迁移，不需要重新登录。
 */
@Singleton
class XimalayaCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context
) {

    data class Credential(val token: String, val deviceId: String) {
        /** 账号 UID（token 第一段） */
        val uid: String get() = token.substringBefore("&")

        /** 还原为极速版 App 使用的 Cookie 头 */
        val cookie: String
            get() = "1&_token=$token; 1&_device=android&$deviceId&3.4.10; " +
                "channel=and-f5; impl=com.ximalaya.ting.lite; appid=1463"
    }

    data class SavedAccount(
        val credential: Credential,
        val loginMethod: String? = null,
        val loggedInAt: Long? = null
    )

    private object Keys {
        val TOKEN = stringPreferencesKey("token")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val ACCOUNTS = stringPreferencesKey("accounts_v1")
    }

    /** 主账号始终排在第一位，其余账号保持添加顺序 */
    val accounts: Flow<List<SavedAccount>> = context.ximalayaCredentialsDataStore.data.map { prefs ->
        readAccounts(prefs)
    }

    /** 兼容现有内容播放与听时接口：默认使用主账号 */
    val credential: Flow<Credential?> = accounts.map { list -> list.firstOrNull()?.credential }

    suspend fun save(raw: String): Credential {
        val parsed = parse(raw)
        return saveDirect(parsed.token, parsed.deviceId, loginMethod = "cookie")
    }

    /** 验证码 / 扫码 / 云同步恢复等已经拿到 token、deviceId 的场景直接落库 */
    suspend fun saveDirect(
        token: String,
        deviceId: String,
        loginMethod: String? = null,
        loggedInAt: Long? = System.currentTimeMillis()
    ): Credential {
        val trimmedToken = token.trim()
        val trimmedDevice = deviceId.trim().ifBlank { "qr" + System.currentTimeMillis().toString(16) }
        require(trimmedToken.isNotBlank()) { "登录令牌为空" }
        val credential = Credential(trimmedToken, trimmedDevice)
        context.ximalayaCredentialsDataStore.edit { prefs ->
            val current = readAccounts(prefs).toMutableList()
            val index = current.indexOfFirst { it.credential.uid == credential.uid }
            if (index < 0 && current.size >= MAX_ACCOUNTS) {
                throw IllegalStateException("最多可添加 $MAX_ACCOUNTS 个喜马拉雅账号，请先退出一个账号")
            }
            val previous = current.getOrNull(index)
            val saved = SavedAccount(
                credential = credential,
                loginMethod = loginMethod ?: previous?.loginMethod,
                loggedInAt = loggedInAt ?: previous?.loggedInAt
            )
            if (index >= 0) current[index] = saved else current.add(saved)
            writeAccounts(prefs, current)
        }
        return credential
    }

    /** 将指定账号设为主账号，并移到列表首位 */
    suspend fun setPrimary(uid: String) {
        context.ximalayaCredentialsDataStore.edit { prefs ->
            val current = readAccounts(prefs).toMutableList()
            val index = current.indexOfFirst { it.credential.uid == uid }
            if (index > 0) {
                val target = current.removeAt(index)
                current.add(0, target)
                writeAccounts(prefs, current)
            }
        }
    }

    /** 退出指定账号；若退出主账号，下一个账号自动成为主账号 */
    suspend fun remove(uid: String) {
        context.ximalayaCredentialsDataStore.edit { prefs ->
            val current = readAccounts(prefs).filterNot { it.credential.uid == uid }
            writeAccounts(prefs, current)
        }
    }

    suspend fun get(): Credential? = credential.first()

    suspend fun getAccounts(): List<SavedAccount> = accounts.first()

    suspend fun getAccount(uid: String? = null): SavedAccount? =
        getAccounts().let { list -> if (uid == null) list.firstOrNull() else list.firstOrNull { it.credential.uid == uid } }

    suspend fun clear() {
        context.ximalayaCredentialsDataStore.edit { it.clear() }
    }

    private fun readAccounts(prefs: Preferences): List<SavedAccount> {
        val saved = decodeAccounts(prefs[Keys.ACCOUNTS])
        if (saved.isNotEmpty()) return saved
        // 旧版本只保存单账号 token/device_id，首次读取自动作为主账号使用
        val token = prefs[Keys.TOKEN]?.takeIf { it.isNotBlank() } ?: return emptyList()
        val device = prefs[Keys.DEVICE_ID]?.takeIf { it.isNotBlank() } ?: return emptyList()
        return listOf(SavedAccount(Credential(token, device)))
    }

    private fun writeAccounts(prefs: MutablePreferences, accounts: List<SavedAccount>) {
        val normalized = accounts.distinctBy { it.credential.uid }.take(MAX_ACCOUNTS)
        prefs[Keys.ACCOUNTS] = encodeAccounts(normalized)
        val primary = normalized.firstOrNull()?.credential
        if (primary == null) {
            prefs.remove(Keys.TOKEN)
            prefs.remove(Keys.DEVICE_ID)
        } else {
            prefs[Keys.TOKEN] = primary.token
            prefs[Keys.DEVICE_ID] = primary.deviceId
        }
    }

    private fun encodeAccounts(accounts: List<SavedAccount>): String {
        val array = JSONArray()
        accounts.forEach { saved ->
            array.put(JSONObject().apply {
                put("token", saved.credential.token)
                put("deviceId", saved.credential.deviceId)
                saved.loginMethod?.let { put("loginMethod", it) }
                saved.loggedInAt?.let { put("loggedInAt", it) }
            })
        }
        return array.toString()
    }

    private fun decodeAccounts(raw: String?): List<SavedAccount> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val obj = array.optJSONObject(index) ?: continue
                    val token = obj.optString("token").trim()
                    val device = obj.optString("deviceId").trim()
                    if (token.isBlank() || device.isBlank()) continue
                    add(
                        SavedAccount(
                            credential = Credential(token, device),
                            loginMethod = obj.optString("loginMethod").takeIf { it.isNotBlank() },
                            loggedInAt = obj.optLong("loggedInAt").takeIf { it > 0L }
                        )
                    )
                }
            }.distinctBy { it.credential.uid }.take(MAX_ACCOUNTS)
        }.getOrDefault(emptyList())
    }

    companion object {
        const val MAX_ACCOUNTS = 3

        private val COOKIE_PART =
            Regex("""(?:^|[;:\s"'`])1&_(token|device)\s*=\s*([^;\s"'`\\,]+)""")
        private val TOKEN_PATTERN = Regex("""^[1-9][0-9]{0,19}&[A-Za-z0-9._~+/=\-]{1,8192}$""")
        private val DEVICE_PATTERN = Regex("""^[A-Za-z0-9_.:\-]{1,128}$""")

        /**
         * 从用户粘贴的 Cookie 中解析 token 与 deviceId。
         * 期望形如：`1&_token=<uid>&<令牌>; 1&_device=android&<设备ID>&3.4.10; ...`
         */
        fun parse(raw: String): Credential {
            val text = raw.trim()
            if (text.isEmpty()) throw IllegalArgumentException("请粘贴喜马拉雅极速版登录信息")

            var token: String? = null
            var device: String? = null
            for (match in COOKIE_PART.findAll(text)) {
                when (match.groupValues[1]) {
                    "token" -> token = match.groupValues[2]
                    "device" -> {
                        val parts = match.groupValues[2].split("&")
                        if (parts.size > 1) device = parts[1]
                    }
                }
            }

            val rawToken: String = token?.trim()?.removePrefix("1&_token=")
                ?: throw IllegalArgumentException("未识别到登录令牌，请粘贴包含 1&_token=... 的完整 Cookie")
            val finalToken: String = rawToken.ifBlank {
                throw IllegalArgumentException("未识别到登录令牌，请粘贴包含 1&_token=... 的完整 Cookie")
            }
            if (!TOKEN_PATTERN.matches(finalToken)) {
                throw IllegalArgumentException("登录令牌格式不正确")
            }

            val finalDevice: String = device?.trim().orEmpty()
            if (finalDevice.isBlank() || !DEVICE_PATTERN.matches(finalDevice)) {
                throw IllegalArgumentException("缺少设备 ID（需包含 1&_device=android&<设备ID>&...），请粘贴完整 Cookie")
            }
            return Credential(finalToken, finalDevice)
        }
    }
}
