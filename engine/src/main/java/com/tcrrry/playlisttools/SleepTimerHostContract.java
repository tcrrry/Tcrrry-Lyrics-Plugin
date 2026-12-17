package com.tcrrry.playlisttools;

import android.app.Application;
import android.content.Context;
import android.os.CountDownTimer;
import android.view.View;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import static com.tcrrry.playlisttools.HostContract.field;
import static com.tcrrry.playlisttools.HostContract.method;

/** The native sleep timer can be adapted independently of the playlist contracts. */
public final class SleepTimerHostContract {
    // Module D: Hardened Sleep Timer
    final Class<?> sleepTimerClass;
    final Method sleepTimerGetInstanceMethod;
    final Method sleepTimerSetTimerMethod;
    final Method sleepTimerSetEndOfEntityMethod;
    final Method sleepTimerCleanupMethod;
    final Method sleepTimerStopPlaybackMethod;
    final Method sleepTimerGetCurrentOptionMethod;
    final Method sleepTimerSetCurrentOptionMethod;
    final Method sleepTimerGetMediaBrowserMethod;
    final Field sleepTimerIsSetField;
    final Field sleepTimerCountDownField;
    final Field sleepTimerOnFinishField;
    final Field sleepTimerOnEndedField;
    final Field sleepTimerOnSetField;
    final Field sleepTimerOnTickField;
    final Field sleepTimerCurrentOptionField;
    final Object sleepTimerOffOption;
    final Method sleepTimerPredefinedStateChangedMethod;
    final Method singleLiveEventPostEventMethod;
    final Method sleepTimerEpoxyBuildModelsMethod;
    final Method sleepTimerEpoxyGetViewModelMethod;
    final Field sleepTimerEpoxyContextField;
    final Method sleepTimerViewModelPostEventMethod;
    final int sleepTimerCloseDialogEvent;
    final Constructor<?> sleepTimerRowModelCtor;
    final Field sleepTimerRowLabelField;
    final Field sleepTimerRowSelectedField;
    final Field sleepTimerRowBoundListenerField;
    final Class<?> epoxyOnModelBoundListenerClass;
    final Method epoxyModelIdMethod;
    final Method epoxyModelOnMutationMethod;
    final Method epoxyControllerAddMethod;
    final Field epoxyDataBindingHolderField;
    final Field viewDataBindingRootField;
    final Field mediaBrowserHolderField;
    final Method mediaBrowserConnectMethod;
    final Method mediaControllerPauseMethod;
    final Method mediaControllerStopMethod;
    final Method mediaControllerSetPlayWhenReadyMethod;
    final Method mediaControllerIsPlayingMethod;
    final Method mediaControllerGetPlayWhenReadyMethod;
    final Method mediaControllerGetPlaybackStateMethod;
    final Class<?> sleepTimerTitleModelClass;
    final Method liveDataPostValueMethod;

