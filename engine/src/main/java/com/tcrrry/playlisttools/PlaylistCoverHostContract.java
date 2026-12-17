package com.tcrrry.playlisttools;

import android.net.Uri;
import android.os.Bundle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static com.tcrrry.playlisttools.HostContract.field;
import static com.tcrrry.playlisttools.HostContract.method;

/** Cover edits and artwork caches use their own per-build descriptors. */
public final class PlaylistCoverHostContract {
    final Class<?> delegatingCollectionItemClass;
    final Class<?> playlistCollectionItemClass;
    final Class<?> mediaApiPlaylistClass;
    // Module B: Playlist cover fix
    final Class<?> editViewModelClass;
    final Method updateWithCroppedImageMethod;
    final Method populateCoversDataMethod;
    final Method setCoverSelectedMethod;
    final Field playlistImageUrlField;
    final Field initStateField;
    final Field pidField;
    final Field playlistEditSessionField;
    final Object customArtworkState;

    final Method newUpdateWithCroppedImageMethod;
    final Field newPidField;
    final Field newPlaylistImageUrlField;

    final Object propArtworkUrl;
    final Object propCoverRecipe;
    final Method sessionGetPropertyMethod;
    final Method sessionJ9PidMethod;
    final Method sessionJ6PidMethod;
    final Method sessionImplASetPropertyMethod;
    final Method sessionImplQSetPropertyMethod;
    final Method svMediaErrorCodeMethod;

    final Method baseContentGetImageUrlMethod;
    final Method baseContentSetImageUrlMethod;
    final Method baseContentGetPidMethod;
    final Method playlistItemGetImageUrlsMethod;
    final Method playlistItemSetRecipeMethod;
    final Method mediaEntityGetImageUrlMethod;
    final Method mediaEntityGetPidMethod;
    final Method mediaApiPlaylistToCollectionItemMethod;
    final Method mlArtworkObserverOnChangedMethod;
    final Field mlArtworkObserverItemField;
    final Method commonNResolveEntityKeyMethod;
    final Field delegatingItemField;
    final Method delegatingGetPidMethod;
    final Method delegatingSetImageUrlMethod;
    final Method delegatingSetImageUrlVariantMethod;
    final Method delegatingSetImageUrlsMethod;
    final Field playlistHeaderLiveImageUrlsField;
    final Method playlistAddHeaderModelMethod;
    final Method playlistCreateArtworkRecipeCoverMethod;
    final Method liveDataPostValueMethod;

    // Optional cache invalidator
    final Object imageCacheInstance;
    final Method imageCacheClearPid1Method;
    final Method imageCacheClearPid2Method;

