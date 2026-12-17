package com.tcrrry.playlisttools;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

public final class HostContract {
    // Module A: MediaLibrary & Playlist query
    final Object facadeHolderInstance;
    final Method mlInstanceMethod;
    final Method isReadyMethod;
    final Method queryLibraryPlaylistsMethod;
    final Method queryItemsFromPlaylistMethod;
    final Method queryItemsFromAlbumMethod;
    final Method blockingGetMethod;
    final Constructor<?> playlistQueryBuilderCtor;
    final Method playlistQueryBuildMethod;
    final Constructor<?> itemQueryBuilderCtor;
    final Method itemQueryBuildMethod;
    final Method itemInfoFromCollectionItemMethod;
    final Method itemInfoReleaseMethod;
    final Method resultsCountMethod;
    final Method resultsItemAtMethod;
    final Method resultsReleaseMethod;

    // Host model classes
    final Class<?> baseContentItemClass;
    final Class<?> basePlaybackItemClass;
    final Method baseContentGetPidMethod;
    final Class<?> delegatingCollectionItemClass;
    final Field delegatingItemField;
    final Class<?> albumCollectionItemClass;
    final Class<?> playlistCollectionItemClass;

    // Module C: Playlist ActionSheet menu
    final Class<?> actionSheetTargetAdapterClass;
    final Field actionSheetTargetContextField;
    final Field actionSheetTargetItemField;
    final Field actionSheetCommandsField;
    final Method actionSheetGetItemCountMethod;
    final Method actionSheetGetItemAtIndexMethod;
    final Field actionSheetFragmentField;
    final Field actionSheetClickTargetItemField;
    final Method actionSheetItemClickMethod;
    final Method actionSheetDismissMethod;
    final Constructor<?> commonHeaderItemCtor;
    final Method commonHeaderSetEnabledMethod;
    final Method baseContentSetIdMethod;
    final Method baseContentGetIdMethod;
    final int actionSheetExportIconResId;
    final int actionSheetPlayNextIconResId;
    final int actionSheetAddToQueueIconResId;

    final Class<?> sortDescriptorClass;
    final Class<?> sortFieldEnumClass;
    final Class<?> sortOrderEnumClass;
    final Constructor<?> sortDescriptorCtor;
    final Method sortFieldValueMethod;
    final Method sortOrderValueMethod;
    final Field queryBuilderSortField;

    public HostContract(ClassLoader loader) throws Exception {
        this(loader, false);
    }

