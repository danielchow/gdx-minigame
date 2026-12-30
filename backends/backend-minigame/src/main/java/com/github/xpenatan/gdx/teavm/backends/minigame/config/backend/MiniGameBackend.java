package com.github.xpenatan.gdx.teavm.backends.minigame.config.backend;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.JsonWriter;
import com.github.xpenatan.gdx.teavm.backends.minigame.config.MiniGameBuildConfiguration;
import com.github.xpenatan.gdx.teavm.backends.shared.config.AssetFilter;
import com.github.xpenatan.gdx.teavm.backends.shared.config.AssetsCopy;
import com.github.xpenatan.gdx.teavm.backends.shared.config.compiler.TeaBackend;
import com.github.xpenatan.gdx.teavm.backends.shared.config.compiler.TeaCompilerData;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.teavm.tooling.TeaVMTargetType;

/**
 * Build backend for WeChat Mini Game.
 * Generates game.js, game.json, project.config.json, adapter.js, and first-screen.js
 * with a subpackages/ directory layout for parallel loading.
 */
public class MiniGameBackend extends TeaBackend {

    /** WeChat DevTools keeps the developer's local settings here; cleaning must keep it. */
    static final String PRIVATE_CONFIG_FILE = "project.private.config.json";

    private static final Pattern WASM_DATA_URI =
        Pattern.compile("(\"data:application/octet-stream;base64,)([A-Za-z0-9+/=]+)(\")");

    private static final long MAX_MAIN_PACKAGE_BYTES = 4L * 1024 * 1024;
    private static final String SUBPACKAGE_FREETYPE_WASM = "'subpackages/engine/freetype.wasm'";

    public String appId = "";
    public String orientation = "portrait";
    /** Orientation in Windows and Mac WeChat; null uses {@link #orientation} there too. */
    public String desktopOrientation;
    /** game.json displayMode in Windows and Mac WeChat; null leaves it unset. */
    public String displayMode;
    public String description = "WeChat Mini Game";
    public String targetFileName = "app";
    public String mainClassArgs = "";
    public AssetFilter scriptFilter;
    private enum MainPackageCodeMode {
        SUBPACKAGES,
        APP_ONLY,
        APP_AND_ENGINE
    }

    private MainPackageCodeMode mainPackageCodeMode = MainPackageCodeMode.SUBPACKAGES;
    private Map<String, java.util.List<String>> deferredAssetPackages = Map.of();
    private List<String> parallelPreloadSubpackages = List.of();

    /**
     * Bundle engine scripts/WASM and the compiled game script into the main package instead of
     * separate {@code engine} and {@code game} subpackages. Eliminates subpackage mount/IPC waits
     * and makes {@code app.js} eligible for WeChat's main-package V8 code cache. Only enable when
     * the main package fits within WeChat's 4 MiB limit (enforced at build time).
     */
    public MiniGameBackend setBundleCodeInMainPackage(boolean enabled) {
        this.mainPackageCodeMode = enabled ? MainPackageCodeMode.APP_AND_ENGINE : MainPackageCodeMode.SUBPACKAGES;
        return this;
    }

    /**
     * Bundle only the compiled game script ({@code app.js}) into the main package while keeping
     * {@code engine/} WASM in {@code subpackages/engine/}. Preserves Android WeChat's V8
     * main-package bytecode cache for {@code app.js} while reducing uncached main-package transfer
     * by ~760 KiB and allowing {@code engine} to join {@code parallelPreloadSubpackages}.
     */
    public MiniGameBackend setBundleAppInMainPackage(boolean enabled) {
        this.mainPackageCodeMode = enabled ? MainPackageCodeMode.APP_ONLY : MainPackageCodeMode.SUBPACKAGES;
        return this;
    }

    private boolean isAppInMainPackage() {
        return mainPackageCodeMode != MainPackageCodeMode.SUBPACKAGES;
    }

