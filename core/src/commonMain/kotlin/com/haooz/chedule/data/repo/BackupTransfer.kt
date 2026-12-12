package com.haooz.chedule.data.repo

import com.haooz.chedule.data.backup.AGENDA_ITEMS_KEY
import com.haooz.chedule.data.backup.decodeCourses
import com.haooz.chedule.data.backup.decodeScheduleFolders
import com.haooz.chedule.data.backup.decodeStringList
import com.haooz.chedule.data.backup.encodeAgendaItems
import com.haooz.chedule.data.backup.encodeCourses
import com.haooz.chedule.data.backup.encodeScheduleFolders
import com.haooz.chedule.data.backup.encodeStringList
import com.haooz.chedule.data.backup.encodeTimeConfig
import com.haooz.chedule.data.backup.ensureEmptyScheduleCourseEntries
import com.haooz.chedule.data.backup.isAgendaItemsTextValid
import com.haooz.chedule.data.backup.normalizeFullScheduleBackup
import com.haooz.chedule.data.backup.parseLongIdList
import com.haooz.chedule.data.backup.parseTimeConfigSnapshotOrNull
import com.haooz.chedule.data.backup.shouldPreserveRestoredFolderMembership
import com.haooz.chedule.data.backup.validateSingleScheduleCourseData
import com.haooz.chedule.data.backup.weekNotes
import com.haooz.chedule.data.backup.withValidatedFullScheduleBackup
import com.haooz.chedule.data.holiday.HolidayManager
import com.haooz.chedule.data.holiday.TeachingWeekReorganizationRule
import com.haooz.chedule.data.model.Course
import com.haooz.chedule.data.model.TeachingWeekReorganization
import com.haooz.chedule.data.model.TimeConfig
import com.haooz.chedule.data.model.truncateNote
import com.haooz.chedule.data.platform.NexioLog
import com.haooz.chedule.data.repo.CourseRepository.Companion.KEY_CURRENT_SCHEDULE_ID
import com.haooz.chedule.data.repo.CourseRepository.Companion.KEY_DEFAULT_FOLDER_MIGRATED
import com.haooz.chedule.data.repo.CourseRepository.Companion.KEY_SCHEDULE_FOLDERS
import com.haooz.chedule.data.repo.CourseRepository.Companion.KEY_SCHEDULE_NAMES
import com.haooz.chedule.data.repo.CourseRepository.Companion.MAX_TOTAL_WEEKS
import com.haooz.chedule.data.repo.CourseRepository.Companion.SCHEDULE_KEY_PREFIX
import com.haooz.chedule.data.repo.CourseRepository.Companion.normalizeClassStartDate
import com.haooz.chedule.data.repo.CourseRepository.Companion.parseFlexibleDate
import com.haooz.chedule.data.storage.AppStorage
import com.haooz.chedule.data.storage.CourseRowAnchor
import com.haooz.chedule.data.storage.KeyValueEditor
import com.haooz.chedule.data.storage.StoredFolder
import com.haooz.chedule.data.storage.StoredTimeConfig
import com.haooz.chedule.data.util.toJsonElement
import com.haooz.chedule.data.util.todayLocalDate

/**
 * 全量备份导出/恢复与单课表导入：只在键值快照与实体表间搬运，格式定义见 ScheduleBackup。
 * 只带走课表内容键（[isScheduleContentKey]）；恢复后立刻重建实体表。
 */
internal class BackupTransfer(private val host: RepoHost) {

    // ── 本 fork 与上游的**故意分歧**（每次跟上游都会撞这里，见 LOCAL-CHANGES §三）──
    //
    // 上游把「全量备份」定义成"课表数据 + 节假日/调休"，有意把搭配/外观、提醒/勿扰/小组件
    // 这些**应用功能设置**挡在外面。本 fork 选择**带上全部用户设置** —— 换设备或重装后，
    // 课前提醒 / 超级岛开关 / 勿扰 / 假期余额 / 返校准备清单 / 小部件档位 / 搭配外观
    // 不该静默回到默认值（当初就是"恢复了但设置全变了、还不报错"才改的）。
    //
    // 必须用**黑名单**而不是白名单：上游的 isScheduleContentKey 只认带 schedule_/time_config_
    // 前缀的键，于是所有**不带前缀的用户设置**都进不了备份。
    //
    // 刻意**不**进备份的：countdown_state（瞬时）、weather_prefs（缓存）、
    // stats_prefs（上报计数）、notice_prefs（公告已读）、webdav_config（含凭据）。
    private val BACKUP_EXTRA_PREFS = listOf(
        "app_preferences",       // 触感反馈 / 隐私同意 / 隐藏背景
        "app_theme_prefs",       // 主题模式（浅色 / 深色 / 跟随系统）
        "appearance_settings",   // 搭配外观（独立成文件；不进它就会丢外观）
        "course_reminder_prefs", // 课中提醒 / 岛 B 区模式 / 展开光效
        "update_settings",       // 更新通道 / 下载源
        "edu_import_prefs",      // 教育导入仓库地址
    )

