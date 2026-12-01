package com.loongphy.installguard

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class Ns(val cli: String) {
    GLOBAL("global"), SECURE("secure"), SYSTEM("system")
}

/** 安装安全扫描引擎的四档递进策略（由下拉选择统一控制小米扫毒与 Google Play 保护机制）。 */
enum class InstallScanMode(
    val code: String,
    val label: String,
    val summary: String,
    val requiresPlayProtect: Boolean,
) {
    MIUI_DEFAULT(
        "miui_default",
        "系统默认（小米扫描）",
        "保持小米安全中心在安装时联网扫毒",
        false,
    ),
    MIUI_DISABLED(
        "miui_disabled",
        "仅禁用小米扫描",
        "跳过小米安装扫毒，不干预 Google Play 保护机制",
        false,
    ),
    PLAY_PROTECT_BASIC(
        "play_basic",
        "Play 保护扫描",
        "禁用小米扫毒，并静默开启且守护 Google Play 保护机制扫描",
        true,
    ),
    PLAY_PROTECT_ENHANCED(
        "play_enhanced",
        "Play 保护 + 改进检测",
        "禁用小米扫毒，同时开启 Play 保护扫描与改进有害应用检测",
        true,
    );

    companion object {
        fun fromCode(code: String?): InstallScanMode? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 一个被监控的系统设置项。
 * [expected] 是防护值（写入它即"关闭校验/放行"）；[restore] 是系统默认（有风险）值。
 * [onText]/[offText] 是当前值对应的语义化状态描述，替代裸数字展示给用户。
 */
data class WatchItem(
    val ns: Ns,
    val key: String,
    val title: String,
    val summary: String,
    val expected: String,
    val restore: String,
    val okValues: Set<String> = setOf(expected),
    val onText: String = "",
    val offText: String = "",
) {
    fun isOk(current: String?) = (current?.trim() ?: "") in okValues ||
        (current == null && "null" in okValues)

    /** 当前值的语义化描述：防护生效 → onText；系统默认 → offText；其他 → 显示原值。 */
    fun statusText(current: String?): String = when {
        isOk(current) -> onText
        current?.trim() == restore -> offText
        else -> "当前值 ${current ?: "（未设置）"}，建议恢复防护"
    }
}

data class ForbiddenEntry(val key: String, val value: String)

object SecureSettings {

    /** 独立的小米安装审查与放行开关。开启 = 已按推荐配置（放行/关闭审查），关闭 = 系统默认。 */
    val items = listOf(
        WatchItem(
            Ns.SECURE, "installer_full_safe_version", "跳过完整安全审查",
            "关闭小米安装器完整安全审查流程",
            "0", "1",
            onText = "已关闭完整审查",
            offText = "未防护 · 启用完整审查（易被云端回滚）",
        ),
        WatchItem(
            Ns.SECURE, "com.miui.packageinstaller_setting_key_show_security_warning",
            "屏蔽安装风险警告", "隐藏安装界面的“存在风险”类安全提示",
            "0", "1",
            onText = "已屏蔽风险警告",
            offText = "未防护 · 安装时会显示安全警告",
        ),
        WatchItem(
            Ns.SECURE, "install_non_market_apps", "允许未知来源安装",
            "允许自由安装应用商店以外来源的 APK",
            "1", "0",
            onText = "已允许未知来源",
            offText = "未防护 · 仅允许应用商店安装",
        ),
        WatchItem(
            Ns.GLOBAL, "adb_install_need_confirm", "ADB 免确认静默安装",
            "免除 ADB 安装时手机屏幕弹窗确认",
            "0", "1",
            onText = "ADB 已启用静默安装",
            offText = "未防护 · ADB 安装需屏幕手动确认",
        ),
    )

    /** 安装安全扫描策略所控制的设置项：小米扫毒开关 + Google Play Protect 三个键。 */
    val virusScanInstallItem = WatchItem(
        Ns.SYSTEM, "virus_scan_install", "小米安装病毒扫描",
        "跳过安全中心在安装时的联网病毒查杀",
        "0", "1",
        onText = "已关闭小米查杀",
        offText = "启用小米查杀",
    )
    val playVerifierEnableItem = WatchItem(
        Ns.GLOBAL, "package_verifier_enable", "Play 保护包验证总开关",
        "系统级应用包验证开关",
        "1", "0",
        onText = "已开启包验证",
        offText = "已关闭包验证",
    )
    val playVerifierConsentItem = WatchItem(
        Ns.GLOBAL, "package_verifier_user_consent", "Play 保护机制扫描",
        "Google Play 保护机制定期与安装扫描",
        "1", "-1",
        onText = "已开启 Play 保护",
        offText = "已关闭 Play 保护",
    )
    val playUploadApkItem = WatchItem(
        Ns.GLOBAL, "upload_apk_enable", "Play 保护改进有害应用检测",
        "向 Google 发送未知应用信息以改进检测",
        "1", "0",
        onText = "已开启改进检测",
        offText = "已关闭改进检测",
    )

    val playProtectItems = listOf(playVerifierEnableItem, playVerifierConsentItem, playUploadApkItem)
    val scanItems = listOf(virusScanInstallItem) + playProtectItems

    /** 黑名单设置键。 */
    val forbiddenKey = WatchItem(
        Ns.SECURE, "packageinstaller_forbidden_app_list", "安全审核黑名单",
        "未通过小米安全审核、会被禁止安装的应用", "[]", "",
        okValues = setOf("[]", "", "null"),
    )
    val forbiddenOfflineKey = WatchItem(
        Ns.SECURE, "packageinstaller_network_error_forbidden_app_list",
        "黑名单（离线缓存）", "网络异常时使用的审核黑名单", "[]", "",
        okValues = setOf("[]", "", "null"),
    )
    val listItems = listOf(forbiddenKey, forbiddenOfflineKey)
    val allReadableItems = items + listItems + scanItems

    /** 探测设备是否安装并启用了 Google Play 商店与 GMS（Play 保护机制承载方）。 */
    fun isPlayProtectAvailable(context: Context): Boolean {
        val pm = context.packageManager
        return isEnabledPackage(pm, "com.android.vending") &&
            isEnabledPackage(pm, "com.google.android.gms")
    }

    private fun isEnabledPackage(pm: PackageManager, pkg: String): Boolean = runCatching {
        pm.getApplicationInfo(pkg, 0).enabled
    }.getOrDefault(false)

    fun availableScanModes(playProtectAvailable: Boolean): List<InstallScanMode> =
        if (playProtectAvailable) {
            InstallScanMode.entries
        } else {
            InstallScanMode.entries.filter { !it.requiresPlayProtect }
        }

    fun detectScanMode(values: Map<String, String?>, playProtectAvailable: Boolean): InstallScanMode {
        if (!virusScanInstallItem.isOk(values[virusScanInstallItem.key])) {
            return InstallScanMode.MIUI_DEFAULT
        }
        if (playProtectAvailable &&
            playVerifierEnableItem.isOk(values[playVerifierEnableItem.key]) &&
            playVerifierConsentItem.isOk(values[playVerifierConsentItem.key])
        ) {
            return if (playUploadApkItem.isOk(values[playUploadApkItem.key])) {
                InstallScanMode.PLAY_PROTECT_ENHANCED
            } else {
                InstallScanMode.PLAY_PROTECT_BASIC
            }
        }
        return InstallScanMode.MIUI_DISABLED
    }

    fun isScanModeSatisfied(mode: InstallScanMode, values: Map<String, String?>): Boolean = when (mode) {
        InstallScanMode.MIUI_DEFAULT -> values[virusScanInstallItem.key]?.trim() == "1"
        InstallScanMode.MIUI_DISABLED -> virusScanInstallItem.isOk(values[virusScanInstallItem.key])
        InstallScanMode.PLAY_PROTECT_BASIC ->
            virusScanInstallItem.isOk(values[virusScanInstallItem.key]) &&
                playVerifierEnableItem.isOk(values[playVerifierEnableItem.key]) &&
                playVerifierConsentItem.isOk(values[playVerifierConsentItem.key])
        InstallScanMode.PLAY_PROTECT_ENHANCED ->
            virusScanInstallItem.isOk(values[virusScanInstallItem.key]) &&
                playVerifierEnableItem.isOk(values[playVerifierEnableItem.key]) &&
                playVerifierConsentItem.isOk(values[playVerifierConsentItem.key]) &&
                playUploadApkItem.isOk(values[playUploadApkItem.key])
    }

    fun watchedItemsForScanMode(mode: InstallScanMode): List<WatchItem> = when (mode) {
        InstallScanMode.MIUI_DEFAULT,
        InstallScanMode.MIUI_DISABLED,
        -> listOf(virusScanInstallItem)
        InstallScanMode.PLAY_PROTECT_BASIC ->
            listOf(virusScanInstallItem, playVerifierEnableItem, playVerifierConsentItem)
        InstallScanMode.PLAY_PROTECT_ENHANCED ->
            listOf(virusScanInstallItem, playVerifierEnableItem, playVerifierConsentItem, playUploadApkItem)
    }

    fun read(resolver: ContentResolver, item: WatchItem): String? = runCatching {
        when (item.ns) {
            Ns.GLOBAL -> Settings.Global.getString(resolver, item.key)
            Ns.SECURE -> Settings.Secure.getString(resolver, item.key)
            Ns.SYSTEM -> Settings.System.getString(resolver, item.key)
        }
    }.getOrNull()

    /** 先尝试直写（需要 WRITE_SECURE_SETTINGS），失败则走 Shizuku shell。 */
    suspend fun write(resolver: ContentResolver, item: WatchItem, value: String): Boolean {
        val direct = runCatching {
            when (item.ns) {
                Ns.GLOBAL -> Settings.Global.putString(resolver, item.key, value)
                Ns.SECURE -> Settings.Secure.putString(resolver, item.key, value)
                Ns.SYSTEM -> Settings.System.putString(resolver, item.key, value)
            }
        }.getOrDefault(false)
        if (direct) return true
        return ShizukuHelper.exec("settings", "put", item.ns.cli, item.key, value).ok
    }

    /** MIUI 自定义 AppOps：读取应用列表（拒绝后 getInstalledPackages 只返回可见子集）。 */
    const val MIUI_OP_GET_INSTALLED_APPS = 10022

    /**
     * 通过反射查 MIUIOP(10022) 的当前模式。
     * 0=允许 1=拒绝 2=错误 3=默认 5=询问。无权限弹窗副作用。
     */
    fun appListOpMode(context: Context): Int = runCatching {
        val mgr = context.getSystemService(Context.APP_OPS_SERVICE)
        val m = mgr.javaClass.getMethod(
            "checkOpNoThrow", Int::class.java, Int::class.java, String::class.java,
        )
        m.invoke(
            mgr, MIUI_OP_GET_INSTALLED_APPS,
            android.os.Process.myUid(), context.packageName,
        ) as Int
    }.getOrDefault(-1)

    private val entryRegex = Regex("\\{\"key\":\"([0-9a-fA-F]+)\",\"value\":\"([0-9a-fA-F]+)\"\\}")

    /** 解析黑名单 JSON：[{"key":"...","value":"..."}, ...] */
    fun parseForbidden(raw: String?): List<ForbiddenEntry> =
        entryRegex.findAll(raw.orEmpty())
            .map { ForbiddenEntry(it.groupValues[1].lowercase(), it.groupValues[2].lowercase()) }
            .toList()

    fun serializeForbidden(entries: List<ForbiddenEntry>): String =
        entries.joinToString(",", "[", "]") { "{\"key\":\"${it.key}\",\"value\":\"${it.value}\"}" }

    /**
     * 哈希 -> 命中说明。对全部已安装包计算三类 SHA-256：
     * 包名、签名证书、APK 文件，尽力还原黑名单条目对应的应用。
     */
    suspend fun buildHashIndex(context: Context): Map<String, String> = withContext(Dispatchers.IO) {
        val index = HashMap<String, String>()
        val pm = context.packageManager
        val md = MessageDigest.getInstance("SHA-256")
        runCatching {
            pm.getInstalledPackages(PackageManager.GET_SIGNING_CERTIFICATES).forEach { info ->
                val pkg = info.packageName
                index.putIfAbsent(sha256(md, pkg.toByteArray()), "包名 $pkg")
                info.signingInfo?.apkContentsSigners?.forEach { sig ->
                    index.putIfAbsent(sha256(md, sig.toByteArray()), "$pkg 的签名证书")
                }
                runCatching {
                    val path = info.applicationInfo?.sourceDir ?: return@runCatching
                    val f = java.io.File(path)
                    if (f.canRead()) index.putIfAbsent(sha256File(md, f), "APK 文件 $pkg")
                }
            }
        }
        index
    }

    private fun sha256(md: MessageDigest, bytes: ByteArray): String {
        md.reset()
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun sha256File(md: MessageDigest, f: java.io.File): String {
        md.reset()
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
