package com.haifeng.motionhub.core.util

import com.haifeng.motionhub.core.HookEnv

/** 快手版本门限：保留对旧版本的适配，同时支持新版本。 */
object HostVersion {
    private val SUPPORTED_VERSIONS = listOf(
        "14.11.20.51705" to 51705L,
        "14.11.40.51911" to 51911L,
    )

    val SUPPORTED_VERSION_NAMES: String = SUPPORTED_VERSIONS.joinToString("、") { it.first }

    /** 旧版 14.11.20.51705；其余已支持版本按新版 14.11.40.51911 的混淆名处理。 */
    val isLegacy: Boolean
        get() = HookEnv.hostVersionName == "14.11.20.51705" || HookEnv.hostVersionCode == 51705L

    val isNew: Boolean get() = !isLegacy

    fun isSupported(): Boolean {
        val currentName = HookEnv.hostVersionName
        val currentCode = HookEnv.hostVersionCode
        return SUPPORTED_VERSIONS.any { (name, code) ->
            currentName == name && (currentCode == 0L || currentCode == code)
        }
    }
}