    private boolean isEngineInMainPackage() {
        return mainPackageCodeMode == MainPackageCodeMode.APP_AND_ENGINE;
    }

    private String engineFolderPath() {
        return isEngineInMainPackage() ? "engine" : "subpackages/engine";
    }

    /** Optional asset-only groups. Selectors are logical files, directory prefixes ending in '/', or stem prefixes ending in '.'. */
    public MiniGameBackend setDeferredAssetPackages(Map<String, java.util.List<String>> groups) {
        AssetPackages.validate(groups);
        Map<String, java.util.List<String>> copy = new TreeMap<>();
        groups.forEach((name, paths) -> copy.put(name, java.util.List.copyOf(paths)));
        deferredAssetPackages = copy;
        return this;
    }

    /**
     * Ask WeChat to download these code subpackages alongside the main package when the network
     * is idle. Applies only to formal releases, not previews or development builds; callers must
     * still load the packages with wx.loadSubpackage. Code subpackages require base library 2.1.0
     * and WeChat 6.6.7 or later; the official parallel-download guide states no separate minimum.
     * Names are copied in order and validated when game.json is generated, so optional asset
     * packages may be configured before or after this call. An empty list omits the field.
     *
     * @see <a href="https://developers.weixin.qq.com/minigame/dev/guide/performance/perf-action-start-parallel-download.html">Mini Game parallel downloads</a>
     * @see <a href="https://developers.weixin.qq.com/minigame/dev/reference/configuration/app.html#subpackages">Code subpackage version requirements</a>
     */
    public MiniGameBackend setParallelPreloadSubpackages(List<String> names) {
        parallelPreloadSubpackages = List.copyOf(names);
        return this;
    }

    public MiniGameBackend setAppId(String appId) {
        this.appId = appId;
        return this;
    }

    public MiniGameBackend setOrientation(String orientation) {
        this.orientation = orientation;
        return this;
    }

    /** game.json desktopDeviceOrientation: e.g. a landscape window for a portrait phone game. */
    public MiniGameBackend setDesktopOrientation(String desktopOrientation) {
        this.desktopOrientation = desktopOrientation;
        return this;
    }

    /**
     * game.json displayMode: "desktop" opens a 1024x768 window that the player can stretch at a
     * fixed aspect ratio, and WeChat reports the new size through wx.onWindowResize.
     */
    public MiniGameBackend setDisplayMode(String displayMode) {
        this.displayMode = displayMode;
        return this;
    }

    public MiniGameBackend setDescription(String description) {
        this.description = description;
        return this;
    }

    public MiniGameBackend setTargetFileName(String targetFileName) {
        this.targetFileName = targetFileName;
        return this;
    }

    public MiniGameBackend setMainClassArgs(String mainClassArgs) {
        this.mainClassArgs = mainClassArgs;
        return this;
    }

    public MiniGameBackend setScriptFilter(AssetFilter scriptFilter) {
        this.scriptFilter = scriptFilter;
        return this;
    }

    @Override
    protected void setup(TeaCompilerData data) {
        targetType = TeaVMTargetType.JAVASCRIPT;
        tool.setTargetFileName(data.outputName + ".js");

        if(data.releasePath != null) {
            releasePath = new FileHandle(data.releasePath.getAbsolutePath().replace("\\", "/"));
        } else {
            releasePath = new FileHandle(new File(data.output, "minigame").getAbsolutePath().replace("\\", "/"));
        }
        // setup() runs before TeaVM compiles and before copyAssets(), so nothing of this
        // build exists yet. Without this, debug output (app.js.map, *.teavmdbg, src/),
        // removed assets and stale rename-map entries from earlier builds would ship.
        cleanReleaseDirectory(releasePath.file());
        tool.setTargetDirectory(releasePath.file());
        setupMinigame(data);
    }

