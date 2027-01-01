package com.tcrrry.playlisttools;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import dev.amenhancer.plugin.api.PluginCall;
import dev.amenhancer.plugin.api.PluginContext;
import dev.amenhancer.plugin.api.PluginHook;
import dev.amenhancer.plugin.api.PluginHooks;
import dev.amenhancer.plugin.api.PluginRegistration;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class PlaylistActionSheetMenu {
    private static final String EXPORT_ROW_ID = "tcrrry_export_playlist_menu_row";
    private static final String EXPORT_ROW_LABEL = "导出播放列表";
    private static final String PLAY_NEXT_ROW_ID = "tcrrry_play_next_menu_row";
    private static final String PLAY_NEXT_ROW_LABEL = "插播";
    private static final String PLAY_LAST_ROW_ID = "tcrrry_play_last_menu_row";
    private static final String PLAY_LAST_ROW_LABEL = "添加到队尾";
    private static final String LISTEN_QUEUE_ROW_ID = "tcrrry_listen_queue_menu_row";
    private static final String LISTEN_QUEUE_ROW_LABEL = "发到一起听待播";

    private final PluginContext runtime;
    private final HostContract host;
    private final LibraryPlaylistReader reader;
    private final ExecutorService executor;
    private final BooleanSupplier enabledSupplier;
    private final Supplier<PlaylistModels.ExportFormat> formatSupplier;
    private final Function<String, PlaylistExporter.ExportOptions> optionsProvider;
    private final BiConsumer<String, String> uriRecorder;
    private volatile BooleanSupplier listenQueueEnabledSupplier;
    private volatile Consumer<Object> listenQueueHandler;
    private volatile BooleanSupplier playNextEnabledSupplier;
    private volatile Consumer<Object> playNextHandler;
    private volatile BooleanSupplier playLastEnabledSupplier;
    private volatile Consumer<Object> playLastHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<PluginRegistration> registrations = new ArrayList<>();
    private final ThreadLocal<Boolean> readingNativeCount = new ThreadLocal<>();

    public PlaylistActionSheetMenu(
            PluginContext runtime,
            HostContract host,
            LibraryPlaylistReader reader,
            ExecutorService executor,
            BooleanSupplier enabledSupplier,
            Supplier<PlaylistModels.ExportFormat> formatSupplier) {
        this(runtime, host, reader, executor, enabledSupplier, formatSupplier, null, null);
    }

    public PlaylistActionSheetMenu(
            PluginContext runtime,
            HostContract host,
            LibraryPlaylistReader reader,
            ExecutorService executor,
            BooleanSupplier enabledSupplier,
            Supplier<PlaylistModels.ExportFormat> formatSupplier,
            Function<String, PlaylistExporter.ExportOptions> optionsProvider,
            BiConsumer<String, String> uriRecorder) {
        this.runtime = runtime;
        this.host = host;
        this.reader = reader;
        this.executor = executor;
        this.enabledSupplier = enabledSupplier;
        this.formatSupplier = formatSupplier;
        this.optionsProvider = optionsProvider;
        this.uriRecorder = uriRecorder;
    }

    public void setListenQueueAction(BooleanSupplier enabledSupplier, Consumer<Object> handler) {
        this.listenQueueEnabledSupplier = enabledSupplier;
        this.listenQueueHandler = handler;
    }

    public void setPlayNextAction(BooleanSupplier enabledSupplier, Consumer<Object> handler) {
        this.playNextEnabledSupplier = enabledSupplier;
        this.playNextHandler = handler;
    }

    public void setPlayLastAction(BooleanSupplier enabledSupplier, Consumer<Object> handler) {
        this.playLastEnabledSupplier = enabledSupplier;
        this.playLastHandler = handler;
    }

    private static final class ExtraRowSpec {
        final String id;
        final String label;
        final int iconResId;
        final String fallbackDrawableName;
        ExtraRowSpec(String id, String label, int iconResId, String fallbackDrawableName) {
            this.id = id;
            this.label = label;
            this.iconResId = iconResId;
            this.fallbackDrawableName = fallbackDrawableName;
        }
    }

    static boolean hasNativeCommand(List<?> commands, String... names) {
        if (commands == null || commands.isEmpty() || names == null) {
            return false;
        }
        for (Object cmd : commands) {
            if (cmd instanceof Enum<?>) {
                String enumName = ((Enum<?>) cmd).name();
                for (String targetName : names) {
                    if (targetName.equals(enumName)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private List<?> readNativeCommands(Object adapter) {
        if (adapter == null || host.actionSheetCommandsField == null) {
            return null;
        }
        try {
            Object val = host.actionSheetCommandsField.get(adapter);
            return val instanceof List<?> ? (List<?>) val : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private List<ExtraRowSpec> extraRowsForTarget(Object adapter, Object target) {
        List<ExtraRowSpec> rows = new ArrayList<>(4);
        List<?> nativeCommands = readNativeCommands(adapter);
        if (canShowExportForTarget(target)) {
            rows.add(new ExtraRowSpec(EXPORT_ROW_ID, EXPORT_ROW_LABEL, host.actionSheetExportIconResId, "ic_actionsheet_download"));
        }
        if (canShowPlayNextForTarget(target) && !hasNativeCommand(nativeCommands, "PLAY_NEXT")) {
            rows.add(new ExtraRowSpec(PLAY_NEXT_ROW_ID, PLAY_NEXT_ROW_LABEL, host.actionSheetPlayNextIconResId, "ic_actionsheet_playnext"));
        }
        if (canShowPlayLastForTarget(target) && !hasNativeCommand(nativeCommands, "ADD_TO_QUEUE", "PLAY_LAST")) {
            rows.add(new ExtraRowSpec(PLAY_LAST_ROW_ID, PLAY_LAST_ROW_LABEL, host.actionSheetAddToQueueIconResId, "ic_actionsheet_add_to_queue"));
        }
        if (canShowListenQueueForTarget(target)) {
            rows.add(new ExtraRowSpec(LISTEN_QUEUE_ROW_ID, LISTEN_QUEUE_ROW_LABEL, host.actionSheetAddToQueueIconResId, "ic_actionsheet_add_to_queue"));
        }
        return rows;
    }

    private boolean isAnyActionEnabled() {
        return enabledSupplier.getAsBoolean()
                || (playNextEnabledSupplier != null && playNextEnabledSupplier.getAsBoolean())
                || (playLastEnabledSupplier != null && playLastEnabledSupplier.getAsBoolean())
                || (listenQueueEnabledSupplier != null && listenQueueEnabledSupplier.getAsBoolean());
    }

    public void install() {
        PluginHooks hooks = runtime.getHooks();

        // AM++ 1.7.6 StandaloneActionSheet.extract() asserts (count - actions.size) in 0..1.
        // Ensure the shared guard is active so extra rows are skipped during headless extraction.
        com.tcrrry.lyrics.engine.hook.StandaloneActionSheetGuard.install(runtime);

        registrations.add(hooks.hook(host.actionSheetGetItemCountMethod, false, new PluginHook() {
            @Override public void after(PluginCall call) {
                if (!isAnyActionEnabled()
                        || Boolean.TRUE.equals(readingNativeCount.get())
                        || com.tcrrry.lyrics.engine.hook.StandaloneActionSheetGuard.isActive()
                        || call.getThrowable() != null) {
                    return;
                }
                Object adapter = call.getReceiver();
                Object result = call.getResult();
                if (adapter == null || !(result instanceof Integer)) {
                    return;
                }
                try {
                    Object target = host.actionSheetTargetItemField.get(adapter);
                    int extra = extraRowsForTarget(adapter, target).size();
                    if (extra > 0) {
                        call.returnResult(((Integer) result) + extra);
                    }
                } catch (Exception error) {
                    runtime.log("ActionSheet getItemCount hook failed", error);
                }
            }
        }));

        registrations.add(hooks.hook(host.actionSheetGetItemAtIndexMethod, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                if (!isAnyActionEnabled() || com.tcrrry.lyrics.engine.hook.StandaloneActionSheetGuard.isActive()) {
                    return;
                }
                Object adapter = call.getReceiver();
                Object[] args = call.getArguments();
                if (adapter == null || args == null || args.length == 0 || !(args[0] instanceof Integer)) {
                    return;
                }
                int index = (Integer) args[0];
                try {
                    Object target = host.actionSheetTargetItemField.get(adapter);
                    List<ExtraRowSpec> extras = extraRowsForTarget(adapter, target);
                    if (extras.isEmpty()) {
                        return;
                    }
                    int nativeCount = readNativeItemCount(adapter);
                    int offset = index - nativeCount;
                    if (offset < 0 || offset >= extras.size()) {
                        return;
                    }
                    Context ctx = (Context) host.actionSheetTargetContextField.get(adapter);
                    if (ctx == null) {
                        ctx = runtime.getApplication();
                    }
                    ExtraRowSpec spec = extras.get(offset);
                    call.returnResult(createMenuItem(ctx, spec.label, spec.id, spec.iconResId, spec.fallbackDrawableName));
                } catch (Exception error) {
                    runtime.log("ActionSheet getItemAtIndex hook failed", error);
                }
            }
        }));

        registrations.add(hooks.hook(host.actionSheetItemClickMethod, false, new PluginHook() {
            @Override public void before(PluginCall call) {
                Object handler = call.getReceiver();
                Object[] args = call.getArguments();
                if (handler == null || args == null || args.length < 3) {
                    return;
                }
                Object clickedItem = args[2];
                if (clickedItem == null || !host.baseContentItemClass.isInstance(clickedItem)) {
                    return;
                }
                Object id;
                try {
                    id = host.baseContentGetIdMethod.invoke(clickedItem);
                } catch (Exception error) {
                    runtime.log("ActionSheet click item id check failed", error);
                    return;
                }
                boolean isExport = EXPORT_ROW_ID.equals(id);
                boolean isPlayNext = PLAY_NEXT_ROW_ID.equals(id);
                boolean isPlayLast = PLAY_LAST_ROW_ID.equals(id);
                boolean isListenQueue = LISTEN_QUEUE_ROW_ID.equals(id);
                if (!isExport && !isPlayNext && !isPlayLast && !isListenQueue) {
                    return;
                }

                // Always consume our injected item click before native dispatch.
                call.returnResult(null);

                if (isPlayNext || isPlayLast || isListenQueue) {
                    Object unwrappedTarget = null;
                    try {
                        Object rawTarget = host.actionSheetClickTargetItemField.get(handler);
                        unwrappedTarget = unwrapTarget(rawTarget);
                        Object fragment = host.actionSheetFragmentField.get(handler);
                        if (fragment != null) {
                            host.actionSheetDismissMethod.invoke(fragment);
                        }
                    } catch (Exception error) {
                        runtime.log("ActionSheet dismiss or target extraction failed", error);
                    }
                    if (isPlayNext) {
                        Consumer<Object> cb = playNextHandler;
                        if (unwrappedTarget != null && cb != null) {
                            cb.accept(unwrappedTarget);
                        } else {
                            showToast("当前无法插播", Toast.LENGTH_SHORT);
                        }
                        return;
                    }
                    if (isPlayLast) {
                        Consumer<Object> cb = playLastHandler;
                        if (unwrappedTarget != null && cb != null) {
                            cb.accept(unwrappedTarget);
                        } else {
                            showToast("当前无法添加到队尾", Toast.LENGTH_SHORT);
                        }
                        return;
                    }
                    Consumer<Object> queueCallback = listenQueueHandler;
                    if (unwrappedTarget != null && queueCallback != null) {
                        queueCallback.accept(unwrappedTarget);
                    } else {
                        showToast("当前未连接到可传歌的一起听房间", Toast.LENGTH_SHORT);
                    }
                    return;
                }

                if (!enabledSupplier.getAsBoolean()) {
                    try {
                        Object fragment = host.actionSheetFragmentField.get(handler);
                        if (fragment != null) {
                            host.actionSheetDismissMethod.invoke(fragment);
                        }
                    } catch (Exception ignored) {}
                    return;
                }

                PlaylistTargetSpec targetSpec = null;
                try {
                    Object rawTarget = host.actionSheetClickTargetItemField.get(handler);
                    targetSpec = extractTargetSpec(rawTarget);
                    Object fragment = host.actionSheetFragmentField.get(handler);
                    if (fragment != null) {
                        host.actionSheetDismissMethod.invoke(fragment);
                    }
                } catch (Exception error) {
                    runtime.log("ActionSheet dismiss or target extraction failed", error);
                }

                if (targetSpec == null) {
                    showToast("无法识别当前歌单信息", Toast.LENGTH_SHORT);
                    return;
                }
                exportPlaylistAsync(targetSpec);
            }
        }));
    }

    public void stop() {
        for (PluginRegistration reg : registrations) {
            try {
                reg.close();
            } catch (Exception ignored) {}
        }
        registrations.clear();
    }

    private int readNativeItemCount(Object adapter) throws Exception {
        readingNativeCount.set(Boolean.TRUE);
        try {
            Object count = host.actionSheetGetItemCountMethod.invoke(adapter);
            return count instanceof Integer ? (Integer) count : -1;
        } finally {
            readingNativeCount.remove();
        }
    }

    private Object createMenuItem(Context ctx, String label, String rowId, int iconResId, String fallbackDrawableName) throws Exception {
        Drawable icon = null;
        if (ctx != null) {
            int resolvedResId = iconResId;
            if (resolvedResId == 0 && fallbackDrawableName != null && !fallbackDrawableName.isEmpty()) {
                resolvedResId = ctx.getResources().getIdentifier(fallbackDrawableName, "drawable", ctx.getPackageName());
            }
            if (resolvedResId != 0) {
                try {
                    icon = ctx.getDrawable(resolvedResId);
                } catch (Exception ignored) {}
            }
        }
        Object item = host.commonHeaderItemCtor.newInstance(label, icon);
        host.commonHeaderSetEnabledMethod.invoke(item, true);
        host.baseContentSetIdMethod.invoke(item, rowId);
        return item;
    }

    private boolean canShowExportForTarget(Object target) {
        return enabledSupplier.getAsBoolean() && isExportablePlaylistTarget(target);
    }

    private boolean canShowListenQueueForTarget(Object target) {
        return listenQueueEnabledSupplier != null
                && listenQueueEnabledSupplier.getAsBoolean()
                && isShareableListenTarget(target);
    }

    private boolean canShowPlayNextForTarget(Object target) {
        return playNextEnabledSupplier != null
                && playNextEnabledSupplier.getAsBoolean()
                && isShareableListenTarget(target);
    }

    private boolean canShowPlayLastForTarget(Object target) {
        return playLastEnabledSupplier != null
                && playLastEnabledSupplier.getAsBoolean()
                && isShareableListenTarget(target);
    }

    private boolean isExportablePlaylistTarget(Object rawTarget) {
        Object unwrapped = unwrapTarget(rawTarget);
        if (unwrapped == null || !host.playlistCollectionItemClass.isInstance(unwrapped)) {
            return false;
        }
        return !callBool(unwrapped, "isFolder", false);
    }

    private boolean isShareableListenTarget(Object rawTarget) {
        Object unwrapped = unwrapTarget(rawTarget);
        if (unwrapped == null) {
            return false;
        }
        if (callBool(unwrapped, "isFolder", false)
                || callBool(unwrapped, "isLiveRadio", false)
                || callBool(unwrapped, "hasVideo", false)) {
            return false;
        }
        String simpleName = unwrapped.getClass().getSimpleName();
        if ("BaseShow".equals(simpleName) || "MusicVideo".equals(simpleName) || "Trailer".equals(simpleName)) {
            return false;
        }
        return host.playlistCollectionItemClass.isInstance(unwrapped)
                || host.albumCollectionItemClass.isInstance(unwrapped)
                || host.basePlaybackItemClass.isInstance(unwrapped);
    }

    private Object unwrapTarget(Object rawTarget) {
        Object current = rawTarget;
        for (int depth = 0; depth < 4 && current != null; depth++) {
            if (!host.delegatingCollectionItemClass.isInstance(current)) {
                break;
            }
            try {
                Object inner = host.delegatingItemField.get(current);
                if (inner == null || inner == current) {
                    break;
                }
                current = inner;
            } catch (Exception ignored) {
                break;
            }
        }
        return current;
    }

    private PlaylistTargetSpec extractTargetSpec(Object rawTarget) {
        Object target = unwrapTarget(rawTarget);
        if (target == null) {
            return null;
        }
        long persistentId = 0L;
        if (host.baseContentItemClass.isInstance(target)) {
            try {
                Object value = host.baseContentGetPidMethod.invoke(target);
                if (value instanceof Number) {
                    persistentId = ((Number) value).longValue();
                }
            } catch (Exception ignored) {}
        }
        if (persistentId <= 0L) {
            persistentId = callLong(target, "getPersistentId", 0L);
        }
        String cloudId = firstNonEmpty(
                callString(target, "getCloudId"),
                callString(target, "getLibraryPlaylistId"),
                callString(target, "getId"));
        String globalId = callString(target, "getGlobalId");
        String title = callString(target, "getTitle");
        if (persistentId <= 0L && isEmpty(cloudId) && isEmpty(globalId) && isEmpty(title)) {
            return null;
        }
        return new PlaylistTargetSpec(persistentId, cloudId, globalId, title);
    }

    private void exportPlaylistAsync(PlaylistTargetSpec spec) {
        PlaylistModels.ExportFormat selected = formatSupplier.get();
        PlaylistModels.ExportFormat format = selected != null ? selected : PlaylistModels.ExportFormat.CSV;
        String formatLabel = format == PlaylistModels.ExportFormat.CSV ? "CSV" : "TXT";
        showToast("正在导出歌单 (" + formatLabel + ")...", Toast.LENGTH_SHORT);
        executor.execute(() -> {
            try {
                PlaylistModels.PlaylistTracksBundle bundle = reader.readPlaylistForExport(
                        spec.persistentId, spec.cloudId, spec.globalId, spec.title);
                if (bundle == null) {
                    showToast("未能在本地资料库找到该歌单（仅支持已加入资料库的歌单）", Toast.LENGTH_LONG);
                    return;
                }
                String key = playlistExportKey(bundle.summary);
                PlaylistExporter.ExportOptions options = optionsProvider != null
                        ? optionsProvider.apply(key)
                        : PlaylistExporter.ExportOptions.DEFAULT;
                PlaylistModels.ExportFileResult result = PlaylistExporter.writeToDownloads(
                        runtime.getApplication(),
                        bundle.summary,
                        format,
                        bundle.tracks,
                        options);
                if (uriRecorder != null && result.fileUri != null) {
                    uriRecorder.accept(key, result.fileUri);
                }
                String suffix = result.overwritten ? "（已覆盖旧文件）" : "";
                showToast(
                        "已导出《" + result.playlistTitle + "》（" + result.trackCount + " 首）" + suffix + "\n"
                                + result.displayPath,
                        Toast.LENGTH_LONG);
            } catch (Exception error) {
                runtime.log("ActionSheet export failed", error);
                String msg = error.getMessage();
                showToast("导出失败：" + (msg != null && !msg.isEmpty() ? msg : error.getClass().getSimpleName()), Toast.LENGTH_LONG);
            }
        });
    }

    private void showToast(String message, int duration) {
        Context app = runtime.getApplication();
        if (app == null) {
            return;
        }
        mainHandler.post(() -> Toast.makeText(app, message, duration).show());
    }

    private static String playlistExportKey(PlaylistModels.PlaylistSummary summary) {
        if (summary != null && summary.persistentId != 0L) {
            return "pid_" + summary.persistentId;
        }
        String title = summary != null && summary.title != null ? summary.title : "";
        return "title_" + title;
    }

    private static String firstNonEmpty(String... values) {
        if (values == null) {
            return "";
        }
        for (String v : values) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static String callString(Object target, String methodName) {
        Object res = callNoArg(target, methodName);
        return res instanceof String ? (String) res : "";
    }

    private static long callLong(Object target, String methodName, long fallback) {
        Object res = callNoArg(target, methodName);
        return res instanceof Number ? ((Number) res).longValue() : fallback;
    }

    private static boolean callBool(Object target, String methodName, boolean fallback) {
        Object res = callNoArg(target, methodName);
        return res instanceof Boolean ? (Boolean) res : fallback;
    }

    private static Object callNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        try {
            Method method = target.getClass().getMethod(methodName);
            return method.invoke(target);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static final class PlaylistTargetSpec {
        final long persistentId;
        final String cloudId;
        final String globalId;
        final String title;

        PlaylistTargetSpec(long persistentId, String cloudId, String globalId, String title) {
            this.persistentId = persistentId;
            this.cloudId = cloudId;
            this.globalId = globalId;
            this.title = title;
        }
    }
}