    public HostContract(ClassLoader loader, boolean host1629) throws Exception {
        long hostCode = com.tcrrry.lyrics.plugin.PluginLifetime.INSTANCE.getContext().getHostVersionCode();
        boolean host1635 = host1629 && hostCode == 1635L;
        boolean host1631 = host1629 && hostCode == 1631L;
        Class<?> facadeHolderClass = loader.loadClass("com.apple.android.music.mediaapi.repository.MediaLibraryFacadeHolder");
        Class<?> facadeCompanionClass = loader.loadClass("com.apple.android.music.mediaapi.repository.MediaLibraryFacadeHolder$Companion");
        Field companionField = field(facadeHolderClass, "Companion", facadeCompanionClass, true);
        Object companion = companionField.get(null);
        Method getInstanceMethod = method(facadeCompanionClass, "getInstance", facadeHolderClass, false);
        facadeHolderInstance = getInstanceMethod.invoke(companion);
        if (facadeHolderInstance == null) {
            throw new IllegalStateException("MediaLibraryFacadeHolder.getInstance() returned null");
        }

        Class<?> mediaLibraryClass = loader.loadClass("com.apple.android.medialibrary.library.MediaLibrary");
        mlInstanceMethod = method(facadeHolderClass, "mlInstance", mediaLibraryClass, false);
        isReadyMethod = method(mediaLibraryClass, "isReady", boolean.class, false);

        Class<?> queryParamsInterface = loader.loadClass(host1635 ? "p8d" : host1631 ? "f9d" : host1629 ? "n7d" : "N6.g");
        Class<?> itemInfoClass = loader.loadClass(host1635 ? "p1a" : host1631 ? "m1a" : host1629 ? "l0a" : "M6.d");
        Class<?> singleClass = loader.loadClass(host1635 ? "wjj" : host1631 ? "rjj" : host1629 ? "xij" : "zh.m");
        queryLibraryPlaylistsMethod = method(mediaLibraryClass, host1629 ? "u" : "R", singleClass, false, queryParamsInterface);
        queryItemsFromPlaylistMethod = method(mediaLibraryClass, host1629 ? "V" : "e", singleClass, false, itemInfoClass, queryParamsInterface);
        queryItemsFromAlbumMethod = method(mediaLibraryClass, host1629 ? "W" : "d", singleClass, false, itemInfoClass, queryParamsInterface);
        blockingGetMethod = method(singleClass, host1629 ? "c" : "d", Object.class, false);

        Class<?> playlistQueryBuilderClass = loader.loadClass(host1635 ? "vcg$a" : host1631 ? "qdg$a" : host1629 ? "ocg$a" : "N6.i$a");
        playlistQueryBuilderCtor = playlistQueryBuilderClass.getDeclaredConstructor();
        playlistQueryBuilderCtor.setAccessible(true);
        playlistQueryBuildMethod = method(playlistQueryBuilderClass, "a", queryParamsInterface, false);

        Class<?> itemQueryBuilderClass = loader.loadClass(host1635 ? "d2a$a" : host1631 ? "a2a$a" : host1629 ? "z0a$a" : "N6.f$a");
        itemQueryBuilderCtor = itemQueryBuilderClass.getDeclaredConstructor();
        itemQueryBuilderCtor.setAccessible(true);
        itemQueryBuildMethod = method(itemQueryBuilderClass, "a", queryParamsInterface, false);

        Class<?> collectionItemViewClass = loader.loadClass("com.apple.android.music.model.CollectionItemView");
        itemInfoFromCollectionItemMethod = method(itemInfoClass, "a", itemInfoClass, true, collectionItemViewClass);
        itemInfoReleaseMethod = method(itemInfoClass, "d", void.class, false);

        Class<?> queryResultsClass = loader.loadClass(host1635 ? "dbi" : host1631 ? "vbi" : host1629 ? "h9i" : "com.apple.android.medialibrary.results.l");
        resultsCountMethod = method(queryResultsClass, "getItemCount", int.class, false);
        resultsItemAtMethod = method(queryResultsClass, "getItemAtIndex", collectionItemViewClass, false, int.class);
        resultsReleaseMethod = method(queryResultsClass, "release", void.class, false);

        baseContentItemClass = loader.loadClass("com.apple.android.music.model.BaseContentItem");
        basePlaybackItemClass = loader.loadClass("com.apple.android.music.model.BasePlaybackItem");
        baseContentGetPidMethod = method(baseContentItemClass, "getPersistentId", long.class, false);
        delegatingCollectionItemClass = loader.loadClass("com.apple.android.music.model.extensions.DelegatingCollectionItemView");
        delegatingItemField = field(delegatingCollectionItemClass, "item", collectionItemViewClass, false);
        albumCollectionItemClass = loader.loadClass("com.apple.android.music.model.AlbumCollectionItem");
        playlistCollectionItemClass = loader.loadClass("com.apple.android.music.model.PlaylistCollectionItem");
        // Module C: Playlist ActionSheet menu
        actionSheetTargetAdapterClass = loader.loadClass((host1635 || host1631) ? "gh" : host1629 ? "jh" : "com.apple.android.music.common.actionsheet.t");
        actionSheetTargetContextField = field(actionSheetTargetAdapterClass, "a", Context.class, false);
        actionSheetTargetItemField = field(actionSheetTargetAdapterClass, "b", collectionItemViewClass, false);
        Field commandsField = null;
        try {
            commandsField = field(actionSheetTargetAdapterClass, "c", List.class, false);
        } catch (Throwable ignored) {}
        actionSheetCommandsField = commandsField;
        actionSheetGetItemCountMethod = method(actionSheetTargetAdapterClass, "getItemCount", int.class, false);
        actionSheetGetItemAtIndexMethod = method(actionSheetTargetAdapterClass, "getItemAtIndex", collectionItemViewClass, false, int.class);

        Class<?> actionSheetClickHandlerClass = loader.loadClass((host1635 || host1631) ? "qg" : host1629 ? "tg" : "com.apple.android.music.common.actionsheet.e");
        Class<?> actionSheetFragmentClass = loader.loadClass("com.apple.android.music.common.actionsheet.ActionSheetDialogFragment");
        actionSheetFragmentField = field(actionSheetClickHandlerClass, host1635 ? "N" : host1629 ? "Q" : "T", actionSheetFragmentClass, false);
        actionSheetClickTargetItemField = field(actionSheetClickHandlerClass, host1635 ? "Q" : host1629 ? "T" : "W", collectionItemViewClass, false);
        actionSheetItemClickMethod = method(actionSheetClickHandlerClass, host1629 ? "w" : "z", void.class, false, int.class, View.class, collectionItemViewClass);
        actionSheetDismissMethod = method(actionSheetFragmentClass, "dismiss", void.class, false);

        Class<?> commonHeaderClass = loader.loadClass("com.apple.android.music.model.CommonHeaderCollectionItem");
        commonHeaderItemCtor = commonHeaderClass.getDeclaredConstructor(String.class, Drawable.class);
        commonHeaderItemCtor.setAccessible(true);
        commonHeaderSetEnabledMethod = method(commonHeaderClass, "setEnabled", void.class, false, boolean.class);
        baseContentSetIdMethod = method(baseContentItemClass, "setId", void.class, false, String.class);
        baseContentGetIdMethod = method(baseContentItemClass, "getId", String.class, false);

        Class<?> actionSheetActionEnumClass = loader.loadClass((host1635 || host1631) ? "ph" : host1629 ? "sh" : "com.apple.android.music.common.actionsheet.A");
        Object downloadAction = field(actionSheetActionEnumClass, "DOWNLOAD", actionSheetActionEnumClass, true).get(null);
        Field iconResField = field(actionSheetActionEnumClass, "iconResourceId", int.class, false);
        actionSheetExportIconResId = iconResField.getInt(downloadAction);
        int playNextIconRes = 0;
        try {
            Object playNextAction = field(actionSheetActionEnumClass, "PLAY_NEXT", actionSheetActionEnumClass, true).get(null);
            playNextIconRes = iconResField.getInt(playNextAction);
        } catch (Throwable ignored) {}
        actionSheetPlayNextIconResId = playNextIconRes;

        int queueIconRes = 0;
        try {
            Object addQueueAction = field(actionSheetActionEnumClass, "ADD_TO_QUEUE", actionSheetActionEnumClass, true).get(null);
            queueIconRes = iconResField.getInt(addQueueAction);
        } catch (Throwable ignored) {}
        actionSheetAddToQueueIconResId = queueIconRes;

        sortDescriptorClass = loader.loadClass(host1635 ? "k6k" : host1631 ? "t5k" : host1629 ? "b5k" : "N6.l");
        sortFieldEnumClass = loader.loadClass(host1635 ? "k6k$a" : host1631 ? "t5k$a" : host1629 ? "b5k$a" : "N6.l$a");
        sortOrderEnumClass = loader.loadClass(host1635 ? "k6k$b" : host1631 ? "t5k$b" : host1629 ? "b5k$b" : "N6.l$b");
        sortDescriptorCtor = sortDescriptorClass.getDeclaredConstructor(sortFieldEnumClass, sortOrderEnumClass);
        sortDescriptorCtor.setAccessible(true);
        sortFieldValueMethod = method(sortFieldEnumClass, host1629 ? "g" : "e", int.class, false);
        sortOrderValueMethod = method(sortOrderEnumClass, "a", int.class, false);
        Class<?> itemQueryBaseBuilderClass = loader.loadClass(host1635 ? "q8d$a" : host1631 ? "g9d$a" : host1629 ? "o7d$a" : "N6.h$a");
        queryBuilderSortField = field(itemQueryBaseBuilderClass, "a", sortDescriptorClass, false);
    }

    static Method method(Class<?> owner, String name, Class<?> result, boolean isStatic, Class<?>... args) throws Exception {
        Method value = owner.getDeclaredMethod(name, args);
        if (value.getReturnType() != result || Modifier.isStatic(value.getModifiers()) != isStatic) {
            throw new IllegalStateException("Host method mismatch: " + owner.getName() + "." + name);
        }
        value.setAccessible(true);
        return value;
    }

    static Field field(Class<?> owner, String name, Class<?> type, boolean isStatic) throws Exception {
        Field value = owner.getDeclaredField(name);
        if (value.getType() != type || Modifier.isStatic(value.getModifiers()) != isStatic) {
            throw new IllegalStateException("Host field mismatch: " + owner.getName() + "." + name);
        }
        value.setAccessible(true);
        return value;
    }
}
