package com.ribbon.gateway.server

/**
 * 在途请求的阶段。
 *
 * 与 [InFlightOutcome] 分开：阶段是过程，结果是终点，混在一枚举会互相污染。
 * 用户看到「选号中」会去查账号池，而实际该等排队或调并发，两种处置完全不同。
 */
enum class InFlightPhase {
    /** 还没选定账号。窗口极短（一次 pick 的耗时）。 */
    SELECTING,

    /** 账号已选定，正在等并发许可。窗口可达数十秒，是用户真正该看到的那一段。 */
    QUEUING,

    /** 并发许可已拿到，请求已发出。 */
    REQUESTING,
}

/**
 * 请求结束后的结果。与 [InFlightPhase] 分开：阶段是过程，结果是终点。
 */
enum class InFlightOutcome {
    /** 成功。 */
    SUCCEEDED,

    /** 失败。 */
    FAILED,

    /** 本地未完成（超时/并发排队没排上/客户端断开）——不是上游故障。 */
    INCOMPLETE,
}
