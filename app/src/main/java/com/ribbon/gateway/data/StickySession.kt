package com.ribbon.gateway.data

import com.ribbon.gateway.store.StickySessionStore

/**
 * 会话粘性（UI 兼容入口）。
 *
 * 真正存储在 [StickySessionStore]，这里转发 clearAll / flush。
 */
object StickySession {
    @Volatile private var store: StickySessionStore? = null

    fun attach(s: StickySessionStore) {
        store = s
    }

    fun clearAll() {
        store?.clearAll()
    }

    /** 立即落盘（闹钟轮末/进程退出前调，收窄节流窗口）。 */
    fun flush() {
        store?.flush()
    }
}
