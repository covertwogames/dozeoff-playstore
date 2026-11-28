package com.covertwogames.dozeoff.util

import android.content.Context
import android.os.Build
import android.provider.Settings

/** The groups of phones that share one set of manufacturer steps. */
enum class Family {
    SAMSUNG, XIAOMI, OPPO, VIVO, HONOR, HUAWEI, MOTOROLA,
    PIXEL, SONY, NOTHING, ASUS, NOKIA, LENOVO, FAIRPHONE,
    TRANSSION, ZTE, MEIZU, ULEFONE, BLACKVIEW, DURASPEED_OTHER,
    TCL, SHARP, KYOCERA, OTHER
}

/**
 * Which phone this is, as far as the manufacturer steps care.
 *
 * Both the manufacturer and the brand field are checked, in lower case, with
 * a "contains" match. Several brands only show up in one of the two: POCO,
 * Redmi and iQOO report their parent as the manufacturer, Nokia phones report
 * "HMD Global", and Infinix has been seen as "INFINIX MOBILITY LIMITED".
 */
class DeviceInfo private constructor(
    val family: Family,
    /** The name to show the user, such as "Samsung" or "POCO". */
    val brandName: String,
    /** Xiaomi only: 0 for MIUI, 1 and up for HyperOS, -1 if it can't be read. */
    val xiaomiOsVersion: Int,
    /** True if MediaTek's DuraSpeed is on this phone. */
    val hasDuraSpeed: Boolean,
    /** Huawei only: running inside HarmonyOS 5 or later's Android container. */
    val isHarmonyNext: Boolean,
    /** True when the software is newer than, or can't be matched to, the wording DozeOff has. */
    val wordingMayDiffer: Boolean,
    /** One line for the test log. */
    val summary: String
) {

    companion object {

        const val PKG_SAMSUNG_CARE = "com.samsung.android.lool"
        const val PKG_XIAOMI_SECURITY = "com.miui.securitycenter"
        const val PKG_XIAOMI_POWER = "com.miui.powerkeeper"
        const val PKG_VIVO_PERMISSIONS = "com.vivo.permissionmanager"
        const val PKG_HONOR_MANAGER = "com.hihonor.systemmanager"
        const val PKG_HUAWEI_MANAGER = "com.huawei.systemmanager"
        const val PKG_ASUS_MANAGER = "com.asus.mobilemanager"
        const val PKG_TRANSSION_MASTER = "com.transsion.phonemaster"
        const val PKG_MEIZU_SAFE = "com.meizu.safe"
        const val PKG_DURASPEED = "com.mediatek.duraspeed"

        @Volatile
        private var cached: DeviceInfo? = null

        fun get(context: Context): DeviceInfo {
            cached?.let { return it }
            val info = detect(context.applicationContext)
            cached = info
            return info
        }

        private fun detect(context: Context): DeviceInfo {
            val maker = (Build.MANUFACTURER ?: "").lowercase().trim()
            val brand = (Build.BRAND ?: "").lowercase().trim()
            fun has(vararg names: String) = names.any { maker.contains(it) || brand.contains(it) }

            val honorManager = isInstalled(context, PKG_HONOR_MANAGER)
            val huaweiManager = isInstalled(context, PKG_HUAWEI_MANAGER)

            val family = when {
                has("samsung") -> Family.SAMSUNG
                has("xiaomi", "redmi", "poco") -> Family.XIAOMI
                has("oppo", "realme", "oneplus") -> Family.OPPO
                has("vivo", "iqoo") -> Family.VIVO
                // Honor phones made since the 2021 split have Honor's own
                // system apps. Older ones are Huawei phones underneath, so
                // the system app that is actually present decides.
                has("honor", "huawei") -> when {
                    honorManager -> Family.HONOR
                    huaweiManager -> Family.HUAWEI
                    maker.contains("honor") -> Family.HONOR
                    else -> Family.HUAWEI
                }
                has("motorola") -> Family.MOTOROLA
                has("google") -> Family.PIXEL
                has("sony") -> Family.SONY
                has("nothing", "cmf") -> Family.NOTHING
                has("asus") -> Family.ASUS
                has("hmd", "nokia") -> Family.NOKIA
                has("lenovo", "zuk") -> Family.LENOVO
                has("fairphone") -> Family.FAIRPHONE
                has("tecno", "infinix") ||
                        brand.startsWith("itel") || maker.startsWith("itel") -> Family.TRANSSION
                has("zte", "nubia", "redmagic") -> Family.ZTE
                has("meizu") -> Family.MEIZU
                has("ulefone") -> Family.ULEFONE
                has("blackview") -> Family.BLACKVIEW
                has("cubot", "oukitel") -> Family.DURASPEED_OTHER
                has("tcl") -> Family.TCL
                has("sharp") -> Family.SHARP
                has("kyocera") -> Family.KYOCERA
                else -> Family.OTHER
            }

            val brandName = when (family) {
                Family.SAMSUNG -> "Samsung"
                Family.XIAOMI -> when {
                    brand.contains("poco") -> "POCO"
                    brand.contains("redmi") -> "Redmi"
                    else -> "Xiaomi"
                }
                Family.OPPO -> when {
                    has("oneplus") -> "OnePlus"
                    has("realme") -> "realme"
                    else -> "OPPO"
                }
                Family.VIVO -> if (brand.contains("iqoo")) "iQOO" else "vivo"
                Family.HONOR -> "Honor"
                Family.HUAWEI -> if (brand.contains("honor")) "Honor" else "Huawei"
                Family.MOTOROLA -> "Motorola"
                Family.PIXEL -> "Pixel"
                Family.SONY -> "Sony"
                Family.NOTHING -> if (has("cmf")) "CMF" else "Nothing"
                Family.ASUS -> "ASUS"
                Family.NOKIA -> if (brand.contains("nokia")) "Nokia" else "HMD"
                Family.LENOVO -> "Lenovo"
                Family.FAIRPHONE -> "Fairphone"
                Family.TRANSSION -> when {
                    has("tecno") -> "Tecno"
                    has("infinix") -> "Infinix"
                    else -> "itel"
                }
                Family.ZTE -> when {
                    has("redmagic") -> "RedMagic"
                    has("nubia") -> "nubia"
                    else -> "ZTE"
                }
                Family.MEIZU -> "Meizu"
                Family.ULEFONE -> "Ulefone"
                Family.BLACKVIEW -> "Blackview"
                Family.DURASPEED_OTHER -> if (has("cubot")) "Cubot" else "Oukitel"
                Family.TCL -> "TCL"
                Family.SHARP -> "Sharp"
                Family.KYOCERA -> "Kyocera"
                Family.OTHER -> ""
            }

            // Xiaomi renamed its battery setting twice, so the wording follows
            // the software version. HyperOS still carries the old MIUI value,
            // so the HyperOS one is read first.
            var xiaomiOs = -1
            var xiaomiNote = ""
            if (family == Family.XIAOMI) {
                val hyper = systemProperty("ro.mi.os.version.code")
                val miui = systemProperty("ro.miui.ui.version.name")
                xiaomiOs = when {
                    hyper.toIntOrNull() != null -> hyper.toInt()
                    hyper.isEmpty() && miui.isNotEmpty() -> 0
                    else -> -1
                }
                xiaomiNote = " hyperos=\"$hyper\" miui=\"$miui\""
            }

            var vivoNote = ""
            var vivoKnown = true
            if (family == Family.VIVO) {
                val display = systemProperty("ro.vivo.os.build.display.id")
                vivoKnown = display.contains("origin", true) || display.contains("funtouch", true)
                vivoNote = " vivo_os=\"$display\""
            }

            var oppoNote = ""
            if (family == Family.OPPO) {
                oppoNote = " oplusrom=\"${systemProperty("ro.build.version.oplusrom")}\"" +
                        " realmeui=\"${systemProperty("ro.build.version.realmeui")}\""
            }

            var huaweiNote = ""
            var harmonyNext = false
            if (family == Family.HUAWEI || family == Family.HONOR) {
                val container = systemProperty("ro.product.anco.devicetype")
                harmonyNext = family == Family.HUAWEI && container.isNotEmpty()
                huaweiNote = " emui=\"${systemProperty("ro.build.version.emui")}\"" +
                        " magic=\"${systemProperty("ro.build.version.magic")}\"" +
                        " anco=\"$container\""
            }

            val duraSpeed = isInstalled(context, PKG_DURASPEED) ||
                    readDuraSpeedSwitch(context) != null

            // Software newer than the wording DozeOff was written for.
            val newerThanCovered = Build.VERSION.SDK_INT > 36
            val wordingMayDiffer = when (family) {
                Family.XIAOMI -> xiaomiOs == -1 || xiaomiOs >= 4
                Family.VIVO -> !vivoKnown || newerThanCovered
                Family.SAMSUNG, Family.OPPO, Family.HONOR, Family.HUAWEI,
                Family.MOTOROLA -> newerThanCovered
                else -> false
            }

            val summary = "DEVICE maker=\"${Build.MANUFACTURER}\" brand=\"${Build.BRAND}\" " +
                    "model=\"${Build.MODEL}\" sdk=${Build.VERSION.SDK_INT} " +
                    "display=\"${Build.DISPLAY}\" family=$family duraspeed=$duraSpeed" +
                    xiaomiNote + vivoNote + oppoNote + huaweiNote

            return DeviceInfo(
                family = family,
                brandName = brandName,
                xiaomiOsVersion = xiaomiOs,
                hasDuraSpeed = duraSpeed,
                isHarmonyNext = harmonyNext,
                wordingMayDiffer = wordingMayDiffer,
                summary = summary
            )
        }

        /**
         * Reads one of the manufacturer's software-version values. These are
         * not part of Android's public interface, so every failure is treated
         * as "not known" and the caller falls back to its newest wording.
         */
        fun systemProperty(key: String): String {
            return try {
                val clazz = Class.forName("android.os.SystemProperties")
                val method = clazz.getMethod("get", String::class.java)
                (method.invoke(null, key) as? String)?.trim() ?: ""
            } catch (e: Throwable) {
                ""
            }
        }

        /** Whether a system app is present. Needs the matching queries entry in the manifest. */
        fun isInstalled(context: Context, packageName: String): Boolean {
            return try {
                context.packageManager.getPackageInfo(packageName, 0)
                true
            } catch (e: Throwable) {
                false
            }
        }

        /**
         * MediaTek DuraSpeed's main switch: true for on, false for off, null
         * if this phone has no such switch or won't let DozeOff read it.
         */
        fun readDuraSpeedSwitch(context: Context): Boolean? {
            return try {
                val value = Settings.Global.getString(
                    context.contentResolver, "setting.duraspeed.enabled"
                ) ?: return null
                when (value.trim()) {
                    "0" -> false
                    "" -> null
                    else -> true
                }
            } catch (e: Throwable) {
                null
            }
        }
    }
}
