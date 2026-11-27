package com.ribbon.gateway.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * **唯一**的设计令牌来源。
 *
 * ## 旧项目的问题
 * `ap-aggregator-open` 里同时存在 **五套**令牌，彼此无引用关系：
 * ① `res/values/dimens.xml`（XML，下划线）
 * ② `WbTheme.kt` 的 `WbDimens`（Compose，驼峰）
 * ③ `SettingsTokens.kt` 的 `St*` 系列
 * ④ `GlassBottomBar.kt` 与 `LogTokens.kt` 的文件内私有常量
 * ⑤ `LiquidSegmentedBar.kt` 的文件内私有常量
 *
 * 结果是改一套不带动其它套，同一个间距在界面上各处长不一样。
 * **本项目只留这一个文件**，任何地方不许再定义尺寸/字号常量。
 *
 * ## 分组
 * - [Space]   间距
 * - [Radius]  圆角
 * - [Icon]    图标尺寸
 * - [Touch]   触控目标
 * - [Text]    字号
 *
 * 不需要「别名」如 `gapSm`/`gapMd` —— 直接写 `Space.sm`。
 * 旧项目同时存在 `sm` 和 `gapSm` 两个属性指向同一个值，读代码的人要确认它们是否等价，
 * 实际就是把一个概念拆成了两个入口。
 */
object Tokens {

    /**
     * 间距。**按语义分组，不按数字** —— 写代码的人该想的是「这是页边距还是元素间距」，
     * 不是「这个值是 12 还是 16」。
     */
    @Immutable
    object Space {
        /** 无间距。 */
        val none: Dp = 0.dp

        /** 极小：图标与文字之间、状态点与标签之间。 */
        val xxs: Dp = 2.dp

        /** 小：同组元素的紧密排列。 */
        val xs: Dp = 6.dp

        /** 常规：大多数元素间距。 */
        val sm: Dp = 8.dp

        /** 中：分组之间的间距。 */
        val md: Dp = 12.dp

        /** 大：页面区块之间的间距。 */
        val lg: Dp = 16.dp

        /** 特大：主要区块之间的间距。 */
        val xl: Dp = 24.dp

        /** 页面左右边距。 */
        val pageMargin: Dp = 16.dp

        /** 卡片内边距。 */
        val cardPadding: Dp = 16.dp

        /** 卡片之间的间距。 */
        val cardGap: Dp = 10.dp
    }

    /** 圆角。**只有 4 档**，不要创造新值。 */
    @Immutable
    object Radius {
        /** 小圆角：输入框、小标签。 */
        val input: Dp = 8.dp

        /** 中圆角：按钮、对话框。 */
        val button: Dp = 12.dp

        /** 大圆角：卡片、面板。 */
        val card: Dp = 16.dp

        /** 胶囊：开关、分段指示器。 */
        val pill: Dp = 999.dp

        /** 极细线：分隔线。 */
        val hairline: Dp = 1.dp
    }

    /** 图标尺寸。 */
    @Immutable
    object Icon {
        /** 导航栏图标。 */
        val nav: Dp = 25.dp

        /** 列表项图标。 */
        val list: Dp = 20.dp

        /** 头像 / 渠道图标。 */
        val avatar: Dp = 40.dp

        /** 操作按钮外框（含留白）。 */
        val box: Dp = 44.dp

        /** 小状态点。 */
        val dotSm: Dp = 6.dp

        /** 中状态点。 */
        val dotMd: Dp = 8.dp
    }

    /** 触控目标。**最小 44dp**，这是无障碍硬要求。 */
    @Immutable
    object Touch {
        /** 最小触控目标。 */
        val min: Dp = 44.dp

        /** 按钮。 */
        val button: Dp = 48.dp

        /** 列表行。 */
        val row: Dp = 52.dp
    }

    /**
     * 字号。**永远用 sp，不用 dp** —— dp 定义的字号在用户调大系统字体时不生效。
     *
     * 9 档。旧项目有 9 档但散落在各文件里，这里收敛到一处。
     */
    @Immutable
    object Text {
        /** 极小：辅助说明、时间戳。 */
        val micro: TextUnit = 11.sp

        /** 说明文字。 */
        val caption: TextUnit = 12.sp

        /** 标签、次要信息。 */
        val label: TextUnit = 13.sp

        /** 正文。 */
        val body: TextUnit = 14.sp

        /** 主要正文。 */
        val bodyLarge: TextUnit = 15.sp

        /** 小标题。 */
        val subtitle: TextUnit = 16.sp

        /** 标题。 */
        val title: TextUnit = 20.sp

        /** 大标题。 */
        val headline: TextUnit = 24.sp

        /** 特大数字（Hero 区）。 */
        val display: TextUnit = 52.sp
    }
}
