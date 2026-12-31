/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.preferences

/** 宿主偏好是用户设置的唯一来源。null 表示未设置或删除，空字符串是显式值。 */
interface SettingsProvider {
    fun get(key: String): String?

    /** 先校验全部值，再一次提交；失败时抛出异常。 */
    fun update(values: Map<String, String?>)

    companion object {
        @Volatile internal var current: SettingsProvider? = null
    }
}
