/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package org.ezbook.server.engine

import com.dokar.quickjs.QuickJs

/** 由 quickjs-kt 的类初始化器加载唯一的 JNI 库，不自行猜测 APK 解压路径。 */
object JsNativeLoader {
    val LIBS = listOf("quickjs")

    fun load() {
        val type = QuickJs::class.java
        Class.forName(type.name, true, type.classLoader)
    }
}
