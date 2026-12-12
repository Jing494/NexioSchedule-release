package com.haooz.chedule.data.platform

/**
 * 课程提醒的平台能力抽象。
 *
 * companion 中的 KEY_/IN_CLASS_TIMING_/MODE_ 常量须与 Android 侧实现同值。
 */
interface ReminderController {

    /** 启动或刷新提醒服务；内部按当前开关对账，多余的提醒会被清掉。 */
    fun startReminderService()

    /** 停止提醒服务并清除已排期的提醒与通知。 */
    fun stopReminderService()

    /** 课中提醒总开关（超级岛 / 原生实况共用）。 */
    fun isInClassEnabled(): Boolean

    /** 提醒时机：0=全程，1=距下课。 */
    fun getInClassTimingMode(): Int

    /** 距下课提醒的分钟数，范围 0..60。 */
    fun getInClassLeadMinutes(): Int

    /** 能否发布 API 36+ 的实况通知。 */
    fun canPostPromotedNotifications(): Boolean

    /** 是否已授予 POST_NOTIFICATIONS 权限。 */
    fun hasNotificationPermission(): Boolean

    /** 是否已授予免打扰访问权限。 */
    fun isDndPermissionGranted(): Boolean

    /** 该平台能否改写系统勿扰状态。 */
    fun supportsDnd(): Boolean = false

    /**
     * 是否有「去系统设置页授权」的权限清单：通知 / 精确闹钟 / 电池优化 / 勿扰 / 自启动。
     *
     * 只有 Android 有这些系统开关。iOS / 桌面 / 鸿蒙没有可授予项，若仍渲染这张卡，
     * 就等于永久挂着一行排不掉的「N 项待处理」，点进去也没有任何系统页可跳。
     */
    val supportsPermissionChecklist: Boolean get() = false

    /** 设备是否支持超级岛（非 HyperOS 返回 false）。 */
    fun isIslandSupported(): Boolean

    /** 平台是否有实时活动容器（iOS 26+），与超级岛探测独立。 */
    fun supportsLiveActivity(): Boolean = false

    /**
     * 超级岛缩略态 B 区（课前 / 课中右侧那一块）该用哪个模式。
     *
     * 课前与课中是**同一块区域**，但历史上是两个独立下拉、课中那个默认是静态「正在上课」，
     * 于是"课前在跳秒、上课后变静态文案"被用户读成"下课倒计时飞了"。
     * 规则：用户显式选过就听用户的；没设过（-1）跟随课前 B 区。
     *
     * ★ 两边的**值空间不同**，不能把课前那个值直接透传过去：
     *   · 课前 B 区：0=课程名称 / 1=上课地点 / 2=倒计时（三个选项）
     *   · 课中 B 区：0=正在上课 / 1=距下课倒计时（这块区域只放得下这两个）
     *   所以"跟随课前"要**翻译**：课前是倒计时(2) → 课中给 1（距下课倒计时）；
     *   其余（课程名称/上课地点，课中放不下）→ 课中给 0（正在上课）。
     *   直接把 1 或 2 透传会让课中落到不存在的模式上（when 没 else 就会走空）。
     *
     * ★ 判定**只此一处**：设置页（ui-shared）与 androidApp 的 IslandNotificationHelper 都调它，
     *   谁也别再裸读 prefs 各写一套 —— 这两边过去各写一套正是那个 bug 的根因。
     * 默认实现即完整语义，平台侧不需要重写。
     *
     * @param inClassMode 课中 B 区**显式**选择；没设过必须传哨兵 -1（不是 0，0 是"正在上课"）。
     */
    fun effectiveInClassRightMode(preClassMode: Int, inClassMode: Int): Int =
        resolveInClassRightMode(preClassMode, inClassMode)

    /** Shizuku 服务是否在运行。 */
    fun isShizukuRunning(): Boolean

    /** Shizuku 是否已授权本应用。 */
    fun isShizukuAuthorized(): Boolean

    /** 请求 Shizuku 授权，true 表示已授权。 */
    fun requestShizukuPermission(onResult: (Boolean) -> Unit)

    /** 静音档是否需要 Shizuku 才能写入。 */
    fun silentModeNeedsShizuku(): Boolean = false

    /** 是否允许设置精确闹钟。 */
    fun canScheduleExactAlarms(): Boolean

    /** 本应用是否已加入电池优化白名单。 */
    fun isIgnoringBatteryOptimizations(): Boolean

    /** 当前系统是否有「实况通知」设置入口（Android = SDK 36+）。 */
    val supportsPromotedNotifications: Boolean

    /**
     * 本平台有没有「通知 / 超级岛 / 实时动态测试」页可测的场景。
     *
     * 默认 false：桌面/iOS 没有 Android 的通知通道、超级岛与实时动态，设置页据此
     * **整个不渲染**那个入口 —— 别让用户点进一个空页面（照 [supportsLiveActivity] 的先例，
     * 平台侧不需要重写；Android 实现返回 true）。
     *
     * ⚠ 接口属性不能写初始化式（`val x: Boolean = false` 在接口里编不过），默认值用默认 getter。
     */
    val supportsReminderTestPage: Boolean get() = false

