package dev.kifranei.ampp.addon

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop


/** Floating material below the native-backed iOS menu controls. */
@Composable
fun AddonGlassPlayerMoreMenu(backdrop: Backdrop, dark: Boolean) {
    val shape = RoundedCornerShape(32.dp)
    Box(Modifier.fillMaxSize().addonMenuBackdropGlass(backdrop, shape))
}
