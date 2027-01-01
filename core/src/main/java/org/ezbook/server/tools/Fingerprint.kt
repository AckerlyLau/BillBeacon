/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.tools

import com.google.gson.Gson
import java.security.MessageDigest

private val fingerprintGson = Gson()

/** 计算结构化字段的稳定 SHA-256 指纹，供镜像、去重、退款及规则确认快照共用。 */
internal fun fingerprint(vararg fields: Any): String {
    val bytes = fingerprintGson.toJson(fields).toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}
