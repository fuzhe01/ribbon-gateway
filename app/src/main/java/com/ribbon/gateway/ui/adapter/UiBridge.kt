package com.ribbon.gateway.ui.adapter

import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool

/** UI 适配层：账号池与渠道查询的兼容入口，UI 统一从这里取。 */
object UiBridge {

    /** 账号池。 */
    lateinit var pool: AccountPool

    /** 按渠道 id 查渠道。 */
    fun channelOf(provider: String) = ChannelRegistry.byId(provider)

    /** 列出所有账号。 */
    fun accounts(): List<Account> = pool.all()

    /** 按渠道列账号。 */
    fun accountsOf(provider: String): List<Account> = pool.byProvider(provider)
}
