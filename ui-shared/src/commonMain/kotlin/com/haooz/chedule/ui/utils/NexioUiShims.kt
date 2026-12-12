package com.haooz.chedule.ui.utils

import com.haooz.nexioui.motion.MORPH_EXIT_MILLIS

/**
 * 退出时**背景模糊**的单独对时。
 *
 * 为什么本地定义而不是直接用 NexioUI 的常量：
 * 上游 2026-12-11 的 `e9f767ec` 把 `tween(MORPH_EXIT_MILLIS)` 改成了
 * `tween(MORPH_EXIT_BLUR_MILLIS)`，但**那个常量并没有随 NexioUI 0.1.7 发布**
 * （0.1.7 出包于 12-10，提交在 12-11；上游自己的 CI 也因此是红的）。
 * 我们拿不到那个库版本，所以在本地补一个同名常量把构建接上。
 *
 * 取值 = 当前的 `MORPH_EXIT_MILLIS`（340ms），即**行为与上游改名前逐字一致** ——
 * 等上游真的发了带新常量的库版本，把这个文件删掉、恢复那条 import 即可。
 * 门禁「NexioUI 缺失常量本地垫片」盯着这一对，防止忘了删或忘了改回来。
 */
internal const val MORPH_EXIT_BLUR_MILLIS: Int = MORPH_EXIT_MILLIS