    /** 其它 prefs 文件在备份里用 prefs@<文件>@<键> 命名空间，键撞名也不会互相覆盖。 */
    // 类内不能用 const val（只能放顶层 / object / companion）；这里就是个私有常量字面量。
    private val BACKUP_PREFS_TAG = "prefs@"

    /** 唯一不进备份的本地状态：迁移标记由恢复流程按 preserveFolderMembership 重新决定。 */
    private fun isExcludedLocalState(key: String): Boolean = key == KEY_DEFAULT_FOLDER_MIGRATED

    /** 一个键值对的通用归一键：列表一律按 StringSet 序列化，与既有备份格式一致。 */
    private fun MutableMap<String, Any>.putNormalized(key: String, value: Any?) {
        when (value) {
            is String -> this[key] = value
            is Int -> this[key] = value
            is Boolean -> this[key] = value
            is Float -> this[key] = value
            is Long -> this[key] = value
            is Set<*> -> {
                @Suppress("UNCHECKED_CAST")
                this[key] = (value as Set<String>).toList()
            }
        }
    }

    /** 导出一份全量备份：课表数据 + 节假日/调休。 */
    fun exportAllPreferences(): Map<String, Any> {
        val names = host.getScheduleNames()
        val result = mutableMapOf<String, Any>()
        for ((key, value) in host.prefs.all()) {
            if (!isScheduleContentKey(key)) continue
            when (value) {
                is String -> result[key] = value
                is Int -> result[key] = value
                is Boolean -> result[key] = value
                is Float -> result[key] = value
                is Long -> result[key] = value
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    result[key] = (value as Set<String>).toList()
                }
            }
        }
        // ★ fork：除课表内容外的**全部用户设置**也一并导出（黑名单，见 BACKUP_EXTRA_PREFS 上方说明）。
        // 放在这里而不是并进上面的循环，是为了让"课表内容键"这条上游语义保持原样可读：
        // 上面那段是上游代码，下面这段是本 fork 追加的。
        for ((key, value) in host.prefs.all()) {
            if (isScheduleContentKey(key)) continue
            if (isExcludedLocalState(key)) continue
            result.putNormalized(key, value)
        }
        // 其它用户设置文件一并导出：这些文件以前完全不进备份 ——
        // 换设备/重装后触感、材质等级、主题、课中提醒、岛 B 区模式、更新通道等会悄悄回到默认值。
        for (fileName in BACKUP_EXTRA_PREFS) {
            val store = runCatching { AppStorage.store(fileName) }.getOrNull() ?: continue
            for ((key, value) in store.all()) {
                result.putNormalized("$BACKUP_PREFS_TAG$fileName@$key", value)
            }
        }

