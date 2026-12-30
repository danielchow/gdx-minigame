package com.github.xpenatan.gdx.teavm.backends.minigame;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.ApplicationListener;
import com.badlogic.gdx.ApplicationLogger;
import com.badlogic.gdx.Audio;
import com.badlogic.gdx.Files;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.LifecycleListener;
import com.badlogic.gdx.Net;
import com.badlogic.gdx.Preferences;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.Clipboard;
import com.badlogic.gdx.utils.ObjectMap;
import com.github.xpenatan.gdx.teavm.backends.minigame.bindings.WX;
import com.github.xpenatan.gdx.teavm.backends.minigame.bindings.LifecycleCallback;
import com.github.xpenatan.gdx.teavm.backends.minigame.bindings.OnHideCallback;
import com.github.xpenatan.gdx.teavm.backends.minigame.bindings.WindowStateCallback;
import com.github.xpenatan.gdx.teavm.backends.minigame.dom.MiniGameNavigator;
import com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetInstance;
import com.github.xpenatan.jmultiplatform.core.JMultiplatform;
import com.github.xpenatan.jmultiplatform.core.JPlatformMap;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSExceptions;
import org.teavm.jso.JSObject;

import java.util.ArrayList;

/**
 * Main application class for WeChat Mini Game.
 * Forked from backend-web's WebApplication with DOM dependencies removed:
 * - No WebWindow — canvas from config
 * - No document.visibilitychange — uses wx.onShow/onHide
 * - No window.addEventListener("resize") — uses wx.onWindowResize
 * - No DOM script injection — uses require()
 * - No Howler.js — uses wx.createInnerAudioContext()
 * - No localStorage — uses wx.setStorageSync/getStorageSync
 */
public class MiniGameApplication implements Application {

    private static final String WEB_SCRIPT_PATH = "WEB_SCRIPT_PATH";
    private static final String WEB_ASSET_PATH = "WEB_ASSET_PATH";

    public static MiniGameApplication get() {
        return (MiniGameApplication) Gdx.app;
    }

    private MiniGameGraphics graphics;
    private MiniGameInput input;
    private MiniGameFiles files;
    private MiniGameNet net;
    private MiniGameAudio audio;
    private MiniGameApplicationConfiguration config;
    private ApplicationListener appListener;
    private ApplicationListener curListener;
    private final Array<LifecycleListener> lifecycleListeners = new Array<>(4);

    private AppState initState = AppState.INIT;

    private int lastWidth = -1;
    private int lastHeight = 1;

    private ApplicationLogger logger;
    private int logLevel = LOG_INFO;

    private ObjectMap<String, Preferences> prefs = new ObjectMap<>();
    private MiniGameClipboard clipboard;

    private final Array<Runnable> runnables = new Array<>();
    private final Array<Runnable> runnablesHelper = new Array<>();

    private boolean stepError;
    private boolean hidden;
    private boolean renderRequested = true;
    private boolean frameRunning;
    private int pendingFrame = -1;
    private int frameGeneration;

    public MiniGameApplication(ApplicationListener appListener, MiniGameApplicationConfiguration config) {
        this.config = config;
        this.appListener = appListener;
        curListener = appListener;
        init();
    }

