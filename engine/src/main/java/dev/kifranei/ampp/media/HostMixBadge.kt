package dev.kifranei.ampp.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import java.lang.reflect.Method
import dev.kifranei.ampp.media.HostMixPolicy.Decision

/** Keep the host badge and its shimmer until tapped. No overlay or progress polling. */
internal object HostMixBadge {
    fun install(loader: ClassLoader, scope: PluginScope, current: () -> Decision?) {
        val owner = loader.loadClass("dev.amenhancer.player.PlayerAutoMixKt")
        val bridge = owner.declaredMethods.single { it.name == "access\$AutoMixProgressBadge" && it.parameterCount == 6 }
        val types = bridge.parameterTypes
        check(types[3] == TextStyle::class.java && types[4] == Composer::class.java && bridge.returnType == Void.TYPE)
        val original = owner.getDeclaredMethod("AutoMixProgressBadge", *types).apply { isAccessible = true }
        MediaRuntime.hookMethod(bridge,object : PluginMethodHook() {
            @Suppress("UNCHECKED_CAST")
            override fun beforeHookedMethod(param: MethodHookParam) {
                val decision = current() ?: return
                val args = param.args
                val style = args[3] as? TextStyle ?: return
                val composer = args[4] as? Composer ?: return
                val render: @Composable () -> Unit = {
                    Badge(original,args[0],args[1],args[2] == true,style,decision)
                }
                (render as Function2<Composer,Int,Unit>).invoke(composer,0)
                param.result = null
            }
        },scope)
    }

    @OptIn(InternalComposeApi::class)
    @Composable
    private fun Badge(method: Method, ui: Any?, title: Any?, running: Boolean, style: TextStyle, decision: Decision) {
        var detail by remember(decision) { mutableStateOf(false) }
        Box(Modifier.clickable(onClickLabel = if (detail) "显示智能混音" else "查看混音决策") { detail = !detail }) {
            if (detail) BasicText(decision.badge, style = style.copy(color=Color.White,fontSize=12.sp),
                maxLines=1,softWrap=false)
            else method.invoke(null,ui,title,running,style,currentComposer,0)
        }
    }
}