    public SleepTimerHostContract(ClassLoader loader, boolean host1629) throws Exception {
        long hostCode = com.tcrrry.lyrics.plugin.PluginLifetime.INSTANCE.getContext().getHostVersionCode();
        boolean host1635 = host1629 && hostCode == 1635L;
        boolean host1631 = host1629 && hostCode == 1631L;
        Class<?> mediaEntityClass = loader.loadClass("com.apple.android.music.mediaapi.models.MediaEntity");
        Class<?> mutableLiveDataClass = loader.loadClass("androidx.lifecycle.MutableLiveData");
        sleepTimerClass = loader.loadClass("com.apple.android.music.playback.SleepTimer");
        Class<?> sleepTimerOptionClass = loader.loadClass(host1629 ? "com.apple.android.music.common.actionsheet.c$a" : "com.apple.android.music.common.actionsheet.d0$a");
        Class<?> mediaBrowserClass = loader.loadClass(host1635 ? "yyc" : host1631 ? "ozc" : host1629 ? "wxc" : "J4.x");
        Class<?> mediaControllerBaseClass = loader.loadClass(host1635 ? "d1d" : host1631 ? "s1d" : host1629 ? "b0d" : "J4.B");
        Class<?> singleLiveEventClass = loader.loadClass("com.apple.android.music.viewmodel.SingleLiveEventObservable");

        sleepTimerGetInstanceMethod = method(sleepTimerClass, "getInstance", sleepTimerClass, true, Application.class);
        sleepTimerSetTimerMethod = method(sleepTimerClass, "setTimer", void.class, false, long.class);
        sleepTimerSetEndOfEntityMethod = method(sleepTimerClass, "setTimerEndofEntity", void.class, false, mediaEntityClass);
        sleepTimerCleanupMethod = method(sleepTimerClass, "cleanup", void.class, false);
        sleepTimerStopPlaybackMethod = method(sleepTimerClass, "stopPlayback", void.class, false);
        sleepTimerGetCurrentOptionMethod = method(sleepTimerClass, "getCurrentlySelectedOption", sleepTimerOptionClass, false);
        sleepTimerSetCurrentOptionMethod = method(sleepTimerClass, "setCurrentlySelectedOption", void.class, false, sleepTimerOptionClass);
        sleepTimerGetMediaBrowserMethod = method(sleepTimerClass, "getMediaBrowser", mediaBrowserClass, false);

        sleepTimerIsSetField = field(sleepTimerClass, "isSleepTimerSet", boolean.class, true);
        sleepTimerCountDownField = field(sleepTimerClass, "timer", CountDownTimer.class, true);
        sleepTimerOnFinishField = field(sleepTimerClass, "onFinishLiveData", singleLiveEventClass, true);
        sleepTimerOnEndedField = field(sleepTimerClass, "onSleepTimerEndedLiveData", singleLiveEventClass, true);
        sleepTimerOnSetField = field(sleepTimerClass, "onSleepTimerSetLiveData", mutableLiveDataClass, true);
        sleepTimerOnTickField = field(sleepTimerClass, "onTickLiveData", mutableLiveDataClass, true);
        sleepTimerCurrentOptionField = field(sleepTimerClass, "currentlySelectedOption", sleepTimerOptionClass, false);
        sleepTimerOffOption = field(sleepTimerOptionClass, "TIMER_OFF", sleepTimerOptionClass, true).get(null);

        Class<?> predefinedListenerClass = loader.loadClass("com.apple.android.music.playback.SleepTimer$PredefinedTimerListener");
        sleepTimerPredefinedStateChangedMethod = method(predefinedListenerClass, "onPlaybackStateChanged", void.class, false, int.class);

        liveDataPostValueMethod = method(mutableLiveDataClass, "postValue", void.class, false, Object.class);
        singleLiveEventPostEventMethod = method(singleLiveEventClass, "postEvent", void.class, false, Object.class);

        Class<?> sleepTimerEpoxyClass = loader.loadClass("com.apple.android.music.common.actionsheet.SleepTimerEpoxyController");
        Class<?> sleepTimerVmClass = loader.loadClass("com.apple.android.music.common.actionsheet.SleepTimerViewModel");
        sleepTimerEpoxyBuildModelsMethod = method(sleepTimerEpoxyClass, "buildModels", void.class, false);
        sleepTimerEpoxyGetViewModelMethod = method(sleepTimerEpoxyClass, "getViewModel", sleepTimerVmClass, false);
        sleepTimerEpoxyContextField = field(sleepTimerEpoxyClass, "context", Context.class, false);
        sleepTimerViewModelPostEventMethod = method(sleepTimerVmClass, "postEvent", void.class, false, int.class);
        sleepTimerCloseDialogEvent = field(sleepTimerVmClass, "CLOSE_DIALOG", int.class, true).getInt(null);

        Class<?> sleepTimerRowClass = loader.loadClass(host1635 ? "dub" : host1631 ? "avb" : host1629 ? "jub" : "com.apple.android.music.s0");
        Class<?> epoxyControllerClass = loader.loadClass(host1635 ? "ue7" : host1631 ? "bf7" : host1629 ? "de7" : "com.airbnb.epoxy.r");
        Class<?> epoxyModelClass = loader.loadClass(host1635 ? "af7" : host1631 ? "hf7" : host1629 ? "je7" : "com.airbnb.epoxy.w");
        Class<?> epoxyHolderClass = loader.loadClass(host1635 ? "hd5$a" : host1631 ? "kd5$a" : host1629 ? "lc5$a" : "com.airbnb.epoxy.l$a");
        Class<?> viewDataBindingClass = loader.loadClass("androidx.databinding.ViewDataBinding");
        epoxyOnModelBoundListenerClass = loader.loadClass(host1635 ? "i1f" : host1631 ? "y1f" : host1629 ? "b1f" : "com.airbnb.epoxy.b0");

        sleepTimerRowModelCtor = sleepTimerRowClass.getDeclaredConstructor();
        sleepTimerRowModelCtor.setAccessible(true);
        sleepTimerRowLabelField = field(sleepTimerRowClass, "l", String.class, false);
        sleepTimerRowSelectedField = field(sleepTimerRowClass, "x", boolean.class, false);
        sleepTimerRowBoundListenerField = field(sleepTimerRowClass, "k", epoxyOnModelBoundListenerClass, false);
        epoxyModelIdMethod = method(epoxyModelClass, "p", void.class, false, CharSequence.class);
        epoxyModelOnMutationMethod = method(epoxyModelClass, "t", void.class, false);
        epoxyControllerAddMethod = method(epoxyControllerClass, "add", void.class, false, epoxyModelClass);
        epoxyDataBindingHolderField = field(epoxyHolderClass, "a", viewDataBindingClass, false);
        viewDataBindingRootField = field(viewDataBindingClass, "d", View.class, false);

        Class<?> mediaBrowserMgrClass = loader.loadClass(host1635 ? "ezc" : host1631 ? "tzc" : host1629 ? "cyc" : "ia.a");
        mediaBrowserHolderField = field(mediaBrowserMgrClass, "f", mediaBrowserClass, true);
        mediaBrowserConnectMethod = method(mediaBrowserMgrClass, host1629 ? "a" : "b", void.class, true);
        mediaControllerPauseMethod = method(mediaControllerBaseClass, "pause", void.class, false);
        mediaControllerStopMethod = method(mediaControllerBaseClass, "stop", void.class, false);
        mediaControllerSetPlayWhenReadyMethod = method(mediaControllerBaseClass, "setPlayWhenReady", void.class, false, boolean.class);
        mediaControllerIsPlayingMethod = method(mediaControllerBaseClass, "isPlaying", boolean.class, false);
        mediaControllerGetPlayWhenReadyMethod = method(mediaControllerBaseClass, "getPlayWhenReady", boolean.class, false);
        mediaControllerGetPlaybackStateMethod = method(mediaControllerBaseClass, "getPlaybackState", int.class, false);

        sleepTimerTitleModelClass = loader.loadClass(host1635 ? "eub" : host1631 ? "bvb" : host1629 ? "kub" : "com.apple.android.music.t0");
    }

}