    // —— 提醒体检（只读；默认实现按「查不到 = 不报故障」处理，与体检卡的兜底一致）——

    /**
     * 提醒通道的创建 / 停用状态。**列表里的 null 元素 = 该通道还没建出来** ——
     * 与「被用户停用」是两回事：全新安装时通道尚未创建（Application 启动才建），
     * 报成「N 个通道被停用」就是假警报（真机踩过）。
     *
     * 默认空列表 = 该平台没有 Android 的通知通道概念（桌面/iOS 体检按正常显示）。
     */
    fun notificationChannelStates(): List<ReminderChannelState?> = emptyList()

    /** 系统当前是否处于勿扰 / 静音（与 App 自己的「上课勿扰」无关；读不到按 false） */
    fun isSystemDndActive(): Boolean = false

    /** 系统是否限制了本应用的后台运行（自启动体检项；读不到按 false） */
    fun isBackgroundRestricted(): Boolean = false

    // —— 权限 / 系统设置页（onResult 在返回后触发）——

    /** 申请 POST_NOTIFICATIONS 通知权限（授权弹窗），回调 granted */
    fun requestNotificationPermission(onResult: (granted: Boolean) -> Unit)

    /** 打开免打扰访问权限设置页。 */
    fun openNotificationAccessSettings(onResult: () -> Unit)

    /** 打开实况通知设置页。 */
    fun openPromotedNotificationSettings(onResult: () -> Unit)

    /** 打开精确闹钟授权页。 */
    fun openExactAlarmSettings(onResult: () -> Unit)

    /** 打开电池优化授权页。 */
    fun openBatteryOptimizationSettings(onResult: () -> Unit)

    /** 打开应用详情设置页。 */
    fun openAppDetailsSettings(onResult: () -> Unit)

    companion object {
        const val KEY_IN_CLASS = "in_class_reminder_enabled"
        const val KEY_IN_CLASS_TIMING_MODE = "in_class_timing_mode"
        const val KEY_IN_CLASS_LEAD_MINUTES = "in_class_lead_minutes"

        const val IN_CLASS_TIMING_FULL = 0
        const val IN_CLASS_TIMING_BEFORE_END = 1

        const val MODE_DND = 0
        const val MODE_SILENT = 1
        const val MODE_PRIORITY = 2

        /**
         * 岛 B 区联动的**唯一**实现（纯函数，无状态）。
         *
         * 接口默认实现 [effectiveInClassRightMode] 委托到这里；设置页（外观浮层）直接调本函数 ——
         * 那边没有 [ReminderController] 实例，但判定口径必须与岛侧完全一致。
         *
         * 规则：用户显式选过（>=0）就听用户的；没设过（-1）跟随课前。
         * ★ 两边值空间不同，不能直接透传：课前 0/1/2（课程名/地点/倒计时），
         *   课中只放得下 0（正在上课）/1（距下课倒计时）。所以「跟随课前」要翻译：
         *   课前是倒计时(2) → 课中 1；其余 → 课中 0。
         */
        fun resolveInClassRightMode(preClassMode: Int, inClassMode: Int): Int =
            if (inClassMode >= 0) inClassMode else if (preClassMode == 2) 1 else 0
    }
}

/**
 * 一条通知通道的体检状态（只有 Android 有「通道」概念）。
 * 列表里用 **null** 表示「通道尚未创建」，见 [ReminderController.notificationChannelStates]。
 */
data class ReminderChannelState(
    /** 通道 id（Android = NotificationChannel.id） */
    val id: String,
    /** 用户是否把这个通道停用了（importance == NONE） */
    val disabled: Boolean,
)

/**
 * 桌面/iOS 的空实现：探测返回 false / 0，发起类方法不动作，权限类回调按「被拒绝」（granted=false），
 * 让页面走到原有的引导文案分支。
 */
object NoopReminderController : ReminderController {
    override fun startReminderService() = Unit
    override fun stopReminderService() = Unit
    override fun isInClassEnabled(): Boolean = false
    override fun getInClassTimingMode(): Int = ReminderController.IN_CLASS_TIMING_FULL
    override fun getInClassLeadMinutes(): Int = 10
    override fun canPostPromotedNotifications(): Boolean = false
    override fun hasNotificationPermission(): Boolean = false
    override fun isDndPermissionGranted(): Boolean = false
    override fun isIslandSupported(): Boolean = false
    override fun isShizukuRunning(): Boolean = false
    override fun isShizukuAuthorized(): Boolean = false
    override fun requestShizukuPermission(onResult: (Boolean) -> Unit) = onResult(false)
    override fun canScheduleExactAlarms(): Boolean = false
    override fun isIgnoringBatteryOptimizations(): Boolean = false
    override val supportsPromotedNotifications: Boolean get() = false
    override fun requestNotificationPermission(onResult: (granted: Boolean) -> Unit) = onResult(false)
    override fun openNotificationAccessSettings(onResult: () -> Unit) = Unit
    override fun openPromotedNotificationSettings(onResult: () -> Unit) = Unit
    override fun openExactAlarmSettings(onResult: () -> Unit) = Unit
    override fun openBatteryOptimizationSettings(onResult: () -> Unit) = Unit
    override fun openAppDetailsSettings(onResult: () -> Unit) = Unit
}
