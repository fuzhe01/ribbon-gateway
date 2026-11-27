package com.ribbon.gateway.data

import com.ribbon.gateway.store.StickySessionStore

/**
 * 会话粘性（UI 兼容入口）。
 *
 * 真正存储在 [StickySessionStore]，这里转发 clearAll。
 */
object StickySession {
    @Volatile private var store: StickySessionStore? = null

    fun attach(s: StickySessionStore) {
        store = s
    }

    fun clearAll() {
        store?.clearAll()
    }
}
