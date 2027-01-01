package io.github.zakuro.android;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Runtime support for standalone 3DS game APKs built on-device by 3comp.
 *
 * <p>A standalone APK carries {@code assets/standalone/manifest.json}, its own package name
 * ({@code io.github.exaltds.game.<slug>}), its own launcher icon and app label, its recompiled
 * {@code lib/arm64-v8a/libtitle.so}, and the game's uncompressed 16 KiB-aligned {@code game.3ds}
 * (plus optional {@code update.cia} and {@code dlc.cia}) read directly from {@code base.apk} via
 * zero-copy {@code mmap}. It runs completely independently of 3comp.
 */
final class StandaloneApp {
    static final String TAG = "3compStandalone";
    static final String PACKAGE_PREFIX = "io.github.exaltds.game.";
    static final String ASSET_DIR = "standalone";
    static final String MANIFEST_ASSET = ASSET_DIR + "/manifest.json";
    static final String GAME_ASSET = ASSET_DIR + "/game.3ds";
    static final String UPDATE_ASSET = ASSET_DIR + "/update.cia";
    static final String DLC_ASSET = ASSET_DIR + "/dlc.cia";
    static final String MODS_ASSET = ASSET_DIR + "/mods";
    static final String TEXTURES_ASSET = ASSET_DIR + "/textures";
    static final String ICON_ASSET = ASSET_DIR + "/icon.bin";
    static final String BANNER_ASSET = ASSET_DIR + "/banner.bin";
    static final String TITLE_LIB_NAME = "libtitle.so";
    /** Fixed 36-char UUID matching GameImport.pointed's pointer format. */
    static final String VERSION_UUID = "00000000-0000-4000-8000-000000000001";

    private static volatile Boolean cachedStandalone;
    private static volatile Config cachedConfig;

    static final class Config {
        final String id;
        final String programId;
        final String productCode;
        final String name;
        final boolean hasUpdate;
        final boolean hasDlc;
        final boolean naga;
        final boolean hasTextures;
        final boolean hasMods;

        Config(String id, String programId, String productCode, String name,
               boolean hasUpdate, boolean hasDlc, boolean naga, boolean hasTextures, boolean hasMods) {
            this.id = id;
            this.programId = programId;
            this.productCode = productCode;
            this.name = name;
            this.hasUpdate = hasUpdate;
            this.hasDlc = hasDlc;
            this.naga = naga;
            this.hasTextures = hasTextures;
            this.hasMods = hasMods;
        }
    }

    private StandaloneApp() { }