    protected void init() {
        updateErrorStack();

        // Set system properties
        String platform = MiniGameNavigator.getPlatform();
        System.setProperty("java.runtime.name", "");
        System.setProperty("userAgent", "WeChat Mini Game");
        // libGDX's SharedLibraryLoader conventions: Android reports Linux, iOS reports OS X.
        switch (platform) {
            case "windows": System.setProperty("os.name", "Windows"); break;
            case "mac": case "ios": case "devtools": System.setProperty("os.name", "OS X"); break;
            case "android": case "ohos": System.setProperty("os.name", "Linux"); break;
            default: System.setProperty("os.name", "Unknown");
        }

        JMultiplatform instance = JMultiplatform.getInstance();
        JPlatformMap map = instance.getMap();
        map.put(WEB_SCRIPT_PATH, "subpackages/engine/");
        map.put(WEB_ASSET_PATH, "assets/");

        // Set canvas from globalThis.canvas if not already configured
        if (config.canvas == null) {
            config.canvas = getGlobalCanvas();
        }

        graphics = createGraphics(config);
        graphics.setFrameRequester(this::requestRendering);
        input = new MiniGameInput(this, graphics);
        net = new MiniGameNet();
        logger = new WebApplicationLogger();
        clipboard = new MiniGameClipboard();

        initNativeLibraries();

        // Set non-file Gdx singletons immediately so listeners/constructors can query graphics/app.
        Gdx.app = this;
        Gdx.graphics = graphics;
        Gdx.gl = graphics.getGL20();
        Gdx.gl20 = graphics.getGL20();
        Gdx.gl30 = graphics.getGL30();
        Gdx.input = input;
        AssetInstance.setInstance(new MiniGameAssetDownloader());
        AssetInstance.setInstance(new MiniGameAssetLoader());
        Gdx.net = net;
        this.audio = new MiniGameAudio();
        Gdx.audio = audio;

        // Lifecycle: wx.onHide → pause, wx.onShow → resume. PC WeChat does not fire onHide when
        // its window is minimized, only wx.onWindowStateChange; restoring may fire both events.
        WX.onHide((OnHideCallback) this::hide);
        WX.onShow((LifecycleCallback) result -> show());
        WX.onWindowStateChange((WindowStateCallback) state -> {
            if ("minimize".equals(state)) hide();
            else show();
        });

        // Phone calls, alarms and Siri pause all WeChat audio until the interruption ends
        WX.onAudioInterruptionBegin((OnHideCallback) () -> audio.onInterruptionBegin());
        WX.onAudioInterruptionEnd((OnHideCallback) () -> audio.onInterruptionEnd());

        // When game-inline.js runs main() in parallel with the assets subpackage, defer
        // InternalStorage and the first app step until assets mount and splash handoff completes.
        if (hasAssetsReadyGate()) {
            awaitAssetsReadyGate(this::completeAssetInit);
        } else {
            completeAssetInit();
        }
    }

    private void completeAssetInit() {
        try {
            files = new MiniGameFiles(config, this);
            Gdx.files = files;
            if (config.deferFirstFrameToRaf) {
                requestRendering();
            } else {
                scheduleInitialMicrotask();
            }
        } catch (Throwable t) {
            stepError = true;
            try {
                onError(t);
            } catch (Throwable ignored) {
                // Keep fatal recovery reachable even if error formatting fails on a host JS error.
            } finally {
                onFatalError(t);
            }
        }
    }

    @JSBody(script = "var p = globalThis.__miniGameAssetsReady; return !!(p && typeof p.then === 'function');")
    private static native boolean hasAssetsReadyGate();

    @JSBody(params = "cb", script = "var p = globalThis.__miniGameAssetsReady; delete globalThis.__miniGameAssetsReady; p.then(cb);")
    private static native void awaitAssetsReadyGate(MicrotaskCallback cb);

    private void scheduleInitialMicrotask() {
        if (files == null || hidden || stepError || frameRunning) return;
        renderRequested = true;
        final int generation = ++frameGeneration;
        enqueueMicrotask(() -> {
            if (generation != frameGeneration || hidden || stepError || frameRunning) return;
            renderRequested = false;
            frameRunning = true;
            try {
                step(curListener);
            } finally {
                frameRunning = false;
                scheduleFrame();
            }
        });
    }

    @JSBody(params = "cb", script = "Promise.resolve().then(cb);")
    private static native void enqueueMicrotask(MicrotaskCallback cb);

    @org.teavm.jso.JSFunctor
    private interface MicrotaskCallback extends JSObject {
        void run();
    }

    /** Coalesces requests from input, postRunnable and JS timers into the next RAF. */
    private void requestRendering() {
        renderRequested = true;
        scheduleFrame();
    }

    private void scheduleFrame() {
        if (files == null || hidden || stepError || frameRunning || pendingFrame != -1) return;
        if (!renderRequested && !graphics.isContinuousRendering()) return;
        final int generation = ++frameGeneration;
        pendingFrame = WX.requestAnimationFrame(timestamp -> {
            // Cancellation can race an already-delivered callback on some hosts.
            if (generation != frameGeneration) return;
            pendingFrame = -1;
            if (hidden || stepError) return;
            if (!renderRequested && !graphics.isContinuousRendering()) return;
            // Consume BEFORE rendering: a request from create/render/a runnable is for the
            // following frame. TeaVM may suspend step while an asset task completes.
            renderRequested = false;
            frameRunning = true;
            try {
                step(curListener);
            } finally {
                frameRunning = false;
                scheduleFrame();
            }
        });
    }

