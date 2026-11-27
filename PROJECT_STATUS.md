# Ribbon 网关 · 项目状态

> 最后更新：2026-11-28

## 规模

- **133 个 Kotlin 文件，46,276 行**
- **27 个渠道全部注册**（见 `channel/ChannelRegistry.kt`）

## 构建

本机**没有 JDK 和 Android SDK**，编译验证只能走 GitHub Actions：

```bash
cd /sdcard/AI工作区/ribbon-gateway
git add -A && git commit -m "<说明>"
# push 由 verifier 负责，Lead 不直接 push
```

工作流 `.github/workflows/android-build.yml` 跑 `./gradlew assembleDebug --no-daemon --stacktrace`。
产物 artifact `ribbon-gateway-debug`，下载到 `/sdcard/Download/DSH-Go/`。

**没装到手机能起，不算做完。**

## 验收标准与坑

动手前先读 [AGENTS.md](./AGENTS.md)。七条用户下达的验收标准、27 条会静默出错的坑
都在那里，优先级高于本文。

## 架构

```
channel/           渠道契约（三接口分离）
├── Channel.kt             身份与能力
├── ChatChannel.kt         对话
├── CredentialChannel.kt   凭据生命周期
├── ChannelCapabilities.kt 能力标识（集中）
├── ErrorClassifier.kt     错误分类（单一入口）
├── ChannelRegistry.kt     注册表
└── impl/                  27 个渠道实现
    └── auth/              登录协议（轮询/PKCE/短信接口）

core/              基础设施
├── RLog.kt                唯一日志入口
├── RefreshScheduler.kt    续期调度（1h 提前 + 抖动 + 双档重试 + 世代号）
└── TimeSource.kt          唯一时间入口

net/               网络
├── Http.kt                OkHttp 单例
├── Crypto.kt              SHA256/HMAC/pctEncode
├── HuaweiSigner.kt        华为云签名（5 头 + 尾斜杠）
└── SseParser.kt           SSE 拆帧（全渠道共用）

server/            网关
├── GatewayServer.kt       HTTP 服务（只收/鉴权/分发）
├── Router.kt              选号（模型解析 + 熔断）
├── Forwarder.kt           转发（SSE + 错误归一）
├── GatewayRuntime.kt      运行时状态（替代旧静态全局）
└── InFlight.kt            在途请求

store/             存储
├── Account.kt             账号模型
├── AccountPool.kt         账号池（原子写）
├── AccountStore.kt        UI 兼容层
├── RoutingGroups.kt       路由组
└── StickySession.kt       会话粘性

data/              数据层
├── ModelCatalog.kt        模型目录
├── ModelProbe*.kt         模型探测
├── DailyLogStore.kt       每日统计（天 + 小时双粒度）
├── CircuitBreaker.kt      熔断器
├── ConcurrencyGate.kt     并发限流
├── StrategyPrefs.kt       策略偏好
└── ...

ui/                界面
├── MainActivity.kt        入口（5 个 tab）
├── LoginDialog.kt         登录弹窗（三种方式）
├── LoginPanels.kt         登录面板
├── WebLoginActivity.kt    内置浏览器（2308 行）
└── screen/                各页面
```

## 渠道实现状态

### 登录方式（27 个渠道）

每个渠道的 `loginKind` 都按真源（旧项目或参考项目）判定，出处行号写在渠道文件注释里。

| 登录方式 | 渠道 |
|---|---|
| **SMS** | AutoClaw、AutoClawCN、Loomy、Raccoon |
| **OAUTH** | CodeArts、Trae、Qoder、QoderCN、Dumate、MiniMax、QwenOffice、Gemini、Lobsterai、ZCode、Marvis、WorkBuddy、WorkBuddyIntl |
| **DEVICE_CODE** | Cline |
| **COOKIE** | Astudio、Xfyun、Doubao、Meoo |
| **BROWSER** | Accio、Magicrew、MagicrewIntl、MonkeyCode、MonkeyCodeIntl |