    /** Deterministic, Android-valid package name for a 3DS game key (16-hex title ID or hack key). */
    static String packageName(String gameId) {
        if (gameId == null || gameId.trim().isEmpty())
            throw new IllegalArgumentException("Missing game ID");
        StringBuilder slug = new StringBuilder();
        String lower = gameId.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) slug.append(c);
            else slug.append('_');
        }
        // Collapse repeated underscores and trim trailing underscores.
        String clean = slug.toString().replaceAll("_+", "_").replaceAll("^_+|_+$", "");
        if (clean.isEmpty()) clean = "game";
        // Android package segments must start with a letter [a-z].
        return PACKAGE_PREFIX + "t" + clean;
    }

    /** Clean filename stem for an exported standalone APK. */
    static String apkFileName(String gameName, String gameId) {
        String base = (gameName == null ? "" : gameName).replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^_+|_+$", "");
        if (base.isEmpty()) base = gameId == null ? "3ds_game" : gameId;
        if (base.length() > 64) base = base.substring(0, 64);
        return base + ".apk";
    }

    /** True when the current process is a standalone game APK rather than 3comp or Zakuroishi. */
    static boolean is(Context c) {
        Boolean cached = cachedStandalone;
        if (cached != null) return cached;
        if (c == null) return false;
        boolean found = false;
        try (InputStream ignored = c.getAssets().open(MANIFEST_ASSET)) {
            found = true;
        } catch (IOException ignored) {
            found = false;
        }
        cachedStandalone = found;
        return found;
    }

    /** Parses {@code assets/standalone/manifest.json}, or null when this is not a standalone APK. */
    static Config config(Context c) {
        if (!is(c)) return null;
        Config cfg = cachedConfig;
        if (cfg != null) return cfg;
        try (InputStream in = c.getAssets().open(MANIFEST_ASSET)) {
            byte[] bytes = Streams.readAll(in);
            JSONObject obj = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String id = obj.getString("id");
            String programId = obj.optString("programId", GameKey.programId(id));
            String productCode = obj.optString("productCode", "");
            String name = obj.optString("name", id);
            cfg = new Config(
                    id,
                    programId,
                    productCode,
                    name,
                    obj.optBoolean("hasUpdate", false),
                    obj.optBoolean("hasDlc", false),
                    obj.optBoolean("naga", false),
                    obj.optBoolean("hasTextures", false),
                    obj.optBoolean("hasMods", false));
            cachedConfig = cfg;
            return cfg;
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse standalone manifest", e);
            return null;
        }
    }

    /** Display title of the standalone game, for dialogs and the in-game sidebar. */
    static String label(Context c) {
        Config cfg = config(c);
        return cfg != null && !cfg.name.isEmpty() ? cfg.name : "Game";
    }

    /**
     * Ensures this standalone APK's writable runtime layout exists in {@code files/imports/standalone}
     * (symlinked saves, game metadata, bundled mods/textures, art for the sidebar header, and initial
     * default settings). Heavy read-only files ({@code game.3ds}, {@code update.cia}, {@code dlc.cia},
     * {@code libtitle.so}) are never copied to {@code files/}; they stay in the APK / {@code nativeLibraryDir}.
     */
    static File ensurePrepared(Context c) throws Exception {
        Config cfg = config(c);
        if (cfg == null) throw new IOException("Missing standalone game manifest.");

        // Register the title in EmblemGames so Sidebar, GameSettings, and FlightLog know its enhancements.
        EmblemGames.Entry identified = EmblemGames.identified(cfg.programId, cfg.productCode, cfg.name);
        EmblemGames.Entry entry = GameKey.hack(cfg.id) ? EmblemGames.setUpAs(identified, cfg.id) : identified;
        EmblemGames.register(c, entry);

        File imports = new File(c.getFilesDir(), "imports");
        File version = new File(imports, VERSION_UUID);
        File data = new File(version, "data");
        GameImport.mkdir(data);
        GameMetadata.store(version, cfg.name);

        // Symlink data/user -> files/savedata/<id>/user so SavesProvider, SaveArchive, and runtime share one save tree.
        File saveUser = new File(c.getFilesDir(), "savedata/" + cfg.id + "/user");
        GameImport.mkdir(saveUser);
        File dataUser = new File(data, "user");
        if (!Files.exists(dataUser.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Os.symlink(saveUser.getAbsolutePath(), dataUser.getAbsolutePath());
        }

        // Point files/imports/<id>.active to VERSION_UUID so GameImport.pointed/active work seamlessly.
        File pointer = new File(imports, cfg.id + ".active");
        String currentPointer = pointer.isFile()
                ? new String(Files.readAllBytes(pointer.toPath()), StandardCharsets.UTF_8).trim()
                : "";
        if (!VERSION_UUID.equals(currentPointer)) {
            Files.write(pointer.toPath(), VERSION_UUID.getBytes(StandardCharsets.UTF_8));
        }

        // Extract bundled sidebar art and optional mods/textures once per installed APK version.
        String apkStamp = apkVersionStamp(c);
        File stampFile = new File(version, ".standalone-stamp");
        String existingStamp = stampFile.isFile()
                ? new String(Files.readAllBytes(stampFile.toPath()), StandardCharsets.UTF_8).trim()
                : "";
        boolean firstRun = existingStamp.isEmpty();
        if (!apkStamp.equals(existingStamp)) {
            extractArt(c, cfg.id);
            extractBundledMods(c, cfg, version);
            if (firstRun) {
                Exalt.firstSetup(c, cfg.id);
            }
            Files.write(stampFile.toPath(), apkStamp.getBytes(StandardCharsets.UTF_8));
        }
        return version;
    }

    /** Builds the launch Intent for {@link Game} reading the ROM/update/DLC directly from {@code base.apk}. */
    static Intent launchIntent(Context c) throws Exception {
        Config cfg = config(c);
        if (cfg == null) throw new IOException("Missing standalone game manifest.");
        File version = ensurePrepared(c);
        String sourceApk = c.getApplicationInfo().sourceDir;
        if (sourceApk == null || !new File(sourceApk).isFile())
            throw new IOException("Standalone APK path is unavailable.");

        File libTitle = new File(c.getApplicationInfo().nativeLibraryDir, TITLE_LIB_NAME);
        GameSettings settings = GameSettings.load(c, cfg.id);
        if (settings.flag("aot")) {
            if (!libTitle.isFile())
                throw new IOException("Compiled game library (" + TITLE_LIB_NAME + ") is missing from this APK.");
            try (java.nio.channels.FileChannel ch = new java.io.FileInputStream(libTitle).getChannel()) {
                NativeLibrary.inspect(ch).requireCompatible();
            }
        }

        Intent intent = new Intent(c, Game.class);
        putEmbeddedRange(c, intent, GAME_ASSET, sourceApk, "game", "game_offset", "game_length", true);
        if (cfg.hasUpdate) {
            putEmbeddedRange(c, intent, UPDATE_ASSET, sourceApk, "update_file", "update_offset", "update_length", false);
        }
        if (cfg.hasDlc) {
            putEmbeddedRange(c, intent, DLC_ASSET, sourceApk, "dlc_file", "dlc_offset", "dlc_length", false);
        }
        intent.putExtra("code", libTitle.getAbsolutePath());
        intent.putExtra("data", new File(version, "data").getAbsolutePath());
        settings.apply(intent, version);
        if (settings.name == null || settings.name.trim().isEmpty()) {
            intent.putExtra("game_name", cfg.name);
        }
        return intent;
    }

    private static void putEmbeddedRange(
            Context c, Intent intent, String assetPath, String sourceApk,
            String fileKey, String offsetKey, String lengthKey, boolean required) throws IOException {
        try (AssetFileDescriptor afd = c.getAssets().openFd(assetPath)) {
            intent.putExtra(fileKey, sourceApk);
            intent.putExtra(offsetKey, afd.getStartOffset());
            intent.putExtra(lengthKey, afd.getLength());
        } catch (IOException e) {
            if (required) throw new IOException("Bundled game image (" + assetPath + ") cannot be mapped from the APK: " + e.getMessage(), e);
            Log.w(TAG, "Optional bundled asset missing: " + assetPath, e);
        }
    }

    private static String apkVersionStamp(Context c) {
        try {
            PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return info.getLongVersionCode() + "/" + info.lastUpdateTime;
        } catch (Exception e) {
            return "1";
        }
    }

    private static void extractArt(Context c, String id) {
        File folder = CartArt.folder(c, id);
        if (!folder.isDirectory() && !folder.mkdirs()) return;
        copyAssetIfExists(c.getAssets(), ICON_ASSET, new File(folder, "icon.bin"));
        copyAssetIfExists(c.getAssets(), BANNER_ASSET, new File(folder, "banner.bin"));
    }

    private static void extractBundledMods(Context c, Config cfg, File version) throws Exception {
        AssetManager assets = c.getAssets();
        if (cfg.hasMods) {
            File layersHome = Exalt.layers(c, cfg.id);
            GameImport.mkdir(layersHome);
            copyAssetTree(assets, MODS_ASSET, layersHome);
            File managed = new File(layersHome, ".managed");
            if (!managed.isFile()) managed.createNewFile();
            Exalt.apply(c, cfg.id, false);
        }
        if (cfg.hasTextures) {
            File texDir = new File(GameImport.modsDir(version, cfg.id), "textures");
            GameImport.mkdir(texDir);
            copyAssetTree(assets, TEXTURES_ASSET, texDir);
        }
    }

    private static void copyAssetIfExists(AssetManager assets, String assetPath, File dest) {
        try (InputStream in = assets.open(assetPath); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        } catch (IOException ignored) {
            // Optional art asset not bundled.
        }
    }

    private static void copyAssetTree(AssetManager assets, String assetPath, File destDir) throws IOException {
        String[] children = assets.list(assetPath);
        if (children == null || children.length == 0) {
            // Leaf file
            GameImport.mkdir(destDir.getParentFile());
            try (InputStream in = assets.open(assetPath); OutputStream out = new FileOutputStream(destDir)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            return;
        }
        GameImport.mkdir(destDir);
        for (String child : children) {
            copyAssetTree(assets, assetPath + "/" + child, new File(destDir, child));
        }
    }
}
