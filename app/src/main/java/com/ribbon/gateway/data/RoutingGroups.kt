package com.ribbon.gateway.data

import com.ribbon.gateway.store.RoutingGroupStore

/**
 * 路由组（UI 兼容层）。
 *
 * 新项目的路由组存储在 [RoutingGroupStore]，这里提供一个
 * `RoutingGroups.all()` 的静态入口，供 UI 直接调用。
 */
object RoutingGroups {

    private var store: RoutingGroupStore? = null

    fun attach(s: RoutingGroupStore) {
        store = s
    }

    fun all(): List<com.ribbon.gateway.store.RoutingGroup> =
        store?.all() ?: emptyList()
}