BROWSER 的四个渠道，两个真源都没有可用凭据通道（roster 只标 `paste`，用户禁用粘贴），
只能走内置浏览器抓登录态。

### 完整实现

| 渠道 | 对话 | 额度 | 签到 | 续期 |
|---|---|---|---|---|
| AutoClaw / AutoClawCN | ✓ | ✓ | ✓ | ✓ |
| CodeArts | ✓ | ✓ | ✓ | ✓ |
| WorkBuddy / WorkBuddyIntl | ✓ | ✓ | ✓（国际版无） | ✓ |
| Trae | ✓ | ✓ | ✓ | 无（长期有效） |
| Gemini | ✓ | ✓ | 无（自动重置） | ✓ |
| MiniMax | ✓ | ✓ | ✓ | ✓ |
| Qoder / QoderCN | ✓ | ✓ | ✓ | ✓ |
| Cline | ✓ | ✓ | 无（按量计费） | ✓ |
| Lobsterai | ✓ | ✓ | ✓ | ✓ |
| Raccoon | ✓ | ✓ | ✓ | ✓ |
| Loomy | ✓ | ✓ | 无（服务端自动发） | 无 |
| Dumate | ✓ | ✓ | ✓（成长计划） | ✓ |
| QwenOffice | ✓ | ✓ | 无 | 无 |
| ZCode | ✓ | ✓ | 无（要阿里云 captcha） | 无（到期重登） |
| Xfyun / Astudio | ✓ | ✓ | ✓ | ✓ |
| Meoo | ✓ | ✓ | 无（服务端自动发） | 无 |
| Doubao | ✓ | 待实测端点 | 无 | 无 |

### 端点缺失（不编造，返回 null）

| 渠道 | 缺什么 | 原因 |
|---|---|---|
| Accio | 额度 / 签到 / 续期 | 两个真源都没有实现 |
| Magicrew / MagicrewIntl | 额度 / 签到 / 续期 | 两个真源都没有实现 |
| Marvis | 续期 | 旧项目新端点要 qimei 指纹，未实测通 |
| Doubao | 额度 | 参考项目依赖的 `doubao-upstream.ts` 不在参考目录，留了调参口 |

**这些渠道的 credits/checkin 返回 null 并在注释里注明原因。**
编造端点会发出真实请求拿到 404，比「不显示额度」更难排查。

## 与旧项目的对比

| 旧项目（ap-aggregator-open） | 新项目（Ribbon） |
|---|---|
| Channel 接口 40+ 字段 | 三接口 + 能力数据类 |
| 9 种日志写法 | RLog 单入口 |
| 5 套令牌并存 | WbDimens 单来源 |
| 17 处 classifyError | ErrorClassifier 单处 |
| 13 处 SSE 解析 | SseParser 单处 |
| AccountStore 2620 行 | AccountPool 200 行 + 兼容层 |
| GatewayServer 3673 行（8 件事） | 5 个类各司其职 |
| 静态全局状态 25 字段 | GatewayRuntime 实例 |

## 已知待办

1. **MonkeyCode 登录** —— 两个真源都没有，第三个参考项目
   `/sdcard/AI工作区/magpie-monkeycode/` 有账号密码登录（含 PoW 验证码），待复刻
2. **Accio / Magicrew×2 的额度与签到** —— 两个真源都没有端点，需实测抓包
3. **Doubao 额度端点** —— 参考项目依赖的 `doubao-upstream.ts` 不在参考目录，
   拿到后填 `ChannelTuningPage` 的 `epCredits` 即可生效
4. **Marvis 续期** —— 旧项目新端点要 qimei 指纹，无实测结论
5. **渠道专属任务页** —— 已接 buddy / dumate / raccoon / xfyun，
   其余渠道暂无活动任务，无需入口
