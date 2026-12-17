package com.tcrrry.playbackintent;

import android.graphics.PorterDuff;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;
import dev.amenhancer.plugin.api.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Adds experimental repeat to the native repeat control in the queue. */
final class NativeRepeatButtonBridge {
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Map<Object,RadioRepeatExperiment.Snapshot> bindings=new WeakHashMap<>();
    private final Field root;
    private final Method render, click, invalidate, setMask;
    private final HostContract host;
    private final RadioRepeatExperiment radio;
    private final RepeatCommand command;
    private final PluginContext runtime;
    private volatile boolean active;
    private final Runnable refreshTask=this::refreshBindings;
    private void refreshBindings() {
        for(Object binding:new ArrayList<>(bindings.keySet())) {
            try { invalidate.invoke(binding); render.invoke(binding); }
            catch(Exception error) { runtimeLog(error); }
        }
        if(!active) bindings.clear();
    }
    NativeRepeatButtonBridge(PluginContext runtime,HostContract host,RadioRepeatExperiment radio,
            RepeatCommand command) throws Exception {
        this.runtime=runtime; this.host=host; this.radio=radio; this.command=command;
        ClassLoader loader=runtime.getHostClassLoader();
        boolean is1635 = runtime.getHostVersionCode() == 1635L;
        boolean is1631 = runtime.getHostVersionCode() == 1631L;
        boolean is1629 = is1635 || is1631 || runtime.getHostVersionCode() == 1629L;
        boolean uses1622Binding = runtime.getHostVersionCode() == 1622L || runtime.getHostVersionCode() == 1626L;
        Class<?> owner = loader.loadClass(is1635 ? "ova" : is1631 ? "vva" : is1629 ? "mua" : (uses1622Binding ? "q8.i8" : "q8.j8"));
        root = loader.loadClass("androidx.databinding.ViewDataBinding").getDeclaredField("d");
        if (root.getType() != View.class) throw new IllegalStateException("Unexpected binding root");
        root.setAccessible(true);
        render = owner.getDeclaredMethod(is1629 ? "k" : "l");
        click = owner.getDeclaredMethod("a", View.class, int.class);
        invalidate = owner.getDeclaredMethod(is1629 ? "w" : (uses1622Binding ? "x" : "z"));
        setMask=loader.loadClass("com.apple.android.music.common.views.MaskingView").getDeclaredMethod("setMask",int.class);
        for(Method method:new Method[]{render,click,invalidate,setMask}) {
            if(method.getReturnType()!=void.class) throw new IllegalStateException("Unexpected native method");
            method.setAccessible(true);
        }
    }
    void register(List<PluginRegistration> registrations) {
        registrations.add(runtime.getHooks().observe(render,new PluginObserver() {
            @Override public void after(PluginObservation call) {
                if(!active || call.getThrowable()!=null || Looper.myLooper()!=Looper.getMainLooper()) return;
                try { decorate(call.getReceiver()); } catch(Exception error) { runtimeLog(error); }
            }
        }));
        registrations.add(runtime.getHooks().hook(click,false,new PluginHook() {
            @Override public void before(PluginCall call) throws Exception {
                if(!active || Looper.myLooper()!=Looper.getMainLooper()) return;
                Object binding=call.getReceiver();
                RadioRepeatExperiment.Snapshot displayed=bindings.get(binding);
                if(displayed==null || !displayed.eligible) return;
                View button=button(binding);
                if(button==null || call.getArguments()[0]!=button || !button.isAttachedToWindow()) return;
                try {
                    if(command.change(displayed,null)) {
                        call.returnResult(null);
                        refresh();
                    }
                } catch(Exception error) { runtimeLog(error); }
            }
        }));
    }
    private View button(Object binding) throws Exception {
        View queue=(View)root.get(binding);
        return queue.findViewById(resource(queue,"id","button_repeat"));
    }
    private int resource(View view,String type,String name) {
        int id=view.getResources().getIdentifier(name,type,"com.apple.android.music");
        if(id==0) throw new IllegalStateException("Missing native resource: "+type+"/"+name);
        return id;
    }
    private void decorate(Object binding) throws Exception {
        RadioRepeatExperiment.Snapshot snapshot=host.radioSnapshot(radio.latest());
        RadioRepeatExperiment.Snapshot previous=bindings.put(binding,snapshot);
        if(!snapshot.eligible || host.repeat(snapshot.manager)!=0) {
            bindings.put(binding,RadioRepeatExperiment.Snapshot.unavailable(snapshot.manager));
            if(previous!=null && previous.eligible) invalidate.invoke(binding);
            return;
        }
        View button=button(binding);
        if(button==null) return;
        ImageView off=button.findViewById(resource(button,"id","button_off"));
        View on=button.findViewById(resource(button,"id","button_on"));
        if(off==null || !setMask.getDeclaringClass().isInstance(on)) return;
        boolean selected=radio.effective(snapshot.manager,0,snapshot)==1;
        int icon=resource(button,"drawable",selected ? "nowplaying_repeatone" : "nowplaying_repeat");
        off.setImageResource(icon); setMask.invoke(on,icon);
        off.setColorFilter(button.getContext().getColor(resource(button,"color","white")),PorterDuff.Mode.SRC_IN);
        off.setVisibility(selected ? View.INVISIBLE : View.VISIBLE);
        on.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
        button.setSelected(selected);
        button.setContentDescription(button.getResources().getString(resource(button,"string","repeat"))+" "
                +button.getResources().getString(resource(button,"string",selected ? "repeat_once" : "off")));
    }
    void start() { active=true; }
    void refresh() { main.removeCallbacks(refreshTask); main.post(refreshTask); }
    void stop() { active=false; refresh(); }
    private void runtimeLog(Exception error) { runtime.log("Native repeat control unavailable",error); }
}