        // 键不在 prefs 里也要有：恢复方靠这两个键判断「有哪些课表、当前看的是哪张」
        if (KEY_SCHEDULE_NAMES !in result) result[KEY_SCHEDULE_NAMES] = encodeStringList(names)
        if (KEY_CURRENT_SCHEDULE_ID !in result) {
            result[KEY_CURRENT_SCHEDULE_ID] = host.getCurrentScheduleId()
        }
        ensureEmptyScheduleCourseEntries(result, names)
        materializeRowBackedKeys(result, names)
        result.putAll(HolidayManager.exportAllSchedulesBackupData(names))
        // 文件夹用清洗后的结果：历史坏数据里的幽灵课表名不该跟着备份走
        result[KEY_SCHEDULE_FOLDERS] = encodeScheduleFolders(host.getScheduleFolders())
        // 日程不挂课表，只在全量备份里出现；单课表导出走 importSingleSchedule 那条路径，不经过这里。
        // 优先原样落库 JSON（逐字快照）；库里那段坏了就退回按解码结果重新编码，备份至少还能恢复
        val agenda = AgendaRepository()
        val rawAgenda = agenda.rawJsonForBackup().ifBlank { "[]" }
        result[AGENDA_ITEMS_KEY] = if (isAgendaItemsTextValid(rawAgenda)) {
            rawAgenda
        } else {
            encodeAgendaItems(agenda.getAll())
        }
        return result
    }

    fun importAllPreferences(data: Map<String, Any>) {
        val normalized = normalizeFullScheduleBackup(data)
        val legacyTarget = normalized[KEY_CURRENT_SCHEDULE_ID] as? String
        withValidatedFullScheduleBackup(normalized, legacyTarget) { holidayBackup ->
            restoreAllPreferences(
                data = normalized,
                holidayBackup = holidayBackup,
                preserveFolderMembership = shouldPreserveRestoredFolderMembership(normalized),
            )
        }
    }

    /**
     * 单课表导入。
     *
     * 顺序不能换：**先定作息绑定，再落课程**。`schedule.time_config_id` 是 NOT NULL 外键，
     * 锚点行必须先有合法作息可指；绑定晚于课程的话，锚点只能回退到共用配置 ——
     * 两张课表从此改一套另一套跟着变。
     */
    fun importSingleSchedule(
        scheduleName: String,
        coursesData: List<Map<String, Any>>,
        timeConfigData: Any? = null,
        classStartTime: String? = null,
        currentWeek: Int? = null,
        totalWeeks: Int? = null,
        teachingWeekReorganizations: List<TeachingWeekReorganizationRule>? = null,
        smartWeekend: Boolean? = null,
        showNonCurrentWeek: Boolean? = null,
        holiday: Map<String, Any?>? = null,
    ) {
        val normalizedClassStart = classStartTime?.let {
            normalizeClassStartDate(it)
                ?: throw IllegalArgumentException("Invalid single-schedule semester start date")
        }
        val importedTotalWeeks = totalWeeks ?: 20
        require(importedTotalWeeks in 1..MAX_TOTAL_WEEKS) {
            "Invalid single-schedule semester week count"
        }
        teachingWeekReorganizations?.let { rules ->
            val error = TeachingWeekReorganization.validationError(rules, Int.MAX_VALUE)
            require(error == null) { error ?: "Invalid single-schedule teaching-week rules" }
            require(rules.isEmpty() || normalizedClassStart != null) {
                "A single-schedule reorganization requires a valid semester start date"
            }
        }
        // 调低总周数不会删已存的周次选择，备份里保留它们更安全
        validateSingleScheduleCourseData(coursesData, MAX_TOTAL_WEEKS)

        val names = host.getScheduleNames().toMutableList()
        if (scheduleName !in names) {
            names.add(scheduleName)
            host.saveScheduleNames(names)
        }

        var colorIndex = 0
        // 备份不导出课程 id，这里现造。合成键只有「课名+星期+起始节」，不含教室/教师/
        // 结束节/周次 —— 同一门课分两个实验室上（真实备份里就有）会撞 id。撞了的话
        // INSERT OR REPLACE 会把后一条覆盖掉前一条，末尾的行表自校验因尺寸不符失败，
        // 整单恢复回滚。所以撞 id 就补序号后缀，保证唯一。
        val usedCourseIds = mutableSetOf<String>()
        val courses = coursesData.mapNotNull { courseMap ->
            val name = courseMap["name"] as? String ?: return@mapNotNull null
            val classroom = courseMap["classroom"] as? String ?: ""
            val teacher = courseMap["teacher"] as? String ?: ""
            val dayOfWeek = (courseMap["dayOfWeek"] as? Number)?.toInt() ?: return@mapNotNull null
            val startSection = (courseMap["startSection"] as? Number)?.toInt() ?: return@mapNotNull null
            val endSection = (courseMap["endSection"] as? Number)?.toInt() ?: return@mapNotNull null
            // JSON 数组元素可能是 Double/Integer，一律走 Number
            val selectedWeeks = (courseMap["selectedWeeks"] as? List<*>)
                ?.mapNotNull { (it as? Number)?.toInt() }
                ?: emptyList()
            // 旧备份只有 selectedWeeks：用 min/max 推断，weekType 无从还原保持 0
            val explicitStartWeek = (courseMap["startWeek"] as? Number)?.toInt()
            val explicitEndWeek = (courseMap["endWeek"] as? Number)?.toInt()
            val weekType = (courseMap["weekType"] as? Number)?.toInt() ?: 0
            val startWeek = explicitStartWeek ?: selectedWeeks.minOrNull() ?: 1
            val endWeek = maxOf(startWeek, explicitEndWeek ?: selectedWeeks.maxOrNull() ?: 20)

            val exportedColor = (courseMap["colorRes"] as? Number)?.toLong()
            val color = exportedColor ?: run {
                val c = Course.courseColors[colorIndex % Course.courseColors.size]
                colorIndex++
                c
            }
            val baseCourseId = "${scheduleName}_${name}_${dayOfWeek}_$startSection"
            var courseId = baseCourseId
            var idSuffix = 2
            while (!usedCourseIds.add(courseId)) {
                courseId = "${baseCourseId}_$idSuffix"
                idSuffix++
            }
            Course(
                id = courseId,
                scheduleId = scheduleName,
                name = name,
                classroom = classroom,
                teacher = teacher,
                dayOfWeek = dayOfWeek,
                startSection = startSection,
                endSection = endSection,
                isCustomTime = (courseMap["isCustomTime"] as? Boolean) ?: false,
                customStartTime = courseMap["customStartTime"] as? String,
                customEndTime = courseMap["customEndTime"] as? String,
                startWeek = startWeek,
                endWeek = endWeek,
                weekType = weekType,
                colorRes = color,
                selectedWeeks = selectedWeeks,
                // 备注是后加字段：旧备份没有就按「无备注」处理，长度上限与入口一致
                note = ((courseMap["note"] as? String) ?: "").trim().truncateNote(),
                weekNotes = courseMap.weekNotes("weekNotes"),
            )
        }

        val alreadyBound = host.boundTimeConfigIdOrNull(scheduleName)
        val importedConfig = timeConfigData?.let { buildImportedTimeConfig(scheduleName, it) }
        if (importedConfig != null || alreadyBound == null) {
            // 备份带了作息就用它建一份新配置；没带就复制当前生效的那套
            // （解析不出来的退化路径：课表不至于没有时间配置）
            val newConfig = importedConfig
                ?: host.getTimeConfig(host.firstTimeConfigIdOrZero())
                    .copy(name = scheduleName, id = 0L)
            host.setScheduleTimeConfigId(scheduleName, host.addTimeConfig(newConfig))
        }

        val rows = host.rowStore()
            ?: error("单课表导入失败：课程行表没有接线 schedule=$scheduleName")
        rows.replaceAll(host.courseRowAnchor(scheduleName), courses)

        // 设置只写行
        if (normalizedClassStart != null || currentWeek != null || totalWeeks != null) {
            host.writeRowSettings(
                scheduleId = scheduleName,
                currentWeek = currentWeek,
                totalWeeks = totalWeeks,
                classStart = normalizedClassStart,
            )
        }
        teachingWeekReorganizations?.let { rules ->
            host.writeTeachingWeekReorganizationsRaw(
                scheduleName,
                TeachingWeekReorganization.encode(rules, Int.MAX_VALUE),
            )
        }
        smartWeekend?.let { host.setSmartWeekendFor(scheduleName, it) }
        showNonCurrentWeek?.let { host.setShowNonCurrentWeekFor(scheduleName, it) }
        holiday?.let { raw ->
            runCatching { HolidayManager.decodeBackupData(raw) }
                .getOrNull()
                ?.let { HolidayManager.restoreBackupDataFor(scheduleName, it) }
        }

        // 全部写完之后再统一失效：中途失效会让后面的写读到刚清空的缓存再回填一次
        host.invalidateAllCaches()
        host.dispatchCourseChanged("restore", "")
    }

    // ── 导出：从表物化 ────────────────────────────────────────────────────────

    /**
     * 表管的键，一律以表为准。
     *
     * 覆盖面：课程、作息 ids 与 payload、绑定、三个设置字段、两个显示开关、重组规则。
     * **表答不出就从备份里删掉这个键**，不保留键值里的旧副本。
     */
    private fun materializeRowBackedKeys(result: MutableMap<String, Any>, names: List<String>) {
        val rows = host.rowStore()

        // 已删课表的残留键必须清掉：恢复校验会把它判成「属于未知课表」，整份备份都被拒
        if (names.isNotEmpty()) {
            val kept = setOf(KEY_SCHEDULE_NAMES, KEY_SCHEDULE_FOLDERS, "schedule_folder_map")
            result.keys
                .filter { key ->
                    key.startsWith("schedule_") && key !in kept &&
                        !key.startsWith(SCHEDULE_TIME_CONFIG_PREFIX) &&
                        names.none { key.startsWith("schedule_${it}_") }
                }
                .forEach { result.remove(it) }
        }

        names.forEach { name ->
            // 读失败会抛（见 [readCoursesForBackup]）：导出一份「课表是空的」备份，
            // 恢复时等于把这张表清空，比备份失败更糟。
            val key = host.getScheduleKeyPrefix(name) + KEY_COURSES
            result[key] = encodeCourses(readCoursesForBackup(name).orEmpty())
        }

        // 作息：ids 与 payload 一起物化。表里没有配置就是没有，键值里的旧条目一并删掉。
        val configs = rows?.let {
            runCatching { it.timeConfigs() }.getOrElse { e ->
                throw IllegalStateException("备份导出：作息表读不出来", e)
            }
        }
        if (configs != null) {
            result.keys
                .filter { it.startsWith(TIME_CONFIG_PREFIX) && it != KEY_TIME_CONFIG_IDS }
                .forEach { result.remove(it) }
            val liveIds = configs.map { it.id }.filter { it > 0 }
            if (liveIds.isEmpty()) {
                result.remove(KEY_TIME_CONFIG_IDS)
            } else {
                result[KEY_TIME_CONFIG_IDS] = liveIds.joinToString(",")
                configs.mapNotNull { row ->
                    val parsed = runCatching { parseTimeConfigSnapshotOrNull(row.payload) }
                        .getOrNull() ?: return@mapNotNull null
                    "$TIME_CONFIG_PREFIX${row.id}" to
                        encodeTimeConfig(TimeConfig.sanitize(row.id, parsed))
                }.toMap().let { result.putAll(it) }
            }
        }

        // 绑定：`schedule.time_config_id` 是真相，物化成备份要的扁平键
        if (rows != null) {
            val bindings = runCatching { rows.bindings() }.getOrElse { e ->
                throw IllegalStateException("备份导出：作息绑定读不出来", e)
            }
            // 先清再整体写：已删课表的残留绑定会被恢复校验当成未知课表
            result.keys
                .filter { it.startsWith(SCHEDULE_TIME_CONFIG_PREFIX) }
                .forEach { result.remove(it) }
            bindings.forEach { (name, id) -> result["$SCHEDULE_TIME_CONFIG_PREFIX$name"] = id }
        }

        // 三个设置字段只取行里的值，**不走 getClassStartTime**：它缺值时会写今天并建行，
        // 导出过程中建行，物化到的就是默认列。
        names.forEach { name ->
            val prefix = host.getScheduleKeyPrefix(name)
            val row = host.rowSettingsOf(name)
            val currentWeek = row?.currentWeek
            val totalWeeks = row?.totalWeeks
            val classStart = row?.classStart

            if (currentWeek != null) result["${prefix}$KEY_CURRENT_WEEK"] = currentWeek
            else result.remove("${prefix}$KEY_CURRENT_WEEK")
            if (totalWeeks != null) result["${prefix}$KEY_TOTAL_WEEKS"] = totalWeeks
            else result.remove("${prefix}$KEY_TOTAL_WEEKS")
            if (classStart != null) result["${prefix}$KEY_CLASS_START_TIME"] = classStart
            else result.remove("${prefix}$KEY_CLASS_START_TIME")
        }

        // 显示开关：行不存在就不写。写默认值等于替用户伪造一次设置。
        names.forEach { name ->
            val prefix = host.getScheduleKeyPrefix(name)
            val display = runCatching { rows?.displaySettingsOf(name) }.getOrNull()
            if (display == null) {
                result.remove("${prefix}$KEY_SMART_WEEKEND")
                result.remove("${prefix}$KEY_SHOW_NON_CURRENT_WEEK")
                return@forEach
            }
            result["${prefix}$KEY_SMART_WEEKEND"] = display.smartWeekend
            result["${prefix}$KEY_SHOW_NON_CURRENT_WEEK"] = display.showNonCurrentWeek
        }

        // 重组规则必须走读路径：自己拼键等于「备份里永远没有这一块」
        names.forEach { name ->
            val prefix = host.getScheduleKeyPrefix(name)
            val raw = host.teachingWeekReorganizationsRawOf(name)
            if (raw == null) result.remove("${prefix}$KEY_TEACHING_WEEK_REORGANIZATIONS")
            else result["${prefix}$KEY_TEACHING_WEEK_REORGANIZATIONS"] = raw
        }
    }

    /**
     * 备份专用的课程读法。
     *
     * 与 `loadCourses` 的差别：后者把读失败当空表（界面宁可空也不能崩），备份不能 ——
     * 那会把一张有课的课表导成 `[]`，恢复时直接清空，所以读失败在这里抛。
     */
    private fun readCoursesForBackup(scheduleId: String): List<Course>? {
        val rows = host.rowStore() ?: return null
        return runCatching {
            rows.load(scheduleId)
        }.getOrElse { e ->
            throw IllegalStateException("备份导出：$scheduleId 的课程读不出来", e)
        }
    }

    // ── 恢复 ──────────────────────────────────────────────────────────────────

    /**
     * 恢复全量备份：**直接把扁平备份写进实体表**。
     *
     * prefs 只承担目录（课表名单 / 文件夹 / 当前课表指针）和功能开关，课表内容一律直接写表。
     */
    private fun restoreAllPreferences(
        data: Map<String, Any>,
        holidayBackup: Map<String, HolidayManager.BackupData>,
        preserveFolderMembership: Boolean,
    ) {
        val rows = host.rowStore()
            ?: error("恢复备份失败：课程行表没有接线")
        val names = decodeStringList((data[KEY_SCHEDULE_NAMES] as? String).orEmpty())
        if (names.isEmpty()) error("恢复备份失败：课表名单为空")

        // ① 表整体作废。外键 ON，课程 / 周次 / 重组规则跟着级联
        rows.invalidateAll()

        // ② 作息：**id 原样保留**。schedule.time_config_id 是外键，重排会让绑定指错配置。
        // 必须先落表再绑课表 —— 表刚被清空时 AUTOINCREMENT 序列也重置了，后来补建的配置
        // 会从 1 重新分配，和备份里引用的 id 撞车（撞上就是两张表共用一套作息）。
        val configs = readRestoredTimeConfigs(data).toMutableMap()
        configs.forEach { (id, config) ->
            rows.upsertTimeConfig(
                StoredTimeConfig(id, config.name, encodeTimeConfig(TimeConfig.sanitize(id, config)))
            )
        }
        // ③ 文件夹
        val folders = (data[KEY_SCHEDULE_FOLDERS] as? String)
            ?.let { raw -> runCatching { decodeScheduleFolders(raw) }.getOrNull() }
            .orEmpty()
        folders.forEachIndexed { index, folder ->
            rows.upsertFolder(
                StoredFolder(
                    id = folder.id,
                    name = folder.name,
                    schedules = folder.schedules,
                    sortOrder = index,
                )
            )
        }

        // ④ 课表：绑定 → 设置 → 课程 → 显示开关 → 重组规则
        names.forEachIndexed { index, name ->
            // 绑定缺失或指向已删配置时**必须给这张表复制一份独立配置**，不能共用别人的 id：
            // 共用之后在任一张表里改作息，另一张跟着变（「只同步了作息」那种投诉）
            val boundId = (data["$SCHEDULE_TIME_CONFIG_PREFIX$name"] as? Number)?.toLong() ?: 0L
            var configId = boundId.takeIf { it > 0 && configs.containsKey(it) } ?: 0L
            if (configId == 0L) {
                val seed = configs.values.firstOrNull()
                configId = if (seed != null) {
                    host.addTimeConfig(seed.copy(id = 0L, name = name))
                } else {
                    // 备份里一个作息都没有：现造一份默认，保证外键有目标
                    host.addTimeConfig(TimeConfig(name = name))
                }
                configs[configId] = host.getTimeConfig(configId)
            }
            val config = configs[configId] ?: host.getTimeConfig(configId)
            val totalWeeks = (data["schedule_${name}_$KEY_TOTAL_WEEKS"] as? Number)?.toInt()
                ?.coerceIn(1, MAX_TOTAL_WEEKS) ?: 20
            val currentWeek = (data["schedule_${name}_$KEY_CURRENT_WEEK"] as? Number)?.toInt() ?: 1
            val classStart = (data["schedule_${name}_$KEY_CLASS_START_TIME"] as? String)
                ?.let { normalizeClassStartDate(it) }

            val anchor = CourseRowAnchor(
                scheduleId = name,
                timeConfigId = configId,
                timeConfigName = config.name,
                timeConfigPayload = encodeTimeConfig(TimeConfig.sanitize(configId, config)),
                sortOrder = index,
                currentWeek = currentWeek,
                totalWeeks = totalWeeks,
                classStart = classStart,
            )
            // setBinding 会补齐两行外键目标并建出课表行（带三个设置值）
            rows.setBinding(anchor)
            rows.replaceAll(anchor, readRestoredCourses(data, name))

            (data["schedule_${name}_$KEY_SMART_WEEKEND"] as? Boolean)
                ?.let { rows.writeSmartWeekend(name, it) }
            (data["schedule_${name}_$KEY_SHOW_NON_CURRENT_WEEK"] as? Boolean)
                ?.let { rows.writeShowNonCurrentWeek(name, it) }
            (data["schedule_${name}_$KEY_TEACHING_WEEK_REORGANIZATIONS"] as? String)
                ?.let { rows.writeTeachingWeekReorganizations(name, it) }
        }

        // ⑤ prefs 只剩目录层，历史镜像键（time_config_* / schedule_{名}_* / 绑定）一律不留
        host.saveScheduleNames(names)
        val currentScheduleId = (data[KEY_CURRENT_SCHEDULE_ID] as? String)
            ?.takeIf { it in names } ?: names.first()
        host.prefs.edit {
            putString(KEY_CURRENT_SCHEDULE_ID, currentScheduleId)
            // 文件夹已经写在表里，不再需要旧版的一次性归档
            putBoolean(KEY_DEFAULT_FOLDER_MIGRATED, true)
            host.prefs.all().keys.filter { isLegacyMirrorKey(it) }.forEach { remove(it) }
        }
        // ★ fork：把"不带课表前缀的全部用户设置"写回本机（与导出对称）。
        // 其它 prefs 文件必须走 AppStorage.store(...)（edit 只作用于 host.prefs）。
        // 一次 edit 写完（逐个 edit 会触发 N 次落盘与监听回调）
        // ⚠ 上游 2.0 起课表本体落在**行表**（上面的 rows.setBinding/replaceAll 已写入），
        //   所以这里**不能**再 invalidateAll 或重跑 migrateLegacyEntitiesOnce —— 那会把刚恢复的课表清掉。
        host.prefs.edit {
            for ((key, value) in data) {
                if (key.startsWith(BACKUP_PREFS_TAG)) continue
                if (isScheduleContentKey(key)) continue
                if (isExcludedLocalState(key)) continue
                if (key == HolidayManager.BACKUP_KEY ||
                    key == HolidayManager.BACKUP_EXCLUSION_KEY ||
                    key == HolidayManager.BACKUP_BEFORE_EXCLUSION_KEY ||
                    key == HolidayManager.BACKUP_BY_SCHEDULE_KEY
                ) {
                    continue
                }
                restoreOneLocalSetting(this, key, value)
            }
        }
        for ((key, value) in data) {
            if (!key.startsWith(BACKUP_PREFS_TAG)) continue
            restoreExtraPreference(key, value)
        }

        host.invalidateAllCaches()
        HolidayManager.restoreAllSchedulesBackupData(holidayBackup, names)
        if (!preserveFolderMembership) host.migrateIntoDefaultFolder()
        // realign 读的是行里的开学日，必须排在写表之后
        realignCurrentWeekToToday()
        host.invalidateAllCaches()
        host.dispatchCourseChanged("restore", "")
    }

    /** 备份里的作息：`time_config_ids` 给顺序，`time_config_{id}` 给内容。 */
    private fun readRestoredTimeConfigs(data: Map<String, Any>): Map<Long, TimeConfig> {
        val declared = when (val raw = data[KEY_TIME_CONFIG_IDS]) {
            is String -> parseLongIdList(raw)
            is Number -> listOf(raw.toLong())
            else -> emptyList()
        }
        // 没有 ids 时退回扫键：老备份可能只带了 time_config_{id}
        val scanned = data.keys
            .filter { it.startsWith(TIME_CONFIG_PREFIX) && it != KEY_TIME_CONFIG_IDS }
            .mapNotNull { it.removePrefix(TIME_CONFIG_PREFIX).toLongOrNull() }
        return (declared + scanned).distinct().mapNotNull { id ->
            val parsed = (data["$TIME_CONFIG_PREFIX$id"] as? String)
                ?.let { parseTimeConfigSnapshotOrNull(it) } ?: return@mapNotNull null
            id to TimeConfig.sanitize(id, parsed).copy(id = id)
        }.toMap()
    }

    private fun readRestoredCourses(data: Map<String, Any>, name: String): List<Course> {
        val raw = data["schedule_${name}_$KEY_COURSES"] as? String ?: return emptyList()
        return runCatching { decodeCourses(raw) }.getOrDefault(emptyList())
            // 归属只认备份里的课表名：payload 里的 scheduleId 可能是导出方的旧值
            .map { it.copy(scheduleId = name) }
    }

    /** 表 → prefs 的写穿副本。目录键（schedule_names / schedule_folders）不算。 */
    private fun isLegacyMirrorKey(key: String): Boolean = when {
        key == KEY_SCHEDULE_NAMES || key == KEY_SCHEDULE_FOLDERS -> false
        key.startsWith(SCHEDULE_TIME_CONFIG_PREFIX) -> true
        key.startsWith(TIME_CONFIG_PREFIX) -> true
        key.startsWith(SCHEDULE_KEY_PREFIX) -> true
        else -> false
    }

    /**
     * 恢复后把「当前周」对齐到今天对应的教学周。
     *
     * `current_week` 是派生缓存（每次按开学日重算），备份里那份只是导出瞬间的快照，
     * 跨设备恢复经常对不上。开学日才是真相：有开学日就重算写回，没有就保留备份值。
     */
    private fun realignCurrentWeekToToday() {
        val today = todayLocalDate()
        host.getScheduleNames().forEach { name ->
            val row = host.rowSettingsOf(name) ?: return@forEach
            val startDate = parseFlexibleDate(row.classStart) ?: return@forEach
            val rules = host.teachingWeekReorganizationsRawOf(name)
                ?.let { raw -> runCatching { TeachingWeekReorganization.decode(raw, Int.MAX_VALUE) }.getOrNull() }
                .orEmpty()
            val week = runCatching {
                TeachingWeekReorganization.mapDate(
                    semesterStartDate = startDate,
                    date = today,
                    rules = rules,
                ).week.toInt()
            }.getOrNull() ?: return@forEach
            // 开学前的 0 / 负数不落库：那不是「当前周」，写进去会让周次条显示异常
            if (week < 1) return@forEach
            // 学期结束后不越过总周数
            val target = week.coerceAtMost(row.totalWeeks.coerceAtLeast(1))
            if (target == row.currentWeek) return@forEach
            NexioLog.d(
                TAG,
                "恢复后按开学日校正当前周：$name ${row.currentWeek} -> $target（开学日 ${row.classStart}）",
            )
            host.writeRowSettings(name, currentWeek = target)
        }
    }

    // ── 单课表备份里的作息 ────────────────────────────────────────────────────

    /**
     * 从单课表备份还原作息；认不出格式返回 null（调用方退回复制当前课表）。
     *
     * 两种形态都收：整份 JSON **字符串**，或扁平 **Map**（当前导出格式）。
     */
    private fun buildImportedTimeConfig(scheduleName: String, raw: Any): TimeConfig? =
        parseTimeConfigSnapshot(raw)?.copy(name = scheduleName, id = 0L)

    private fun parseTimeConfigSnapshot(raw: Any): TimeConfig? {
        // 字符串要按「它本身就是 JSON 文本」解析。走 toJsonElement 会被包成字符串字面量，
        // 解析出来是 primitive 而不是对象，于是所有字符串形态的作息都被判成损坏。
        val json = raw as? String
            ?: (runCatching { toJsonElement(raw).toString() }.getOrNull() ?: return null)
        val parsed = parseTimeConfigSnapshotOrNull(json) ?: return null
        return TimeConfig.sanitize(0L, parsed)
    }

    // ── 备份白名单 ────────────────────────────────────────────────────────────

    /**
     * 写回一个「不带课表前缀」的本地设置。
     *
     * 数值按目标键**原有的类型**落库：getInt/getLong 对类型敏感，把 Long 写成 Int 会
     * ClassCastException。备份里没有的键不动（恢复不是"重置"）。
     */
    private fun restoreOneLocalSetting(editor: KeyValueEditor, key: String, value: Any) {
        val current = host.prefs.all()[key]
        with(editor) {
            when (value) {
                is Boolean -> putBoolean(key, value)
                is String -> putString(key, value)
                is Number -> {
                    val d = value.toDouble()
                    when {
                        current is Long -> putLong(key, d.toLong())
                        current is Float -> putFloat(key, d.toFloat())
                        d == d.toLong().toDouble() -> putInt(key, d.toInt())
                        else -> putFloat(key, d.toFloat())
                    }
                }
                is List<*> -> {
                    if (current is Set<*>) {
                        putStringSet(key, value.filterIsInstance<String>().toSet())
                    } else {
                        putString(key, encodeStringList(value.filterIsInstance<String>()))
                    }
                }
            }
        }
    }

    /**
     * 还原 prefs@<文件>@<键> 形式的键。
     *
     * 只写到 [BACKUP_EXTRA_PREFS] 白名单里的文件 —— 备份文件可能来自别处或被改过，
     * 不能让它决定我们要写哪个 prefs 文件。
     */
    private fun restoreExtraPreference(taggedKey: String, value: Any) {
        val rest = taggedKey.removePrefix(BACKUP_PREFS_TAG)
        val sep = rest.indexOf('@')
        if (sep <= 0) return
        val fileName = rest.substring(0, sep)
        val originalKey = rest.substring(sep + 1)
        if (fileName !in BACKUP_EXTRA_PREFS || originalKey.isEmpty()) return
        val target = runCatching { AppStorage.store(fileName) }.getOrNull() ?: return
        val current = target.all()[originalKey]
        target.edit {
            when (value) {
                is Boolean -> putBoolean(originalKey, value)
                is String -> putString(originalKey, value)
                is Number -> {
                    val d = value.toDouble()
                    when {
                        current is Long -> putLong(originalKey, d.toLong())
                        current is Float -> putFloat(originalKey, d.toFloat())
                        d == d.toLong().toDouble() -> putInt(originalKey, d.toInt())
                        else -> putFloat(originalKey, d.toFloat())
                    }
                }
                is List<*> -> {
                    if (current is Set<*>) {
                        putStringSet(originalKey, value.filterIsInstance<String>().toSet())
                    } else {
                        putString(originalKey, encodeStringList(value.filterIsInstance<String>()))
                    }
                }
            }
        }
    }

    private fun isScheduleContentKey(key: String): Boolean =
        key.startsWith(SCHEDULE_KEY_PREFIX) ||
            key.startsWith(TIME_CONFIG_PREFIX) ||
            key == KEY_CURRENT_SCHEDULE_ID

    private companion object {
        const val TAG = "BackupTransfer"

        // 备份里的扁平键名。这是备份格式契约，改名等于换格式。
        const val KEY_COURSES = "courses"
        const val KEY_CURRENT_WEEK = "current_week"
        const val KEY_TOTAL_WEEKS = "total_weeks"
        const val KEY_CLASS_START_TIME = "class_start_time"
        const val KEY_TEACHING_WEEK_REORGANIZATIONS = "teaching_week_reorganizations"
        const val KEY_SMART_WEEKEND = "smart_weekend"
        const val KEY_SHOW_NON_CURRENT_WEEK = "show_non_current_week"
        const val KEY_TIME_CONFIG_IDS = "time_config_ids"
        const val TIME_CONFIG_PREFIX = "time_config_"
        const val SCHEDULE_TIME_CONFIG_PREFIX = "schedule_time_config_"
    }
}
