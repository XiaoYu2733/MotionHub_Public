package com.haifeng.motionhub.core.util

import com.haifeng.motionhub.core.HookEnv

/** 快手宿主版本管理。 */
object HostVersion {
    const val KUAISHOU_14_11_20_51705: Long = 51705L
    const val KUAISHOU_14_11_40_51911: Long = 51911L

    val SUPPORTED_VERSION_NAMES: String = "14.11.20.51705、14.11.40.51911"

    val defaultVersionName: String get() = "14.11.40.51911"

    fun getVersionCode(): Long = HookEnv.hostVersionCode

    fun getVersionName(): String = HookEnv.hostVersionName

    fun isV14_11_20_51705(): Boolean = matches(KUAISHOU_14_11_20_51705, "14.11.20.51705")

    fun isV14_11_40_51911(): Boolean = matches(KUAISHOU_14_11_40_51911, "14.11.40.51911")

    fun isSupported(): Boolean = isV14_11_20_51705() || isV14_11_40_51911()

    private fun matches(code: Long, name: String): Boolean {
        val currentCode = getVersionCode()
        val currentName = getVersionName()
        return currentCode == code || (currentCode == 0L && currentName == name)
    }
}
