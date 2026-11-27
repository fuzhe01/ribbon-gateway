package com.ribbon.gateway.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ribbon.gateway.ui.core.WbAppRoot
import com.ribbon.gateway.ui.core.WbTabItem
import com.ribbon.gateway.ui.screen.channels.ChannelsPage
import com.ribbon.gateway.ui.screen.console.ConsolePage
import com.ribbon.gateway.ui.screen.console.ModelsPage
import com.ribbon.gateway.ui.screen.logs.LogsPage
import com.ribbon.gateway.ui.screen.settings.MorePage

class MainActivity : ComponentActivity() {

    /**
     * 跨页瞬时信号：控制台「余额未获取」弹窗点某账号时，
     * 把 uid 写进这里，ChannelsPage 消费后清空。
     */
    private var pendingAccount: String? = null
    private val pendingAccountProvider: () -> String? = { pendingAccount }
    private val onAccountConsumed: () -> Unit = { pendingAccount = null }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            RibbonTheme {
                val pages = remember {
                    listOf(
                        WbTabItem(Icons.Filled.Home, "控制台", ConsolePage()),
                        WbTabItem(Icons.Filled.Person, "渠道", ChannelsPage(
                            pendingAccountProvider = pendingAccountProvider,
                            onAccountConsumed = onAccountConsumed,
                        )),
                        WbTabItem(Icons.Filled.List, "模型", ModelsPage()),
                        WbTabItem(Icons.Filled.Info, "日志", LogsPage()),
                        WbTabItem(Icons.Filled.Settings, "设置", MorePage()),
                    )
                }
                WbAppRoot(
                    tabs = pages,
                    wallpaper = { com.ribbon.gateway.ui.core.WbDefaultWallpaper() },
                )
            }
        }
    }
}
