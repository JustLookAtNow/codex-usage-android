package com.codexusage.android

import android.annotation.SuppressLint
import android.util.Xml
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.util.Base64

@SuppressLint("SdCardPath") // Root intentionally reads ChatGPT's files, not this app's private directory.
const val CHATGPT_AUTH_PATH = "/data/user/0/com.openai.chatgpt/shared_prefs/com.auth0.authentication.storage.xml"
private const val CHATGPT_AUTH_SUFFIX = "/shared_prefs/com.auth0.authentication.storage.xml"

internal data class ChatGptWorkspace(val id: String, val plan: String?, val fromWorkspaceCache: Boolean = false) {
    val label: String get() = listOfNotNull(plan, id).joinToString(" · ")
}

// This is a local choice, not a credential. Tie it to the logged-in user as well as the workspace.
internal data class WorkspaceSelection(val userId: String, val workspaceId: String)

internal class ChatGptLogin(
    val userId: String,
    private val accessToken: String,
    val workspaces: List<ChatGptWorkspace>,
    private val workspaceTokens: Map<String, String>
) {
    // Foreground selection and background refresh must resolve the same workspace.
    fun credentials(selection: WorkspaceSelection? = null): Credentials {
        if (selection != null) {
            val choice = workspaces.firstOrNull { it.id == selection.workspaceId }
            if (userId != selection.userId || choice == null)
                throw UserError("已选工作区不在 ChatGPT 当前登录中，请重新选择工作区")
            val token = if (choice.fromWorkspaceCache) {
                workspaceTokens[choice.id] ?: throw UserError("手机上没有找到所选工作区的凭据")
            } else accessToken
            return Credentials(token, choice.id, expectsTeamUsage = isTeamPlan(choice.plan))
        }
        val account = workspaces.singleOrNull { !it.fromWorkspaceCache } ?: throw UserError(
            if (workspaces.isEmpty()) "ChatGPT access token 缺少有效账号"
            else "ChatGPT 有多个工作区，请在本应用中选择要查询的工作区"
        )
        return Credentials(accessToken, account.id, expectsTeamUsage = isTeamPlan(account.plan))
    }
}

object ChatGptAuthParser {
    fun sessionPath(authPath: String): String? = authPath.takeIf { it.endsWith(CHATGPT_AUTH_SUFFIX) }
        ?.removeSuffix(CHATGPT_AUTH_SUFFIX)?.plus("/files/datastore/global_session.json")

    fun parse(authBytes: ByteArray, sessionBytes: ByteArray, nowMillis: Long = System.currentTimeMillis()): Credentials {
        return inspect(authBytes, sessionBytes, nowMillis).credentials()
    }

    internal fun inspect(authBytes: ByteArray, sessionBytes: ByteArray, nowMillis: Long = System.currentTimeMillis()): ChatGptLogin {
        if (authBytes.size > AUTH_MAX_BYTES || sessionBytes.size > AUTH_MAX_BYTES) throw UserError("凭据文件过大")
        try {
            val session = JSONObject(sessionBytes.toString(Charsets.UTF_8)).getJSONObject("d")
            if (session.optBoolean("is_anonymous", true)) throw UserError("请先在 ChatGPT 应用中登录")
            val sessionId = session.getString("auth_session_id")
            val userId = session.getString("user_id")
            if (sessionId.isBlank() || userId.isBlank()) throw UserError("ChatGPT 当前会话无效，请重新登录")
            val prefix = "sessions.${sessionId.length}:$sessionId."
            val entries = readEntries(authBytes)
            if (entries[prefix + "user_id"] != userId) throw UserError("ChatGPT 会话已变化，请重新刷新")
            val expiresAt = entries[prefix + "com.auth0.expires_at"]?.toLongOrNull()
                ?: throw UserError("ChatGPT 凭据缺少到期时间，请打开 ChatGPT 更新登录")
            if (expiresAt <= nowMillis) throw UserError("ChatGPT 凭据已过期，请打开 ChatGPT 更新登录后刷新")
            val accessToken = entries[prefix + "com.auth0.access_token"]
                ?: throw UserError("ChatGPT 当前会话没有 access token，请打开 ChatGPT 更新登录")
            val payload = decodePayload(accessToken)
            val authClaims = payload.getJSONObject("https://api.openai.com/auth")
            if (payload.getLong("exp") <= nowMillis / 1000)
                throw UserError("ChatGPT 凭据已过期，请打开 ChatGPT 更新登录后刷新")
            // The account claims select the credential and header. The server validates the token.
            if (!validHeader(accessToken)) throw UserError("ChatGPT access token 格式无法识别")
            val rawTokenAccount = authClaims.opt("chatgpt_account_id") as? String
            if (rawTokenAccount != null && !validHeader(rawTokenAccount))
                throw UserError("ChatGPT access token 缺少有效账号")
            val cached = workspaceAccounts(entries[prefix + "workspace_tokens"])
            val cachedWorkspaces = cached.values.map { it.workspace }
            val primary = workspace(authClaims)
            val workspaces = if (primary == null) cachedWorkspaces.sortedBy { it.id } else {
                listOf(primary.copy(plan = primary.plan ?: cached[primary.id]?.workspace?.plan)) +
                    cachedWorkspaces.filter { it.id != primary.id }.sortedBy { it.id }
                        .map { it.copy(fromWorkspaceCache = true) }
            }
            return ChatGptLogin(userId, accessToken, workspaces, cached.mapValues { it.value.token })
        } catch (error: UserError) { throw error }
        catch (_: Exception) { throw UserError("无法解析 ChatGPT 当前登录，请打开 ChatGPT 更新登录或改用 auth.json") }
    }

