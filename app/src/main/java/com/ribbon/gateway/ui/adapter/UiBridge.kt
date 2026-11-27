package com.ribbon.gateway.ui.adapter

import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool

/**
 * UI 适配层：把旧项目的 UI 调用桥接到新架构。
 *
 * ## 为什么需要
 * 旧项目 UI 直接引用 `upstream.XxxClient`（68 处）和 `data.AccountStore`（18 处）。
 * 新架构里这些类不存在或改名了。直接改 68 处引用工作量大且容易漏。
 *
 * 这里提供一个**兼容层**，让旧 UI 代码只需改 import 就能工作。
 * 后续逐步把 UI 里的直接调用改成走 Service 接口。
 */
object UiBridge {

    /** 账号池（替代旧 AccountStore）。 */
    lateinit var pool: AccountPool

    /** 按渠道 id 查渠道（替代旧 ChannelRegistry.of）。 */
    fun channelOf(provider: String) = ChannelRegistry.byId(provider)

    /** 列出所有账号（替代旧 AccountStore.snapshot）。 */
    fun accounts(): List<Account> = pool.all()

    /** 按渠道列账号（替代旧 AccountStore.byProvider）。 */
    fun accountsOf(provider: String): List<Account> = pool.byProvider(provider)
}
