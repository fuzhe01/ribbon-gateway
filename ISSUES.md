# 用户报障清单（2026-11-28）

> 16 条用户报障已全部修复或定位（见下表）。随后用户要求 0→1 全面重审，
> 三路审计（核心链路 50 条 / 渠道 21 个 / UI+构建 34 条）已完成，
> 修复按四个互不重叠写范围派单进行中：gateway-fixer / channel-p0-fixer /
> store-keepalive-fixer / ui-fixer，Qoder/QoderCN 协议重写排队。
>
> 审计总结论：net 加密/签名/SSE、数据模型、接口契约、RLog 可信；
> GatewayServer/AccountPool/AccountStore/RefreshScheduler 骨架对需大修；
> **账号健康状态、后台任务执行、每日统计持久化、策略设置消费四层从未接上**
> （接口和 UI 都在、执行层空缺）——印证「从搭建开始都有问题」。

| # | 症状 | 涉及渠道/位置 | 初步怀疑点（待用户说明后核实） | 状态 |
|---|---|---|---|---|
| 1 | 登录弹窗关闭不掉 | 千问办公（qwen_office），LoginDialog/BrowserLoginPanel | onDismiss 路径没生效或状态卡住 | 待说明 |
| 2 | 输手机号点「获取验证码」后自动跳出「已获取登录凭据」，但没有账号（没完成登录就弹成功） | 短信登录渠道（SMS 面板） | sendCode 的返回被当成登录成功；或回调提前触发 resolveBrowserLogin | 待说明 |
| 3 | 内置浏览器触发人机校验（CAPTCHA），要求把 WebView 环境改好 | WebLoginActivity | WebView UA/指纹被风控识别 | 待说明 |
| 4 | Trae 授权页一直「认证中…正在验证身份」 | Trae OAuth（TraeLogin.kt / WebLoginActivity） | 轮询/回调没接上，或授权页在等外部条件 | 待说明 |
| 5 | 登录账号后一直显示「查询余额」 | credits() 拉取（AccountPool/UI 额度卡片） | 请求挂起无超时，或端点不通时 UI 不落地失败态 | 待说明 |
| 6 | App 桌面图标是默认安卓机器人，没有自己的图标 | res/mipmap 启动图标 | APK 里资源齐全（anydpi-v26 adaptive + 各密度 PNG），前景是白色 S 形矢量；疑似 launcher 缓存或前景/背景对比度问题，需真机核对 | 已初查 |
| 7 | WorkBuddy 国内版/国际版点登录弹「授权流程还没接上」 | WorkBuddyChannel / WorkBuddyIntlChannel → BuddyLogin | 代码已实现 OAuthProtocol（start/complete 委托 BuddyLogin），Toast 来自 LoginDialog OAUTH 分支 failed=true，即 proto.start() 抛错或返回 null——大概率 fetchState 网络/端点失败被 runCatching 吞掉只剩笼统提示 | 已初查 |
| 8 | Raccoon 短信登录「发送失败 HTTP 400」，图形验证码结果输入框存在但发码仍 400 | RaccoonChannel SmsProtocol.sendCode | sendCode 把 captcha_param 原样放进 body；截图里用户没填滑块结果就点了发送（空串），且 HTTP 400 时直接抛「HTTP 400」不带响应体原因。需核对：①空 captcha 应前置拦截并提示先完成滑块；②400 响应体里的业务码要透出；③滑块结果的获取入口是否真的能用 | 已初查 |
| 9 | AutoClaw 国际账号卡片额度显示「-1」 | ChannelCards.creditOf / CreditSummary | 根因已定位：creditOf 的 `d != null` 分支不判 `d.total < 0`，直接 `chNum(d.total)` 显示。CreditSummary 默认 total=-1.0（未知语义），failed=true 且 total=-1 的快照（AccountStore:174 写入）会走进 d!=null 分支显示 -1，而不是走 creditFailed 分支显示「没查到」。修法：d!=null 且 d.total<0 时落到失败/未知分支 | 根因已定位 |
| 10 | Loomy「积分与邀请」入口打不开/没接入；AutoClaw「一次性任务」同样缺页 | AutomationPage.kt when 分发 | 根因已定位：ChannelsPage:802 把 loomy 导向 openAutomation="loomy"，但 AutomationPage:58 的 when 只有 buddy/dumate/raccoon/xfyun 四分支，loomy 和 autoclaw 都落 else EmptyBlock「该渠道暂无活动任务」。真源齐全：旧项目 LoomyClient.kt 有 redeemCode(:609)/activateWithCode(:665)/fetchTasks(:462)/completeTask(:506)/pointsBalance(:712)，LoomyRedeemPage.kt 有整页 UI 可参照。需在新项目补 LoomyAutomation + AutoClawAutomation 两个分支及渠道侧方法 | 根因已定位 |
| 11 | 27 个渠道图标要求：不做任何裁剪、不要变色（去掉品牌色底 tint）、只要圆角 | ChannelCards.ChannelAvatar(:82) | 现状：Box 背景铺 brandColor 12% 透明 tint + Image 加 padding(xs) 内缩 + ContentScale.Fit。用户裁决：图标原图直接铺满圆角容器，无 tint 背景、无内边距。修法：去掉 background(tint) 与 padding，保留 clip(圆角)，Image size=size + ContentScale.Crop 不需要（原图方形，Fit 即铺满）；无图标渠道的字母兜底保留原样 | 用户已裁决 |
| 12 | 渠道名重复定义：标题带「国际/国内版」后缀，副标题又重复一遍（MonkeyCode 国际 / MonkeyCode · 国际；千问办公 / 阿里 · 千问办公）。要求：区服后缀挪到副标题，标题只留产品名，所有渠道统一 | 各渠道 displayName / vendor | 盘点：AutoClaw 国际/国内、Qoder 国际版/国内版、WorkBuddy 国内版/国际版、MonkeyCode 国际（vendor 已带区服）、MagiCrew 国际（vendor 已带区服）、超级麦吉（vendor=Magicrew · 国内）、千问办公（vendor 重复产品名）。修法：displayName 去区服后缀；vendor 统一「厂商 · 区服」形态（如 智谱 · 国际 / 阿里云 · 国内版 / 腾讯 · 国内版 / MonkeyCode · 国际），产品名与厂商相同的（MonkeyCode/千问办公）vendor 不再重复产品名。注意 displayName 被登录弹窗/账号昵称兜底引用，改后同产品两区服在弹窗里靠 vendor 区分 | 用户已裁决 |
| 13 | 深度校验「根本没任何动作」、准确率不达标（AStudio 9 个模型报可用 2/9 未开通 6 无法判定 1，与实际不符） | ModelProbeRunner.probeOne / AstudioChannel.chat | 疑点：①probeOne 发 max_tokens=1 的 "hi"，Streaming 一开流就 close 判 OK——没读首帧，业务错误 JSON 混在流里也判 OK；②Failed 分类依赖 ErrorKind，AStudio 的 403 11200（无有效订单）若被归成 PolicyBlocked→NO_ACCESS 是对的，但「未开通 6」可能是探测请求本身构造不对（缺 base_url 按模型分域、缺 headers）导致整批误判；③校验结果弹窗只有汇总没有逐模型明细，用户看不到哪个模型什么原因。需真机抓探测请求核对 | 待核实 |
| 14 | 模型列表全是内部 id（xopglm52/xopqwen36v35b…），没有可读名；免费标签全是收费模型 | AstudioChannel.fetchModels / ModelsPage.buildItems | 根因已定位：①新 fetchModels 只返回 List<String>（纯 id），把旧项目 XfyunClient.kt:449 的 name/display_name 提取和 point_multiplier→credits 映射全丢了；②buildItems:424 `free = quotaFree || entry?.isFree == true || creditsText.isBlank()`——元数据缺失（creditsText 空）被当成免费，方向反了：未知应显示「未知」或不标，不是免费。修法：fetchModels 恢复带元数据的返回（或渠道内写入 ModelCatalog），照旧项目取 name + point_multiplier；free 判定去掉 creditsText.isBlank() 兜底 | 根因已定位 |
| 15 | 渠道增删：删除有道（Lobsterai），加上果办（OfficeAce）。当前注册表 27 个里没有果办 | ChannelRegistry / channel/impl/ | 真源齐全：旧项目 OfficeAceClient.kt（1407 行），id=officeace，displayName=果办，vendor=华为云 · OfficeAce，loginKind=OAUTH（auth/state 32位hex state + DPoP + 时钟偏差探测），续期 oneShot 1h，supportsCheckin/Credits=true，iconName=ic_ch_officeace（图标资源已在新项目 res 里）。删除 Lobsterai：注册表行 + LobsteraiChannel.kt + LoginDialog loginUrlOf 分支 + ChannelTuningPage 分支 + 相关引用。加果办按 AGENTS.md 五节两步：impl 写实现 + register 一行，UI 自动生成 | 用户已裁决 |
| 16 | 移除全部国际渠道 + 删「全部/国内/国际」切换条，注意残留 | ChannelRegistry / ChannelsPage RegionBar / Channel.Region | 6 个 INTL 渠道：accio、cline、gemini、magicrew-intl、monkeycode-intl、workbuddy（WorkBuddyIntl）。加 Lobsterai 共删 7，增果办 1，27→21。残留面：注册行、loginUrlOf、ChannelTuningPage、CookieCredential/BuddyLogin 表项、AccountDetailView 特判、孤儿图标 PNG、Channel.Region 枚举与 CN 声明。channel-swap-fixer 负责 | 用户已裁决 |

## 备注

- 问题 2 与 AGENTS.md 坑 2（假账号）相关：任何「没登录就出凭据」的路径都要查。
- 问题 3 涉及 WebView 环境（UA、webdriver 标志、语言/时区一致性）。
- 问题 7 的 Toast 文案掩盖了真实错误：`runCatching { proto.start() }.getOrNull()` 把异常吞了，应把失败原因带出来（AGENTS.md 7.6 错误要能指导下一步）。
- 修复顺序等用户逐条说明后定。