    public PlaylistCoverHostContract(ClassLoader loader, boolean host1629) throws Exception {
        long hostCode = com.tcrrry.lyrics.plugin.PluginLifetime.INSTANCE.getContext().getHostVersionCode();
        boolean host1635 = host1629 && hostCode == 1635L;
        boolean host1631 = host1629 && hostCode == 1631L;
        Class<?> collectionItemViewClass = loader.loadClass("com.apple.android.music.model.CollectionItemView");
        Class<?> baseContentItemClass = loader.loadClass("com.apple.android.music.model.BaseContentItem");
        playlistCollectionItemClass = loader.loadClass("com.apple.android.music.model.PlaylistCollectionItem");
        Class<?> mediaEntityClass = loader.loadClass("com.apple.android.music.mediaapi.models.MediaEntity");
        mediaApiPlaylistClass = loader.loadClass("com.apple.android.music.mediaapi.models.Playlist");

        editViewModelClass = loader.loadClass("com.apple.android.music.collection.mediaapi.viewmodel.PlaylistEditViewModel");
        updateWithCroppedImageMethod = method(editViewModelClass, "updatePlaylistWithCroppedImage", void.class, false, Uri.class);
        populateCoversDataMethod = method(editViewModelClass, "populateCoversData", void.class, false, boolean.class);
        setCoverSelectedMethod = method(editViewModelClass, "setCoverSelected", void.class, false, int.class);

        Class<?> coverInitStateClass = loader.loadClass(host1635 ? "c35$d" : host1631 ? "e35$d" : host1629 ? "i25$d" : "n7.a$d");
        Class<?> editSessionInterface = loader.loadClass(host1635 ? "suc" : host1631 ? "gvc" : host1629 ? "xtc" : "J9.a");
        playlistImageUrlField = field(editViewModelClass, "playlistImageUrl", String.class, false);
        initStateField = field(editViewModelClass, "initState", coverInitStateClass, false);
        pidField = field(editViewModelClass, "pid", long.class, false);
        playlistEditSessionField = field(editViewModelClass, "playlistEditSession", editSessionInterface, false);
        customArtworkState = field(coverInitStateClass, "CUSTOM_ARTWORK", coverInitStateClass, true).get(null);

        Class<?> newPlaylistViewModelClass = loader.loadClass("com.apple.android.music.collection.mediaapi.viewmodel.NewPlaylistViewModel");
        newUpdateWithCroppedImageMethod = method(newPlaylistViewModelClass, "updatePlaylistWithCroppedImage", void.class, false, Uri.class);
        newPidField = field(newPlaylistViewModelClass, "persistentId", long.class, false);
        newPlaylistImageUrlField = field(newPlaylistViewModelClass, "playlistImageUrl", String.class, false);

        Class<?> propertyEnumClass = loader.loadClass(host1635 ? "mai$a" : host1631 ? "ebi$a" : host1629 ? "r8i$a" : "J6.f$a");
        propArtworkUrl = field(propertyEnumClass, "PLAYLIST_ARTWORK_URL", propertyEnumClass, true).get(null);
        propCoverRecipe = field(propertyEnumClass, "PLAYLIST_COVER_ARTWORK_RECIPE", propertyEnumClass, true).get(null);

        Class<?> svMediaErrorClass = loader.loadClass("com.apple.android.medialibrary.results.SVMediaError");
        Class<?> errorCodeClass = loader.loadClass("com.apple.android.medialibrary.results.SVMediaError$a");
        svMediaErrorCodeMethod = method(svMediaErrorClass, "code", errorCodeClass, false);

        Class<?> sessionImplA = loader.loadClass(host1635 ? "wuc" : host1631 ? "kvc" : host1629 ? "auc" : "I9.d");
        Class<?> sessionImplQ = loader.loadClass(host1635 ? "abi" : host1631 ? "sbi" : host1629 ? "e9i" : "J6.q");
        Class<?> j6Interface = loader.loadClass(host1635 ? "mai" : host1631 ? "ebi" : host1629 ? "r8i" : "J6.f");
        sessionGetPropertyMethod = method(editSessionInterface, "getPlaylistProperty", String.class, false, propertyEnumClass);
        sessionJ9PidMethod = method(editSessionInterface, "playlistPersistentID", long.class, false);
        sessionJ6PidMethod = method(j6Interface, "playlistPersistentID", long.class, false);
        sessionImplASetPropertyMethod = method(sessionImplA, "setPlaylistProperty", svMediaErrorClass, false, propertyEnumClass, String.class);
        sessionImplQSetPropertyMethod = method(sessionImplQ, "setPlaylistProperty", svMediaErrorClass, false, propertyEnumClass, String.class);

        Class<?> recipeClass = loader.loadClass("com.apple.android.music.model.CoverArtworkRecipe");
        baseContentGetImageUrlMethod = method(baseContentItemClass, "getImageUrl", String.class, false);
        baseContentSetImageUrlMethod = method(baseContentItemClass, "setImageUrl", void.class, false, String.class);
        baseContentGetPidMethod = method(baseContentItemClass, "getPersistentId", long.class, false);
        playlistItemGetImageUrlsMethod = method(playlistCollectionItemClass, "getImageUrls", String[].class, false);
        playlistItemSetRecipeMethod = method(playlistCollectionItemClass, "setCoverArtworkRecipe", void.class, false, recipeClass);
        mediaEntityGetImageUrlMethod = method(mediaEntityClass, "getImageUrl", String.class, false);
        mediaEntityGetPidMethod = method(mediaEntityClass, "getPersistentId", Long.class, false);
        mediaApiPlaylistToCollectionItemMethod = method(mediaApiPlaylistClass, "toCollectionItemView", collectionItemViewClass, false, Bundle.class, boolean.class);

        Class<?> mlArtworkObserverClass = loader.loadClass("com.apple.android.music.common.MLArtworkObserver");
        mlArtworkObserverOnChangedMethod = method(mlArtworkObserverClass, "onChanged", void.class, false, String[].class);
        mlArtworkObserverItemField = field(mlArtworkObserverClass, "item", collectionItemViewClass, false);

        Class<?> commonNClass = loader.loadClass(host1635 ? "o9c" : host1631 ? "gac" : host1629 ? "f9c" : "com.apple.android.music.common.N");
        commonNResolveEntityKeyMethod = method(commonNClass, host1629 ? "h" : "s", String.class, true, mediaEntityClass);

        delegatingCollectionItemClass = loader.loadClass("com.apple.android.music.model.extensions.DelegatingCollectionItemView");
        Class<?> variantTypeClass = loader.loadClass("com.apple.android.music.model.ArtworkVariantType");
        delegatingItemField = field(delegatingCollectionItemClass, "item", collectionItemViewClass, false);
        delegatingGetPidMethod = method(delegatingCollectionItemClass, "getPersistentId", long.class, false);
        delegatingSetImageUrlMethod = method(delegatingCollectionItemClass, "setImageUrl", void.class, false, String.class);
        delegatingSetImageUrlVariantMethod = method(delegatingCollectionItemClass, "setImageUrl", void.class, false, String.class, variantTypeClass);
        delegatingSetImageUrlsMethod = method(delegatingCollectionItemClass, "setImageUrls", void.class, false, String[].class);

        Class<?> pageControllerClass = loader.loadClass("com.apple.android.music.collection.mediaapi.controller.PlaylistPageController");
        Class<?> mutableLiveDataClass = loader.loadClass("androidx.lifecycle.MutableLiveData");
        Class<?> epoxyHeaderModelClass = loader.loadClass(host1635 ? "hd5" : host1631 ? "kd5" : host1629 ? "lc5" : "com.airbnb.epoxy.l");
        playlistHeaderLiveImageUrlsField = field(pageControllerClass, "headerLiveImageUrls", mutableLiveDataClass, false);
        playlistAddHeaderModelMethod = method(pageControllerClass, "addHeaderModel", epoxyHeaderModelClass, false, mediaApiPlaylistClass);
        playlistCreateArtworkRecipeCoverMethod = method(pageControllerClass, "createArtworkRecipeCover", void.class, false, mediaApiPlaylistClass, recipeClass);
        liveDataPostValueMethod = method(mutableLiveDataClass, "postValue", void.class, false, Object.class);

        Class<?> imageCacheClass = loader.loadClass((host1635 || host1631) ? "ml9" : host1629 ? "yj9" : "i7.j");
        imageCacheInstance = field(imageCacheClass, "INSTANCE", imageCacheClass, true).get(null);
        imageCacheClearPid1Method = method(imageCacheClass, host1629 ? "r" : "s", void.class, false, long.class);
        imageCacheClearPid2Method = method(imageCacheClass, host1629 ? "t" : "u", void.class, false, long.class);

    }
}
