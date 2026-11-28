package com.ribbon.gateway.net

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全局 HTTP 客户端。
 *
 * 一个实例复用整个进程 —— OkHttp 的连接池、线程池都是为复用设计的，
 * 每个渠道 new 一个会导致连接池互相独立，无法复用已建立的 TLS 连接。
 */
object Http {

    val client: OkHttpClient = OkHttpClient.Builder()
        // 连接 15 秒：上游服务端可能冷启动，太短会误判为不可达
        .connectTimeout(15, TimeUnit.SECONDS)
        // 读超时 60 秒：长对话生成可能慢，但不能无限等
        .readTimeout(60, TimeUnit.SECONDS)
        // 写超时 120 秒：500K 上下文请求体约 2MB，慢网络上传需要时间
        .writeTimeout(120, TimeUnit.SECONDS)
        // 调用超时 0 = 不限。流式响应的读超时单独控制
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
}