    /** Pauses once per hidden period, whether WeChat reports it as onHide, a minimize, or both. */
    private void hide() {
        if (hidden) return;
        hidden = true;
        if (graphics != null) graphics.onAppHide();
        ++frameGeneration;
        if (pendingFrame != -1) WX.cancelAnimationFrame(pendingFrame);
        pendingFrame = -1;
        if (initState == AppState.APP_LOOP) {
            synchronized (lifecycleListeners) {
                for (LifecycleListener listener : lifecycleListeners) {
                    listener.pause();
                }
            }
            if (curListener != null) curListener.pause();
        }
        // After the listeners, so music the game pauses itself is not resumed on show
        audio.onHide();
    }

    private void show() {
        // Before the listeners, so music they start plays immediately. Also on a show without a
        // hide: it ends an audio interruption whose end event was missed.
        audio.onShow();
        if (!hidden) {
            requestRendering();
            return;
        }
        hidden = false;
        if (graphics != null) graphics.onAppShow();
        if (initState == AppState.APP_LOOP) {
            synchronized (lifecycleListeners) {
                for (LifecycleListener listener : lifecycleListeners) {
                    listener.resume();
                }
            }
            if (curListener != null) curListener.resume();
        }
        requestRendering();
    }

    private void step(ApplicationListener appListener) {
        int width = Gdx.graphics.getWidth();
        int height = Gdx.graphics.getHeight();

        boolean resizeBypass = false;

        try {
            graphics.begin();

            if (initState == AppState.INIT) {
                initState = AppState.APP_LOOP;
                input.setInputProcessor(null);
                input.reset();
                // Keep work posted after construction but before this first RAF: it must
                // execute after create, just like work posted by create itself.
                graphics.frameId = 0;
                appListener.create();
                resizeBypass = true;
            }

            if (width != lastWidth || height != lastHeight || graphics.insetsChanged || resizeBypass) {
                lastWidth = width;
                lastHeight = height;
                graphics.resize(appListener, width, height);
            }

            runnablesHelper.addAll(runnables);
            runnables.clear();
            for (int i = 0; i < runnablesHelper.size; i++) {
                runnablesHelper.get(i).run();
            }
            runnablesHelper.clear();
            graphics.frameId++;
            graphics.render(appListener);
            input.reset();

        } catch (Throwable t) {
            // The loop stops after this frame: running further frames would repeat the error
            stepError = true;
            try {
                onError(t);
            } finally {
                onFatalError(t);
            }
        } finally {
            graphics.end();
        }
    }

    protected void onError(Throwable error) {
        printErrorStack(error);
    }

    /**
     * Called once after {@link #onError(Throwable)} when a frame throws; the game loop has
     * stopped. By default it asks the player to restart, so the game does not freeze silently.
     */
    protected void onFatalError(Throwable error) {
        WX.showRestartModal("提示", "游戏出现错误，请重新启动", "重启");
    }

    public static void printErrorStack(Object obj) {
        Throwable error = (Throwable) obj;
        ArrayList<JSObject> errors = new ArrayList<>();
        ArrayList<String> throwables = new ArrayList<>();
        Throwable root = error;
        while (root != null) {
            JSObject jsException = JSExceptions.getJSException(root);
            errors.add(0, jsException);
            String msg = root.getMessage();
            if (msg == null) msg = "";
            String simpleName = root.getClass().getSimpleName();
            if (simpleName == null) simpleName = "Error";
            throwables.add(0, simpleName + " " + msg);
            root = root.getCause();
        }
        JSObject[] errorsJS = new JSObject[errors.size()];
        String[] exceptions = new String[errors.size()];
        errors.toArray(errorsJS);
        throwables.toArray(exceptions);
        groupCollapsed("%cFatal Error" + ": " + exceptions[0], "color: #FF0000");

        for (int i = 0; i < errorsJS.length; i++) {
            int count = i + 1;
            JSObject errorJS = errorsJS[i];
            if (i > 0) {
                consoleError("%cException " + count + ": " + exceptions[i], "color: #FF0000");
            }
            consoleError(errorJS);
        }
        groupEnd();
    }

    @JSBody(params = "error", script = "console.error(error);")
    private static native void consoleError(JSObject error);

