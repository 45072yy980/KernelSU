package me.diksu.ultra.ui.navigation3

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import me.diksu.ultra.ui.screen.flash.FlashIt
import me.diksu.ultra.ui.screen.modulerepo.RepoModuleArg
import me.diksu.ultra.ui.screen.scriptrun.ScriptRunArg
import me.diksu.ultra.ui.util.FlashItSerializer
import me.diksu.ultra.ui.util.RepoModuleArgSerializer
import me.diksu.ultra.ui.util.ScriptRunArgSerializer
import me.diksu.ultra.ui.util.TemplateInfoSerializer
import me.diksu.ultra.ui.viewmodel.TemplateViewModel
import top.yukonga.miuix.kmp.nav.core.NavKey

/**
 * Type-safe navigation keys for miuix-nav.
 * Each destination is a NavKey (data object/data class) and can be saved/restored in the back stack.
 */
@Serializable
sealed interface Route : NavKey, Parcelable {
    @Parcelize
    @Serializable
    data object Main : Route

    @Parcelize
    @Serializable
    data object Home : Route

    @Parcelize
    @Serializable
    data object SuperUser : Route

    @Parcelize
    @Serializable
    data object Module : Route

    @Parcelize
    @Serializable
    data object Settings : Route

    @Parcelize
    @Serializable
    data object BasicSettings : Route

    @Parcelize
    @Serializable
    data object About : Route

    /** 关于页连续点击图标的隐藏小游戏彩蛋。 */
    @Parcelize
    @Serializable
    data object EasterEggGame : Route

    /** 管理器 / 内核模块 / ksud 三份版本并列，解释越狱模式下它们为什么对不上。 */
    @Parcelize
    @Serializable
    data object VersionDetails : Route

    /** 授权规则与模块的本地备份。 */
    @Parcelize
    @Serializable
    data object Backup : Route

    /** UTS 视图：按 uid 伪装 uname(2)。 */
    @Parcelize
    @Serializable
    data object Uts : Route

    /** 网络隔离：按 uid 拒绝对外 connect(2)。 */
    @Parcelize
    @Serializable
    data object Netisolate : Route

    /** Umount 路径管理：应用启动时卸载的挂载点列表。 */
    @Parcelize
    @Serializable
    data object UmountPaths : Route

    /** CPU 身份与 KernelSU 版本伪装。 */
    @Parcelize
    @Serializable
    data object Spoof : Route

    /** 合并入口：UTS 视图 / CPU 与版本伪装 / Umount 路径管理。 */
    @Parcelize
    @Serializable
    data object KernelTools : Route

    /** 环境检测：以未授权 UID 的视角探测 root 痕迹。 */
    @Parcelize
    @Serializable
    data object EnvCheck : Route

    /** 动态管理器签名：重签名管理器后重新认回来。 */
    @Parcelize
    @Serializable
    data object DynamicManager : Route

    /** 维护合集：重载模块与两种软重启。 */
    @Parcelize
    @Serializable
    data object Maintenance : Route

    /** 界面语言与语言包导入。 */
    @Parcelize
    @Serializable
    data object Language : Route

    /** The third-party library list the AboutLibraries plugin generates at build time. */
    @Parcelize
    @Serializable
    data object OpenSourceLicense : Route

    @Parcelize
    @Serializable
    data object Sulog : Route

    @Parcelize
    @Serializable
    data object ColorPalette : Route

    @Parcelize
    @Serializable
    data object AppProfileTemplate : Route

    @Parcelize
    @Serializable
    data object OtherFeatures : Route

    @Parcelize
    @Serializable
    data object Keymint : Route

    @Parcelize
    @Serializable
    data object Susfs : Route

    @Parcelize
    @Serializable
    data object Shizuku : Route

    @Parcelize
    @Serializable
    data object ShizukuLog : Route
    @Parcelize
    @Serializable
    data object AutoEscalation : Route


    @Parcelize
    @Serializable
    data class TemplateEditor(
        @Serializable(with = TemplateInfoSerializer::class) val template: TemplateViewModel.TemplateInfo,
        val readOnly: Boolean
    ) : Route

    @Parcelize
    @Serializable
    data class AppProfile(val uid: Int) : Route

    @Parcelize
    @Serializable
    data object Install : Route

    @Parcelize
    @Serializable
    data class ModuleRepoDetail(@Serializable(with = RepoModuleArgSerializer::class) val module: RepoModuleArg) : Route

    @Parcelize
    @Serializable
    data object ModuleRepo : Route

    @Parcelize
    @Serializable
    data class Flash(@Serializable(with = FlashItSerializer::class) val flashIt: FlashIt) : Route

    @Parcelize
    @Serializable
    data class ExecuteModuleAction(val moduleId: String, val fromShortcut: Boolean = false) : Route

    @Parcelize
    @Serializable
    data class ScriptRun(@Serializable(with = ScriptRunArgSerializer::class) val arg: ScriptRunArg) : Route
}