    private fun readEntries(bytes: ByteArray): Map<String, String> {
        val parser = Xml.newPullParser().apply { setInput(bytes.inputStream(), "UTF-8") }
        val entries = mutableMapOf<String, String>()
        var mapFound = false
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> throw UserError("认证 XML 含有不支持的声明或实体")
                XmlPullParser.START_TAG -> when {
                    parser.depth == 1 -> {
                        if (parser.name != "map") throw UserError("请选择 ChatGPT 的认证存储 XML")
                        mapFound = true
                    }
                    parser.depth == 2 && parser.name in setOf("string", "long") -> {
                        val name = parser.getAttributeValue(null, "name") ?: continue
                        val value = if (parser.name == "string") parser.nextText()
                            else parser.getAttributeValue(null, "value") ?: continue
                        if (entries.put(name, value) != null) throw UserError("认证 XML 存在重复字段")
                    }
                }
            }
        }
        if (!mapFound) throw UserError("请选择 ChatGPT 的认证存储 XML")
        return entries
    }

    private fun validHeader(value: String): Boolean =
        value.isNotBlank() && value.all { it.code in 32..126 }

    private fun decodePayload(token: String): JSONObject {
        val parts = token.split('.')
        if (parts.size != 3) throw UserError("ChatGPT access token 格式无法识别")
        return JSONObject(String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8))
    }

    private fun workspace(claims: JSONObject): ChatGptWorkspace? {
        val id = (claims.opt("chatgpt_account_id") as? String)
            ?.takeIf(::validHeader) ?: return null
        val plan = (claims.opt("chatgpt_plan_type") as? String)
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,32}")) }
        return ChatGptWorkspace(id, plan)
    }

    private class CachedWorkspace(val workspace: ChatGptWorkspace, val token: String, val expiresAt: Long)

    private fun workspaceAccounts(value: String?): Map<String, CachedWorkspace> {
        val tokenEntries = try { value?.let { JSONObject(it).optJSONObject("tokens") } }
            catch (_: Exception) { null } ?: return emptyMap()
        val accounts = mutableMapOf<String, CachedWorkspace>()
        val names = tokenEntries.keys()
        while (names.hasNext()) {
            val token = tokenEntries.optJSONObject(names.next())?.opt("value") as? String ?: continue
            if (!validHeader(token)) continue
            val payload = try { decodePayload(token) } catch (_: Exception) { continue }
            val claims = payload.optJSONObject("https://api.openai.com/auth") ?: continue
            val candidate = workspace(claims) ?: continue
            val previous = accounts[candidate.id]
            val expiry = payload.optLong("exp", 0)
            if (previous == null || expiry > previous.expiresAt ||
                expiry == previous.expiresAt && previous.workspace.plan == null) {
                accounts[candidate.id] = CachedWorkspace(candidate, token, expiry)
            }
        }
        return accounts
    }
}
