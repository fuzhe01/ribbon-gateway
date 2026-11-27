# Ribbon 网关

多模型额度聚合与本地 OpenAI 兼容接口。

## 状态

骨架阶段。渠道层正在从 [XD Pool](https://github.com/XDTrees/dsh-xdpool)（MIT）移植协议逻辑到 Kotlin。

## 架构

```
ui/          Compose 界面（照搬旧项目，改 Service 接口）
channel/     渠道接口（三接口分离：身份/对话/凭据）
core/        日志、续期调度、全局状态
net/         HTTP、加密、签名（华为云等）
store/       账号与配置
```

## 与旧项目的区别

- 包名 `com.ribbon.gateway`
- 三接口分离，不再一个 Channel 接口装 40 个字段
- 单一日志入口（`RLog`），不再 9 种写法并存
- 单一令牌来源（`Tokens`），不再五套并存
- 续期有世代号与双档重试

## 参考

渠道协议逻辑来自 [XD Pool](https://github.com/XDTrees/dsh-xdpool) 的 `vendor/channel-pack/pack.js`（MIT）。
源码与出处保留在 `reference/xdpool/`。
