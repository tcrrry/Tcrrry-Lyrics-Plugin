package dev.kifranei.ampp.media

import com.tcrrry.audioenhancer.UsbExclusiveCoordinator
import com.tcrrry.lyrics.sing.SingCoordinator
import dev.amenhancer.plugin.api.PluginCall
import dev.amenhancer.plugin.api.PluginContext
import dev.amenhancer.plugin.api.PluginHook
import dev.amenhancer.plugin.api.PluginHooks
import dev.amenhancer.plugin.api.PluginRegistration

/**
 * Coordinates single-endpoint audio modes (USB Exclusive UAC output & real-time Sing vocal
 * separation) with AM++ AutoMix / Apple Music dual-deck crossfade.
 *
 * A physical UAC 1.0/2.0 USB DAC exposes only one PCM endpoint: if AM++ AutoMix starts Deck B
 * while Deck A still holds the exclusive DAC, Deck B cannot open a stream, stalls for ~900 ms
 * (`clockStalled`), and AM++'s abort path triggers `reseek()` on Deck A — causing repeated tail
 * audio and a failed transition. Likewise, real-time Sing separation shares one ONNX stream.
 *
 * Returning `true` from `PlayerAudioFadeControl.areSequentialItems` while either single-endpoint
 * mode is active causes both AM++ AutoMix (`refreshCandidate -> "sequential"`, `blockPair = false`)
 * and Apple Music's native fade controller to play tracks cleanly gapless without pre-positioning
 * Deck B or re-seeking Deck A, and automatically resumes AutoMix as soon as USB Exclusive / Sing
 * becomes inactive (e.g. DAC unplugged, Bluetooth/speaker playback, or toggle turned off).
 */
internal object AutoMixDualDeckGuard {
    private const val FADE_CONTROL = "com.apple.android.music.playback.player.PlayerAudioFadeControl"
    private const val FADE_COMPANION = "$FADE_CONTROL\$Companion"

    enum class YieldReason {
        NONE,
        USB_EXCLUSIVE,
        SING_SEPARATION,
    }

    @JvmStatic
    fun currentYieldReason(
        usbExclusiveBlocked: Boolean = UsbExclusiveCoordinator.isExclusiveDualDeckBlocked(),
        singActive: Boolean = SingCoordinator.isSeparationActive(),
    ): YieldReason = when {
        usbExclusiveBlocked -> YieldReason.USB_EXCLUSIVE
        singActive -> YieldReason.SING_SEPARATION
        else -> YieldReason.NONE
    }

    @JvmStatic
    fun shouldBlockDualDeck(
        usbExclusiveBlocked: Boolean = UsbExclusiveCoordinator.isExclusiveDualDeckBlocked(),
        singActive: Boolean = SingCoordinator.isSeparationActive(),
    ): Boolean = currentYieldReason(usbExclusiveBlocked, singActive) != YieldReason.NONE

    @JvmStatic
    fun shortLabel(reason: YieldReason = currentYieldReason()): String? = when (reason) {
        YieldReason.USB_EXCLUSIVE -> "USB 独占避让"
        YieldReason.SING_SEPARATION -> "人声分离避让"
        YieldReason.NONE -> null
    }

    @JvmStatic
    fun bannerText(reason: YieldReason = currentYieldReason()): String? = when (reason) {
        YieldReason.USB_EXCLUSIVE ->
            "USB 独占直出中 · 单路硬件直通不支持双轨混音，已自动切换无缝连播以防尾音重复（关闭独占或拔出 DAC 后自动恢复）"
        YieldReason.SING_SEPARATION ->
            "人声分离运行中 · 已自动避让双轨混音以防音频错位（关闭人声分离后自动恢复）"
        YieldReason.NONE -> null
    }

    fun install(context: PluginContext): PluginRegistration? {
        val loader = context.hostClassLoader ?: return null
        val fadeCls = runCatching { Class.forName(FADE_CONTROL, false, loader) }.getOrNull() ?: return null
        val companionCls = runCatching { Class.forName(FADE_COMPANION, false, loader) }.getOrNull()
        val targets = listOfNotNull(fadeCls, companionCls).flatMap { cls ->
            cls.declaredMethods.filter { it.name == "areSequentialItems" && it.parameterCount == 2 }
                .onEach { it.isAccessible = true }
        }
        if (targets.isEmpty()) return null
        val hook = object : PluginHook {
            override fun before(call: PluginCall) {
                if (shouldBlockDualDeck()) {
                    call.returnResult(true)
                }
            }
        }
        val registrations = ArrayList<PluginRegistration>(targets.size)
        for (method in targets) {
            runCatching {
                registrations += context.hooks.hook(method, PluginHooks.PRIORITY_HIGH, false, hook)
            }
        }
        if (registrations.isEmpty()) return null
        return PluginRegistration {
            registrations.asReversed().forEach { runCatching { it.close() } }
        }
    }
}