    @Override
    protected void build(TeaCompilerData data) {
        super.build(data);
        FileHandle appJs = releasePath.child(targetFileName + ".js");
        if (appJs.exists()) {
            FileHandle targetAppJs;
            if (isAppInMainPackage()) {
                targetAppJs = appJs;
            } else {
                // Move TeaVM output (app.js) to game subpackage — can't do this in copyAssets()
                // because TeaVM hasn't produced the file yet at that point
                FileHandle gameFolder = releasePath.child("subpackages/game");
                gameFolder.mkdirs();
                targetAppJs = gameFolder.child(targetFileName + ".js");
                appJs.moveTo(targetAppJs);
                System.out.println("[MiniGameBackend] Moved " + targetFileName + ".js to subpackages/game/");
            }

            // Insert Module declaration after "use strict" so TeaVM's strict-mode code can access
            // the freetype Module object set by freetype.js via globalThis.Module
            String appContent = targetAppJs.readString();
            String moduleDecl = "var Module=globalThis.Module;\n";
            // Insert after the "use strict"; directive (first line)
            if (appContent.startsWith("\"use strict\";")) {
                appContent = "\"use strict\";\n" + moduleDecl + appContent.substring("\"use strict\";\n".length());
            } else {
                appContent = moduleDecl + appContent;
            }
            targetAppJs.writeString(appContent, false);
            System.out.println("[MiniGameBackend] Inserted Module declaration into " + targetFileName + ".js");
        }
        if (isAppInMainPackage()) {
            verifyMainPackageSize(releasePath.file());
        }
    }

    /** Fails the build if main-package files exceed WeChat's 4 MiB limit. */
    public static long verifyMainPackageSize(File releaseDir) {
        long bytes = mainPackageBytes(releaseDir);
        if (bytes > MAX_MAIN_PACKAGE_BYTES) {
            throw new IllegalStateException("Main package exceeds WeChat's 4 MiB limit: "
                + bytes + " bytes (limit " + MAX_MAIN_PACKAGE_BYTES + " bytes)");
        }
        System.out.println("[MiniGameBackend] Main package size: " + (bytes / 1024) + " KB / "
            + (MAX_MAIN_PACKAGE_BYTES / 1024) + " KB");
        return bytes;
    }