    @JSBody(script = "if(typeof Error.stackTraceLimit !== 'undefined') { Error.stackTraceLimit = Infinity; }")
    private static native void updateErrorStack();

    @JSBody(params = {"msg", "param"}, script = "console.error(msg, param);")
    private static native void consoleError(String msg, String param);

    @JSBody(params = {"text", "param"}, script = "console.groupCollapsed(text, param);")
    private static native void groupCollapsed(String text, String param);

    @JSBody(script = "console.groupEnd();")
    private static native void groupEnd();

    @JSBody(params = "text", script = "console.log(text);")
    public static native void print(String text);

    @JSBody(script = "return globalThis.canvas;")
    private static native JSObject getGlobalCanvas();

    // === Native library loading ===

    private void initNativeLibraries() {
        initGdxLibrary();
    }

    protected void initGdxLibrary() {
        // On WeChat, libraries are loaded by game.js via require()
        // before the Java code starts. Nothing to do here.
    }

    protected MiniGameGraphics createGraphics(MiniGameApplicationConfiguration config) {
        return new MiniGameGraphics(config);
    }

    // === Application interface ===

    public MiniGameApplicationConfiguration getConfig() {
        return config;
    }

    @Override
    public ApplicationListener getApplicationListener() {
        return curListener;
    }

    @Override
    public Graphics getGraphics() {
        return graphics;
    }

    @Override
    public Audio getAudio() {
        return audio;
    }

    @Override
    public Input getInput() {
        return input;
    }

    @Override
    public Files getFiles() {
        return files;
    }

    @Override
    public Net getNet() {
        return net;
    }

    @Override
    public void log(String tag, String message) {
        if (logLevel >= LOG_INFO) getApplicationLogger().log(tag, message);
    }

    @Override
    public void log(String tag, String message, Throwable exception) {
        if (logLevel >= LOG_INFO) getApplicationLogger().log(tag, message, exception);
    }

    @Override
    public void error(String tag, String message) {
        if (logLevel >= LOG_ERROR) getApplicationLogger().error(tag, message);
    }

    @Override
    public void error(String tag, String message, Throwable exception) {
        if (logLevel >= LOG_ERROR) getApplicationLogger().error(tag, message, exception);
    }

    @Override
    public void debug(String tag, String message) {
        if (logLevel >= LOG_DEBUG) getApplicationLogger().debug(tag, message);
    }

    @Override
    public void debug(String tag, String message, Throwable exception) {
        if (logLevel >= LOG_DEBUG) getApplicationLogger().debug(tag, message, exception);
    }

    @Override
    public void setLogLevel(int logLevel) {
        this.logLevel = logLevel;
    }

    @Override
    public int getLogLevel() {
        return logLevel;
    }

    @Override
    public void setApplicationLogger(ApplicationLogger applicationLogger) {
        this.logger = applicationLogger;
    }

    @Override
    public ApplicationLogger getApplicationLogger() {
        return logger;
    }

    @Override
    public ApplicationType getType() {
        return ApplicationType.WebGL;
    }

    @Override
    public int getVersion() {
        return 0;
    }

    @Override
    public long getJavaHeap() {
        return 0;
    }

    @Override
    public long getNativeHeap() {
        return 0;
    }

    @Override
    public Preferences getPreferences(String name) {
        Preferences pref = prefs.get(name);
        if (pref == null) {
            pref = new MiniGamePreferences(config.storagePrefix + ":" + name, config.shouldEncodePreference);
            prefs.put(name, pref);
        }
        return pref;
    }

    @Override
    public Clipboard getClipboard() {
        return clipboard;
    }

    @Override
    public void postRunnable(Runnable runnable) {
        runnables.add(runnable);
        graphics.requestRendering();
    }

    /** Closes the mini game through wx.exitMiniProgram, where the base library has it. */
    @Override
    public void exit() {
        WX.exitMiniProgram();
    }

    @Override
    public void addLifecycleListener(LifecycleListener listener) {
        synchronized (lifecycleListeners) {
            lifecycleListeners.add(listener);
        }
    }

    @Override
    public void removeLifecycleListener(LifecycleListener listener) {
        synchronized (lifecycleListeners) {
            lifecycleListeners.removeValue(listener, true);
        }
    }

    public enum AppState {
        INIT,
        APP_LOOP
    }
}
