/*
 * Ported from Sing for Android (https://github.com/22cms/sing-for-android)
 * Copyright (C) 2025-2026 Sing for Android contributors (GPL-3.0)
 * Modified for AM++ AudioEnhancer on-demand native library loading (2026-12-09).
 */
package org.francasio.sing.util

/**
 * JNI bridge for process environment variables and dynamic native library loading hooks.
 * Matches upstream Sing for Android v1.2 libsing_dsp.so JNI exports verbatim.
 */
object NativeEnv {
    @Volatile
    var dspLoader: (() -> Boolean)? = null

    @Volatile
    var mnnLoader: (() -> Boolean)? = null

    @Volatile
    private var dspLoaded: Boolean = false

    @Volatile
    private var mnnLoaded: Boolean = false

    fun markDspLoaded() {
        dspLoaded = true
    }

    fun markMnnLoaded() {
        mnnLoaded = true
    }

    fun isDspLoaded(): Boolean = dspLoaded

    fun isMnnLoaded(): Boolean = mnnLoaded

    fun ensureDspLoaded(): Boolean {
        if (dspLoaded) return true
        synchronized(this) {
            if (dspLoaded) return true
            val loader = dspLoader
            if (loader != null && loader()) {
                dspLoaded = true
                return true
            }
            return try {
                System.loadLibrary("sing_dsp")
                dspLoaded = true
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun ensureMnnLoaded(): Boolean {
        if (mnnLoaded) return true
        synchronized(this) {
            if (mnnLoaded) return true
            val loader = mnnLoader
            if (loader != null && loader()) {
                mnnLoaded = true
                return true
            }
            return try {
                System.loadLibrary("MNN")
                mnnLoaded = true
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun safeSetenv(name: String, value: String): Boolean {
        if (ensureDspLoaded()) {
            try {
                if (setenv(name, value)) return true
            } catch (_: Throwable) {
                // Fall through to android.system.Os.setenv
            }
        }
        return try {
            val osClass = Class.forName("android.system.Os")
            val method = osClass.getMethod("setenv", String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            method.invoke(null, name, value, true)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun safeChdir(path: String): Boolean {
        if (!ensureDspLoaded()) return false
        return try {
            chdir(path)
        } catch (_: Throwable) {
            false
        }
    }

    external fun setenv(name: String, value: String): Boolean
    external fun chdir(path: String): Boolean
}