    static long mainPackageBytes(File releaseDir) {
        Path root = releaseDir.toPath();
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> {
                    String rel = root.relativize(p).toString().replace('\\', '/');
                    return !rel.startsWith("assets/")
                        && !rel.startsWith("subpackages/")
                        && !rel.startsWith("optional/")
                        && !rel.equals(PRIVATE_CONFIG_FILE);
                })
                .mapToLong(p -> p.toFile().length())
                .sum();
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't measure main package size in " + releaseDir, e);
        }
    }

    /**
     * Delete everything in the release directory except {@link #PRIVATE_CONFIG_FILE}.
     * Refuses a non-empty directory that holds no game.json or project.config.json, since
     * that is not a previous Mini Game build and its files may not be ours to delete.
     */
    static void cleanReleaseDirectory(File dir) {
        File[] children = dir.listFiles();
        if (children == null) return;
        boolean hasOtherFiles = Arrays.stream(children)
            .anyMatch(child -> !child.getName().startsWith(".") && !child.getName().equals(PRIVATE_CONFIG_FILE));
        boolean previousBuild = new File(dir, "game.json").exists() || new File(dir, "project.config.json").exists();
        if (hasOtherFiles && !previousBuild) {
            throw new IllegalStateException("Refusing to clean release directory " + dir.getAbsolutePath()
                + ": it is not empty and has no game.json or project.config.json from a previous Mini Game build");
        }
        for (File child : children) {
            if (child.getName().equals(PRIVATE_CONFIG_FILE)) continue;
            deleteRecursively(child.toPath());
        }
    }

    /** Deletes without following symbolic links, so a linked folder's contents survive. */
    private static void deleteRecursively(Path path) {
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't clean " + path + " from the release directory", e);
        }
    }

    private void setupMinigame(TeaCompilerData data) {
        if (appId == null || appId.isEmpty()) {
            System.out.println("[MiniGameBackend] WARNING: appId is empty. Set via setAppId() for production builds.");
        }
        generateGameJson();
        generateProjectConfigJson();
        generateGameJs(data);
        generateAdapter();
        generateFirstScreen();
        releasePath.child("asset-packages.js").writeString(TemplateUtil.resolve("asset-packages.js", Map.of()), false, "UTF-8");
    }

    /**
     * Generate game.json — WeChat Mini Game configuration.
     */
    private void generateGameJson() {
        releasePath.child("game.json").writeString(renderGameJson(), false);
    }

    /** Shared by the build and its configuration-output tests. */
    String renderGameJson() {
        Set<String> builtInSubpackages;
        String codeSubpackages;
        switch (mainPackageCodeMode) {
            case APP_AND_ENGINE:
                builtInSubpackages = Set.of("assets");
                codeSubpackages = "";
                break;
            case APP_ONLY:
                builtInSubpackages = Set.of("engine", "assets");
                codeSubpackages = "        { \"name\": \"engine\", \"root\": \"subpackages/engine/\" },\n";
                break;
            default:
                builtInSubpackages = Set.of("engine", "game", "assets");
                codeSubpackages = "        { \"name\": \"engine\", \"root\": \"subpackages/engine/\" },\n"
                    + "        { \"name\": \"game\", \"root\": \"subpackages/game/\" },\n";
                break;
        }
        JsonValue packages = new JsonValue(JsonValue.ValueType.array);
        for (String name : parallelPreloadSubpackages) {
            if (!builtInSubpackages.contains(name) && !deferredAssetPackages.containsKey(name)) {
                throw new IllegalArgumentException("Unknown parallel preload subpackage: " + name);
            }
            JsonValue entry = new JsonValue(JsonValue.ValueType.object);
            entry.addChild("name", new JsonValue(name));
            packages.addChild(entry);
        }
        String parallelPreload = parallelPreloadSubpackages.isEmpty() ? "" :
            TemplateUtil.resolve("parallel-preload-subpackages.json",
                Map.of("packages", packages.toJson(JsonWriter.OutputType.json))).stripTrailing();
        return TemplateUtil.resolve("game.json",
            Map.of("codeSubpackages", codeSubpackages,
                "assetPackages", AssetPackages.declarations(deferredAssetPackages),
                "parallelPreloadSubpackages", parallelPreload,
                "orientation", orientation,
                "desktopOrientation", desktopOrientation != null ? desktopOrientation : orientation,
                "displayMode", displayMode != null ? "\n    \"displayMode\": \"" + displayMode + "\"," : ""));
    }

    /**
     * Generate project.config.json — WeChat DevTools project config.
     */
    private void generateProjectConfigJson() {
        String json = TemplateUtil.resolve("project.config.json",
            Map.of(
                "description", description,
                "appId", appId
            ));
        FileHandle projectConfig = releasePath.child("project.config.json");
        projectConfig.writeString(json, false);
    }

    /**
     * Generate game.js — Main package entry point.
     * Uses parallel subpackage loading with WebGL splash screen.
     */
    private void generateGameJs(TeaCompilerData data) {
        String js;
        switch (mainPackageCodeMode) {
            case APP_AND_ENGINE:
                js = TemplateUtil.resolve("game-inline.js",
                    Map.of("mainClassArgs", mainClassArgs, "targetFileName", targetFileName));
                break;
            case APP_ONLY:
                js = TemplateUtil.resolve("game-app-inline.js",
                    Map.of("mainClassArgs", mainClassArgs, "targetFileName", targetFileName));
                break;
            default:
                js = TemplateUtil.resolve("game.js",
                    Map.of("mainClassArgs", mainClassArgs));
                break;
        }
        FileHandle gameJs = releasePath.child("game.js");
        gameJs.writeString(js, false);
    }

    /**
     * Generate adapter.js — Browser polyfills for WeChat environment.
     * Flat file at root level (was adapter/index.js).
     * Includes real-device polyfills for window, document, performance.
     */
    private void generateAdapter() {
        String js = TemplateUtil.resolve("adapter.js",
            Map.of("gdxWasmPath", engineFolderPath() + "/gdx.wasm"));
        FileHandle adapterJs = releasePath.child("adapter.js");
        adapterJs.writeString(js, false);
    }

    /**
     * Generate first-screen.js — WebGL splash screen for loading.
     * Shows a colored rectangle via scissor+clear to avoid black screen.
     */
    private void generateFirstScreen() {
        String js = TemplateUtil.resolve("first-screen.js");
        FileHandle firstScreenJs = releasePath.child("first-screen.js");
        firstScreenJs.writeString(js, false);
    }

    /**
     * Generate subpackage entry files — bridge entries for each subpackage.
     * WeChat requires <root>/game.js as the subpackage entry point.
     */
    private void generateSubpackageEntryFiles() {
        String assetsEntry = TemplateUtil.resolve("subpackage-assets.js");
        if (!isEngineInMainPackage()) {
            String engineEntry = TemplateUtil.resolve("subpackage-engine.js");
            releasePath.child("subpackages/engine").mkdirs();
            releasePath.child("subpackages/engine/game.js").writeString(engineEntry, false);
        }
        if (!isAppInMainPackage()) {
            String gameEntry = TemplateUtil.resolve("subpackage-game.js",
                Map.of("targetFileName", targetFileName));
            releasePath.child("subpackages/game").mkdirs();
            releasePath.child("subpackages/game/game.js").writeString(gameEntry, false);
        }
        releasePath.child("assets/game.js").writeString(assetsEntry, false);
    }

    /**
     * Extract embedded WASM binary from gdx.wasm.js and write it as gdx.wasm in the engine folder.
     */
    private void extractWasmFromJs() {
        FileHandle engineFolder = releasePath.child(engineFolderPath());
        byte[] wasmBytes = extractWasm(engineFolder.child("gdx.wasm.js"));
        engineFolder.child("gdx.wasm").writeBytes(wasmBytes, false);
        System.out.println("[MiniGameBackend] Extracted gdx.wasm (" + wasmBytes.length + " bytes) from gdx.wasm.js");
    }

    /** Decodes the WASM embedded in gdx.wasm.js; without it the package cannot start, so this fails the build. */
    static byte[] extractWasm(FileHandle wasmJs) {
        Matcher matcher = findWasmDataUri(wasmJs, readWasmJs(wasmJs));
        try {
            return Base64.getDecoder().decode(matcher.group(2));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid base64 WASM data URI in " + wasmJs.path(), e);
        }
    }

    private static String readWasmJs(FileHandle wasmJs) {
        if (!wasmJs.exists()) {
            throw new IllegalStateException("Engine script not found: " + wasmJs.path()
                + " (the backend JAR must provide gdx.wasm.js)");
        }
        return wasmJs.readString("UTF-8");
    }

    private static Matcher findWasmDataUri(FileHandle wasmJs, String content) {
        Matcher matcher = WASM_DATA_URI.matcher(content);
        if (!matcher.find()) {
            throw new IllegalStateException("No base64 WASM data URI found in " + wasmJs.path());
        }
        return matcher;
    }

    @Override
    protected void copyAssets(TeaCompilerData data) {
        super.copyAssets(data);

        // Filter out template resource files that leak into scripts/propertiesResources
        // via classpath scanning (TeaVMResourceProperties.getResources)
        scripts.removeIf(path -> path.contains("templates/minigame/"));

        // Filter out howler.js — WeChat uses wx.createInnerAudioContext() for audio,
        // not Howler.js. Saves ~35KB of I/O during engine subpackage loading.
        scripts.removeIf(path -> path.endsWith("howler.js"));

        // Filter out backup files from freetype-teavm resources
        scripts.removeIf(path -> path.endsWith(".asm.bak"));

        // Clean up template files that leaked into assets/ via propertiesResources
        FileHandle leakedTemplates = releasePath.child("assets/templates");
        if (leakedTemplates.exists()) {
            leakedTemplates.deleteDirectory();
            System.out.println("[MiniGameBackend] Cleaned up leaked template files from assets/");
        }

        // Remove template references from preload.txt (generated by super.copyAssets)
        FileHandle preloadTxt = releasePath.child("assets/preload.txt");
        if (preloadTxt.exists()) {
            String preload = preloadTxt.readString();
            String cleaned = preload.lines()
                .filter(line -> !line.contains("templates/minigame/"))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            preloadTxt.writeString(cleaned, false);
        }

        // Engine scripts/WASM: engine/ when bundled in main package, subpackages/engine/ otherwise.
        FileHandle engineFolder = releasePath.child(engineFolderPath());
        engineFolder.mkdirs();
        AssetsCopy.copyResources(classLoader, scripts, scriptFilter, engineFolder);
        if (isEngineInMainPackage()) {
            rewriteFreetypeWasmPath(engineFolder.child("freetype-loader.js"));
        }

        // Generate subpackage entry files required by WeChat
        generateSubpackageEntryFiles();

        // Extract WASM binary from embedded base64 in gdx.wasm.js
        extractWasmFromJs();

        // Replace the large base64 data URI with a 1-byte dummy to save ~129K
        replaceWasmDataUriWithDummy();

        // Note: app.js move happens in build() post-build step (TeaVM output doesn't exist yet here)

        // Rename files with blocked extensions for WeChat readFileSync compatibility
        renameBlockedExtensions();
        AssetPackages.split(releasePath, deferredAssetPackages);
    }

    /** Updates freetype-loader.js's WASM path when engine scripts live in the main package. */
    static void rewriteFreetypeWasmPath(FileHandle loader) {
        if (!loader.exists()) return;
        String content = loader.readString("UTF-8");
        int index = content.indexOf(SUBPACKAGE_FREETYPE_WASM);
        if (index < 0 || content.indexOf(SUBPACKAGE_FREETYPE_WASM, index + SUBPACKAGE_FREETYPE_WASM.length()) >= 0) {
            throw new IllegalStateException("Expected one " + SUBPACKAGE_FREETYPE_WASM + " in " + loader.path());
        }
        String updated = content.substring(0, index) + "'engine/freetype.wasm'"
            + content.substring(index + SUBPACKAGE_FREETYPE_WASM.length());
        loader.writeString(updated, false, "UTF-8");
    }

    /**
     * Replace the large base64 WASM data URI in gdx.wasm.js with a 1-byte dummy (AA==).
     * The standalone gdx.wasm has already been extracted by extractWasmFromJs(),
     * so the embedded copy is dead weight. The adapter's patched WebAssembly.instantiate
     * loads from the standalone file, ignoring the dummy bytes.
     *
     * Saves ~129KB in the build output.
     */
    private void replaceWasmDataUriWithDummy() {
        FileHandle wasmJs = releasePath.child(engineFolderPath() + "/gdx.wasm.js");
        int saved = replaceWasmDataUriWithDummy(wasmJs);
        System.out.println("[MiniGameBackend] Replaced WASM data URI with 1-byte dummy (saved ~" + (saved / 1024) + "KB)");
    }

    /** Returns the number of characters saved. */
    static int replaceWasmDataUriWithDummy(FileHandle wasmJs) {
        String content = readWasmJs(wasmJs);
        Matcher matcher = findWasmDataUri(wasmJs, content);
        String modified = content.substring(0, matcher.start(2)) + "AA==" + content.substring(matcher.end(2));
        wasmJs.writeString(modified, false, "UTF-8");
        return content.length() - modified.length();
    }

    /**
     * Rename files with extensions that WeChat's readFileSync blocks (permission denied).
     * Appends .txt to blocked extensions and generates a rename-map.json for runtime lookup.
     */
    private void renameBlockedExtensions() {
        int count = renameBlockedExtensions(releasePath.child("assets"));
        System.out.println("[MiniGameBackend] Generated rename-map.json with " + count + " entries");
    }

    /** Returns the number of renamed files. */
    static int renameBlockedExtensions(FileHandle assetsDir) {
        Set<String> allowedExts = new HashSet<>(Arrays.asList(
            // WeChat Mini Game official whitelist (69 extensions)
            // Source: https://developers.weixin.qq.com/minigame/dev/guide/base-ability/code-package.html
            "png", "jpg", "jpeg", "gif", "svg", "js", "json", "cer", "obj", "dae",
            "fbx", "mtl", "stl", "3ds", "mp3", "pvr", "wav", "plist", "ttf", "fnt",
            "gz", "ccz", "m4a", "mp4", "bmp", "atlas", "swf", "ani", "part", "proto",
            "bin", "sk", "mipmaps", "txt", "zip", "tt", "map", "ogg", "silk", "dbbin",
            "dbmv", "etc", "lmat", "lm", "ls", "lh", "lani", "lav", "lsani", "ltc",
            "aac", "astc", "br", "csv", "cur", "dat", "dds", "glb", "gltf", "ico",
            "ktx", "lmani", "lml", "pkm", "prefab", "scene", "skel", "wasm", "xml"
        ));
        assetsDir.mkdirs();

        // Always written, even empty, so the runtime never sees a map from an older build
        Map<String, String> renames = new TreeMap<>();
        renameFilesRecursive(assetsDir, assetsDir, allowedExts, renames);
        assetsDir.child("rename-map.json").writeString(toJsonObject(renames), false, "UTF-8");
        return renames.size();
    }

    /** Writes a flat JSON object of strings; InternalStorage.parseRenameMap reads it back. */
    static String toJsonObject(Map<String, String> map) {
        if (map.isEmpty()) return "{}\n";
        StringBuilder json = new StringBuilder("{\n");
        int i = 0;
        for (Map.Entry<String, String> entry : map.entrySet()) {
            json.append("  ");
            appendJsonString(json, entry.getKey());
            json.append(": ");
            appendJsonString(json, entry.getValue());
            json.append(++i < map.size() ? ",\n" : "\n");
        }
        return json.append("}\n").toString();
    }

    private static void appendJsonString(StringBuilder json, String value) {
        json.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                json.append('\\').append(c);
            } else if (c < 0x20) {
                json.append(String.format("\\u%04x", (int) c));
            } else {
                json.append(c);
            }
        }
        json.append('"');
    }

    private static void renameFilesRecursive(FileHandle dir, FileHandle root, Set<String> allowedExts, Map<String, String> renames) {
        FileHandle[] children = dir.list();
        if (children == null) return;
        for (FileHandle child : children) {
            if (child.isDirectory()) {
                renameFilesRecursive(child, root, allowedExts, renames);
            } else {
                String name = child.name();
                // Skip metadata files and dotfiles
                if (name.equals("rename-map.json") || name.equals("preload.txt") || name.startsWith(".")) continue;
                String ext = child.extension().toLowerCase();
                if (!allowedExts.contains(ext)) {
                    String relativePath = child.path().substring(root.path().length() + 1).replace('\\', '/');
                    String newName = name + ".txt";
                    FileHandle renamed = child.sibling(newName);
                    // Delete target if exists (incremental builds)
                    if (renamed.exists()) renamed.delete();
                    child.moveTo(renamed);
                    String renamedRelative = renamed.path().substring(root.path().length() + 1).replace('\\', '/');
                    renames.put("/" + relativePath, "/" + renamedRelative);
                }
            }
        }
    }
}
