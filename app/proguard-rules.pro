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

# ── 渠道实现：全部按 id 反射/查表调用，类名不能混淆 ──────────────────
# 渠道注册走 ChannelRegistry，按字符串 id 查找；混淆后 id 与类名对不上。
-keep class com.ribbon.gateway.channel.impl.** { *; }

# ── 数据类：字段名参与 JSON 序列化 ──────────────────────────────────
-keepclassmembers class com.ribbon.gateway.store.** {
    <fields>;
}

# ── QIMEI SDK：Marvis 按类名/方法名反射调用（sdk.QimeiSDK / ao.d / codez.jni.X）──
-keep class com.tencent.qimei.** { *; }
-dontwarn com.tencent.qimei.**
