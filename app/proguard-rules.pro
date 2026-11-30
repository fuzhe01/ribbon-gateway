# 只保留必要的东西。R8 全开，所以规则要写准。

# ── org.json：反射构造，必须保留 ──────────────────────────────────────
-keep class org.json.** { *; }

# ── OkHttp ───────────────────────────────────────────────────────────
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }

# ── Kotlin 协程 ──────────────────────────────────────────────────────
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }

# ── 渠道实现保留（防 R8 误删） ──────────────────────────────────────
-keep class com.ribbon.gateway.channel.impl.** { *; }

# ── 数据类：字段名参与 JSON 序列化 ──────────────────────────────────
-keepclassmembers class com.ribbon.gateway.store.** {
    <fields>;
}

# ── QIMEI SDK 已随 Marvis 渠道移除 ──
