package com.tcrrry.lyrics.plugin

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArraySet

/** SDK-owned data, atomic saves, no host shared-preference files. */
class FilePreferences(private val file:File):SharedPreferences {
    private val lock=Any()
    private val listeners=CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()
    private var lastModified=if(file.isFile) file.lastModified() else -1L
    private var lastLength=if(file.isFile) file.length() else -1L
    private var lastStatNanos=System.nanoTime()
    private var values:Map<String,Any> = if(file.isFile) decode(file.readText()) else emptyMap()

    private fun notifyListeners(changed:Collection<String>) {
        if(changed.isEmpty()||listeners.isEmpty()) return
        val notify=Runnable { changed.forEach { key->listeners.forEach { it.onSharedPreferenceChanged(this@FilePreferences,key) } } }
        val mainLooper=runCatching { android.os.Looper.getMainLooper() }.getOrNull()
        val isMain=mainLooper!=null&&runCatching { android.os.Looper.myLooper()==mainLooper }.getOrDefault(false)
        if(mainLooper==null||isMain) notify.run() else android.os.Handler(mainLooper).post(notify)
    }

    private fun syncFromDisk(force:Boolean=false) {
        val changed=synchronized(lock) {
            val now=System.nanoTime()
            if(!force&&now-lastStatNanos<150_000_000L) return
            lastStatNanos=now
            val exists=file.isFile
            val modified=if(exists) file.lastModified() else -1L
            val length=if(exists) file.length() else -1L
            if(modified==lastModified&&length==lastLength) return
            val next=if(exists) runCatching { decode(file.readText()) }.getOrNull() ?: return else emptyMap()
            lastModified=modified
            lastLength=length
            if(next==values) emptyList() else (values.keys+next.keys).filter { values[it]!=next[it] }.also { values=next }
        }
        notifyListeners(changed)
    }

    override fun getAll():Map<String,*> { syncFromDisk(); return synchronized(lock){values.mapValues { (_,v)->if(v is Set<*>) v.toSet() else v }} }
    override fun getString(key:String?,defValue:String?):String? { syncFromDisk(); return synchronized(lock){values[key] as? String ?: defValue} }
    override fun getStringSet(key:String?,defValues:MutableSet<String>?):MutableSet<String>? { syncFromDisk(); return synchronized(lock){
        @Suppress("UNCHECKED_CAST") (values[key] as? Set<String>)?.toMutableSet() ?: defValues?.toMutableSet()
    } }
    override fun getInt(key:String?,defValue:Int):Int { syncFromDisk(); return synchronized(lock){values[key] as? Int ?: defValue} }
    override fun getLong(key:String?,defValue:Long):Long { syncFromDisk(); return synchronized(lock){values[key] as? Long ?: defValue} }
    override fun getFloat(key:String?,defValue:Float):Float { syncFromDisk(); return synchronized(lock){values[key] as? Float ?: defValue} }
    override fun getBoolean(key:String?,defValue:Boolean):Boolean { syncFromDisk(); return synchronized(lock){values[key] as? Boolean ?: defValue} }
    override fun contains(key:String?):Boolean { syncFromDisk(); return synchronized(lock){key in values} }
    override fun registerOnSharedPreferenceChangeListener(listener:SharedPreferences.OnSharedPreferenceChangeListener?) { if(listener!=null)listeners+=listener }
    override fun unregisterOnSharedPreferenceChangeListener(listener:SharedPreferences.OnSharedPreferenceChangeListener?) { if(listener!=null)listeners-=listener }
    override fun edit():SharedPreferences.Editor=Editor()
    private inner class Editor:SharedPreferences.Editor {
        private val changes=linkedMapOf<String,Any?>();private var clear=false
        override fun putString(key:String?,value:String?)=apply { changes[requireNotNull(key)]=value }
        override fun putStringSet(key:String?,values:MutableSet<String>?)=apply { changes[requireNotNull(key)]=values?.toSet() }
        override fun putInt(key:String?,value:Int)=apply { changes[requireNotNull(key)]=value }
        override fun putLong(key:String?,value:Long)=apply { changes[requireNotNull(key)]=value }
        override fun putFloat(key:String?,value:Float)=apply { changes[requireNotNull(key)]=value }
        override fun putBoolean(key:String?,value:Boolean)=apply { changes[requireNotNull(key)]=value }
        override fun remove(key:String?)=apply { changes[requireNotNull(key)]=null }
        override fun clear()=apply { clear=true }
        override fun apply() { if(!commit()) PluginLifetime.context.log("插件设置保存失败",null) }
        override fun commit():Boolean {
            val changed=mutableSetOf<String>()
            val success=synchronized(lock) {
                // Repeated status notifications often carry identical values. Avoid
                // serializing and fsyncing the entire history for a no-op update.
                if (file.name == "ampp-current-lyrics-source.json" && !clear &&
                    changes.all { (key,value) -> values[key] == value }) return true
                val next=(if(clear)emptyMap() else values).toMutableMap()
                if(clear)changed+=values.keys
                changes.forEach { (key,value)->if(value==null)next.remove(key) else next[key]=value;changed+=key }
                try {
                    check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
                    val temp=File.createTempFile("prefs-",".tmp",file.parentFile)
                    try {
                        FileOutputStream(temp).use { out->out.write(encode(next).toByteArray());out.fd.sync() }
                        Files.move(temp.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)
                        values=next
                        lastModified=file.lastModified()
                        lastLength=file.length()
                        lastStatNanos=System.nanoTime()
                    } finally { temp.delete() }
                    true
                } catch(_:Exception){false}
            }
            if(success) {
                notifyListeners(changed)
            }
            return success
        }
    }
    companion object {
        private fun encode(values:Map<String,Any>):String=JSONObject().apply {
            values.forEach { (key,value)->put(key,JSONObject().apply {
                put("type",when(value){is String->"string";is Int->"int";is Long->"long";is Float->"float";is Boolean->"boolean";is Set<*>->"set";else->error("不支持的设置值")})
                put("value",if(value is Set<*>) JSONArray(value.toList()) else value)
            }) }
        }.toString()
        private fun decode(text:String):Map<String,Any> {
            val root=JSONObject(text)
            return root.keys().asSequence().associateWith { key->val row=root.getJSONObject(key);when(row.getString("type")) {
                "string"->row.getString("value");"int"->row.getInt("value");"long"->row.getLong("value");"float"->row.getDouble("value").toFloat();"boolean"->row.getBoolean("value");"set"->row.getJSONArray("value").let { a->(0 until a.length()).map { a.getString(it) }.toSet() };else->error("设置类型损坏")
            } }
        }
    }
}
