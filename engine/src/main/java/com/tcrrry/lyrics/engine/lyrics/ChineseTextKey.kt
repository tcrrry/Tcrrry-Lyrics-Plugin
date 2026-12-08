package com.tcrrry.lyrics.engine.lyrics

import android.os.Build
import android.icu.text.Transliterator
import androidx.annotation.RequiresApi

/** Comparison only: retain source and display strings, reject collisions at lookup sites. */
internal object ChineseTextKey {
    @RequiresApi(29)
    private object Converter { val value:Transliterator=Transliterator.getInstance("Traditional-Simplified") }
    @Synchronized fun of(text:String):String {
        if(Build.VERSION.SDK_INT<29 || text.any { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' || it in '\uAC00'..'\uD7A3' }) return text
        return Converter.value.transliterate(text)
    }
}
