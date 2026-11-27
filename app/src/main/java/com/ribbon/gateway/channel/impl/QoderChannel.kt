package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Qoder（国内版）。
 *
 * ## 端点
 * - 对话：`POST https://gateway.qoder.com.cn/v1/chat/completions`
 * - 设备码：`POST /device/selectAccounts`（PKCE S256）
 *
 * ## 关键约束
 * 1. **CLI 身份**：client_type=5, business_product=cli, business_type=agent
 * 2. **UA 前缀**：`qoder`
 * 3. **设备码 + PKCE 认证**（对话不直接需要，登录流程后续补）
 */
object QoderChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "qoder"
    override val displayName = "Qoder"
    override val vendor = "Qoder"
    override val brandColor = 0xFF3B82F6
    override val loginKind = Channel.LoginKind.DEVICE_CODE
    override val defaultModel = "qoder-default"

    /** 对话网关。 */
    private const val BASE = "https://gateway.qoder.com.cn"

    /**
     * SASH 接口域名。
     *
     * **与对话网关不同**：额度查询和活动/签到都走 `qoder.com.cn`，
     * 不是 `gateway.qoder.com.cn`。实测抓包确认。
     */
    private const val SASH = "https://qoder.com.cn"
    private const val EP_CHAT = "/v1/chat/completions"

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "User-Agent" to "qoder",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(headers(account).toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                    )
                }
                val body = resp.body
                if (body == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = body.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Qoder", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * 端点：GET https://qoder.com.cn/sash/api/v2/me/usage
     *
     * 响应结构：
     * - `displayMode == "enterprise"` → 企业号不提供额度，返回 null
     * - `qoderUsage.userQuota` → 套餐额度
     * - `qoderUsage.addOnQuota` → 资源包
     * - `qoderUsage.dedicatedResourcePackages[]` → 专属资源包
     *
     * 每个 quota 字段含 total / used / remaining / unit。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = "$SASH/sash/api/v2/me/usage"
        try {
            val req = Request.Builder()
                .url(url)
                .headers(creditsHeaders(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optString("displayMode") == "enterprise") return@withContext null
            val usage = o.optJSONObject("qoderUsage") ?: return@withContext null

            val packages = mutableListOf<CreditPackage>()
            toPackage("套餐额度", usage.optJSONObject("userQuota"))?.let { packages.add(it) }
            toPackage("资源包", usage.optJSONObject("addOnQuota"))?.let { packages.add(it) }
            usage.optJSONArray("dedicatedResourcePackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val name = item.optString("name").ifEmpty { "专属资源包" }
                    toPackage(name, item)?.let { packages.add(it) }
                }
            }
            if (packages.isEmpty()) return@withContext null
            Credits(
                total = packages.sumOf { it.remaining },
                unit = packages.first().unit,
                packages = packages,
            )
        } catch (e: Exception) {
            RLog.e("Qoder", "查询额度失败", e)
            null
        }
    }

    /** 把上游的 quota 对象转成 [CreditPackage]。缺字段时返回 null。 */
    private fun toPackage(name: String, quota: JSONObject?): CreditPackage? {
        if (quota == null) return null
        val total = quota.optDouble("total", -1.0)
        val used = quota.optDouble("used", -1.0)
        val remainingRaw = quota.optDouble("remaining", -1.0)
        if (total < 0 && used < 0 && remainingRaw < 0) return null
        val totalValue = total.coerceAtLeast(0.0)
        val usedValue = used.coerceAtLeast(0.0)
        val remaining = if (remainingRaw >= 0) remainingRaw else (totalValue - usedValue).coerceAtLeast(0.0)
        return CreditPackage(
            name = name,
            remaining = remaining,
            total = totalValue,
            used = usedValue,
            unit = quota.optString("unit").ifEmpty { "credits" },
        )
    }

    /**
     * 每日签到。
     *
     * 端点：GET https://qoder.com.cn/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT
     * 流程：查活动列表 → 找 actionType=="CLAIM_BENEFIT" 且 claimStatus=="CLAIMABLE" 的 → 领取
     *
     * ✅ 这是每日 100 Credits 的来源（roster 里 credits.claim=true）。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val listUrl = "$SASH/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT"
            val listReq = Request.Builder()
                .url(listUrl)
                .headers(creditsHeaders(account).toHeaders())
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).execute()
            val listText = listResp.body?.string().orEmpty()
            val listCode = listResp.code
            listResp.close()
            if (listCode !in 200..299) {
                return@withContext CheckinResult.Failed("活动列表查询失败 HTTP $listCode")
            }
            val o = runCatching { JSONObject(listText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val campaigns = o.optJSONArray("campaigns") ?: o.optJSONArray("data")
                ?: return@withContext CheckinResult.NotEligible("无活动列表")

            // 顶层 claimable 是服务端算好的汇总（实测与逐条判断一致），
            // 但逐条扫描仍要做 —— 活动列表里可能同时有多个 CLAIM_BENEFIT。
            var target: JSONObject? = null
            var alreadyClaimed = false
            for (i in 0 until campaigns.length()) {
                val c = campaigns.optJSONObject(i) ?: continue
                if (c.optString("actionType") != "CLAIM_BENEFIT") continue
                when (c.optString("claimStatus")) {
                    "CLAIMABLE", "AVAILABLE" -> if (target == null) target = c
                    "CLAIMED", "CONFIRMED" -> alreadyClaimed = true
                }
            }
            if (target == null) {
                return@withContext if (alreadyClaimed) CheckinResult.AlreadyClaimed
                else CheckinResult.NotEligible("当前无可领取活动")
            }

            // 领取
            val campaignId = target.optString("campaignId").ifEmpty { target.optString("id") }
            if (campaignId.isEmpty()) return@withContext CheckinResult.Failed("活动缺少 campaignId")
            val claimUrl = "$SASH/sash/api/v1/me/campaigns/$campaignId/claim"
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(creditsHeaders(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode: ${claimText.take(150)}")
            }
            val gained = runCatching {
                JSONObject(claimText).optJSONObject("data")?.optDouble("amount", 0.0) ?: 0.0
            }.getOrDefault(0.0)
            CheckinResult.Claimed(credit = gained, unit = "credits")
        } catch (e: Exception) {
            RLog.e("Qoder", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /**
     * 额度/签到请求头。
     *
     * 对照 pack.js creditsHeaders：比对话多两个头 ——
     * `Cosy-ClientType: 10`（桌面 app 身份，服务端据此进入活动下发分支）
     * 和 `User-Agent: Qoder`。
     */
    private fun creditsHeaders(account: Account): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Authorization" to "Bearer ${account.accessToken}",
        "Cosy-ClientType" to "10",
        "User-Agent" to "Qoder",
    )
}
