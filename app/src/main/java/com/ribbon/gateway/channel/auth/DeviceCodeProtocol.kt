package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.store.Account

/**
 * 设备码 / 授权轮询登录协议。
 *
 * 三种上游形状共用这一套：
 * - MiniMax：`verifyUri` + `userCode`，用户在浏览器里输码
 * - Qoder：`authorizeUrl` + flowId/flowSecret，用户点授权后服务端生成凭据
 * - WorkBuddy：`authUrl` + state，同上
 *
 * 渠道实现这个接口后把 `loginKind` 标成 `Channel.LoginKind.DEVICE_CODE`。
 */
interface DeviceCodeProtocol {

    /**
     * 启动流程，返回一个可反复轮询的会话。
     *
     * @throws Exception 初始化失败（网络、上游拒绝），消息直接展示给用户。
     */
    suspend fun start(): DeviceCodeSession
}

/**
 * 一次设备码会话。
 *
 * [poll] 由界面按 [intervalSec] 反复调用：返回 null 表示还没好，
 * 返回账号表示完成；抛异常表示这次登录已失败，界面停止轮询并显示原因。
 */
data class DeviceCodeSession(
    /** 用户要输入的码。没有码的渠道（Qoder / WorkBuddy）留空串。 */
    val userCode: String,

    /** 用户要打开的授权地址。 */
    val verifyUrl: String,

    /** 轮询间隔秒数。 */
    val intervalSec: Int = 5,

    /** 轮询函数。null = 未完成，非 null = 拿到账号。 */
    val poll: suspend () -> Account?,
)
