# Ribbon 网关 · 项目状态

> 最后更新：2026-11-27

## 规模

- **105 个 Kotlin 文件，26,950 行**
- **23 个渠道全部注册**

## 架构

```
channel/           渠道契约（三接口分离）
├── Channel.kt             身份与能力
├── ChatChannel.kt         对话
├── CredentialChannel.kt   凭据生命周期
├── ChannelCapabilities.kt 能力标识（集中）
├── ErrorClassifier.kt     错误分类（单一入口）
├── ChannelRegistry.kt     注册表
└── impl/                  23 个渠道实现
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

### 完整实现（对照 pack.js）

| 渠道 | 对话 | 额度 | 签到 | 续期 |
|---|---|---|---|---|
| CodeArts | ✓ | ✓ | ✓ | 待补 |
| AutoClaw / AutoClawCN | ✓ | ✓ | ✓ | ✓ |
| WorkBuddy | ✓ | ✓ | ✓ | ✓ |
| WorkBuddyIntl | ✓ | ✓（复用） | 无（国际版） | — |
| TRAE | ✓ | ✓ | ✓ | 无（长期有效） |
| Gemini | ✓ | ✓ | 无（自动重置） | ✓ |
| MiniMax | ✓ | ✓ | ✓ | ✓ |
| Qoder / QoderCN | ✓ | ✓ | ✓ | ✓ |
| Cline | ✓ | ✓ | 无（按量计费） | ✓ |
| Lobsterai | ✓ | ✓ | ✓ | ✓ |
| Raccoon | ✓ | ✓ | ✓ | ✓ |

### 参考实现缺失（不编造端点）

| 渠道 | 原因 |
|---|---|
| Accio / Astudio / Doubao | pack.js 无模块 |
| Magicrew / MagicrewIntl | pack.js 无模块 |
| Marvis | pack.js 无模块 |
| MonkeyCode / MonkeyCodeIntl | pack.js 无模块 |
| ZCode / Loomy | 有模块但无积分实现 |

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

1. **CI 编译未通过** —— UI 照搬后仍有 Unresolved，需要真实编译错误定位
2. **渠道专属任务页暂缓** —— 8 个页面在 `/tmp/ribbon-deferred/`，
   依赖旧项目 `upstream.XxxClient` 的 40+ 方法
3. **CodeArts 续期未实现** —— `refresh()` 返回 null
4. **8 个渠道的额度/签到** —— 参考实现缺失，需实测抓包
5. **短信/设备码登录** —— 协议层已定义，渠道实现待补
