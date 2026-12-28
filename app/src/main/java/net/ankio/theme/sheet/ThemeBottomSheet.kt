/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 */

package net.ankio.theme.sheet

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeSurface

/** 底部弹层外形：顶圆角贴底，或四角圆角浮层卡片。 */
enum class ThemeSheetShape {
    /** 贴底宽屏，仅顶部 [ThemeSheetTopCorner] 圆角。 */
    TopRounded,
    /** 左右留白、四角均为 [ThemeSheetTopCorner] 的浮层卡片。 */
    FullyRounded,
}

/** BottomSheet 圆角半径（顶圆角 / 全圆角共用）。 */
val ThemeSheetTopCorner = 28.dp

/** 全圆角浮层卡片相对屏幕左右的留白。 */
val ThemeSheetFullyRoundedHorizontalMargin = 16.dp

/** 全圆角浮层卡片在系统导航条之上的额外留白。 */
val ThemeSheetFullyRoundedBottomMargin = 24.dp

/** 全圆角：整卡抬离屏幕底（先避让导航条，再叠加设计留白）。 */
internal fun Modifier.fullyRoundedSheetInsets(): Modifier = this
    .padding(horizontal = ThemeSheetFullyRoundedHorizontalMargin)
    .navigationBarsPadding()
    .padding(bottom = ThemeSheetFullyRoundedBottomMargin)

internal fun sheetShape(shape: ThemeSheetShape): Shape = when (shape) {
    ThemeSheetShape.TopRounded -> RoundedCornerShape(
        topStart = ThemeSheetTopCorner,
        topEnd = ThemeSheetTopCorner,
    )
    ThemeSheetShape.FullyRounded -> RoundedCornerShape(ThemeSheetTopCorner)
}

@Composable
internal fun SheetContainer(
    shape: ThemeSheetShape = ThemeSheetShape.TopRounded,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    ThemeSurface(
        modifier = modifier.fillMaxWidth()
            .then(if (shape == ThemeSheetShape.FullyRounded) Modifier.fullyRoundedSheetInsets() else Modifier),
        shape = sheetShape(shape),
        color = AnkioTheme.design.colors.card,
    ) {
        SheetContent(shape, content)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeBottomSheet(
    onDismissRequest: () -> Unit,
    shape: ThemeSheetShape = ThemeSheetShape.TopRounded,
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    val sheetModifier = when (shape) {
        ThemeSheetShape.TopRounded -> Modifier
        ThemeSheetShape.FullyRounded -> Modifier.fullyRoundedSheetInsets()
    }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        modifier = sheetModifier,
        shape = sheetShape(shape),
        containerColor = AnkioTheme.design.colors.card,
    ) {
        SheetContent(shape) { content(onDismissRequest) }
    }
}

@Composable
private fun SheetContent(shape: ThemeSheetShape, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = AnkioTheme.design.dimens.cardPadding, vertical = 16.dp)
            .then(if (shape == ThemeSheetShape.TopRounded) Modifier.navigationBarsPadding() else Modifier),
        content = content,
    )
}
