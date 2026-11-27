package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.store.Account

/**
 * 短信登录协议。
 *
 * 流程固定为「发码 → 用户输入 → 提交换账号」，各渠道只实现两个端点。
 * 实现方必须自己保存发码时上游返回的会话字段（AutoClaw 的 device_id、
 * Loomy 的 msgid），因为 [submit] 不带这些参数 —— 界面只拿得到手机号和验证码。
 *
 * 渠道实现这个接口后把 `loginKind` 标成 `Channel.LoginKind.SMS`。
 */
interface SmsProtocol {

    /**
     * 发送验证码。
     *
     * @param phone 11 位手机号。
     * @throws Exception 上游拒绝或网络失败，消息直接展示给用户。
     */
    suspend fun sendCode(phone: String)

    /**
     * 提交验证码并换账号。
     *
     * @return 完整账号（uid / nickname / accessToken / expiresAtMs 都要填）。
     *         只填 accessToken 会让同一个渠道的多个号在列表里无法区分。
     * @throws Exception 验证码错误、上游拒绝或网络失败。
     */
    suspend fun submit(phone: String, code: String): Account

    /**
     * 是否需要图形验证码。
     *
     * true 的渠道发码前必须先拿到 [setCaptchaParam] 的值，
     * 否则上游会拒绝。Raccoon 需要滑块验证。
     */
    val requiresCaptcha: Boolean get() = false

    /**
     * 写入图形验证码结果。
     *
     * 只有 [requiresCaptcha] 为 true 的渠道需要实现。
     */
    fun setCaptchaParam(param: String) {}
}
