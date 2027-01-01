package io.github.zakuro.android;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.StatFs;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.json.JSONObject;

/**
 * Packages a recompiled 3DS game into a standalone, V2-signed, installable Android APK on-device.
 *
 * <p>Each generated APK has its own deterministic package name ({@link StandaloneApp#packageName}),
 * its own launcher icon rendered from the game's 3DS HOME Menu icon, its own {@code SavesProvider}
 * authority, the Zakuro runtime native libraries, the game's recompiled {@code libtitle.so}, and
 * the game's {@code .3ds} ROM (plus optional update/DLC CIAs and mods/textures). The ~200 MB
 * on-device Clang compiler kit is excluded so the standalone app is completely self-contained and
 * independent of 3comp.
 */
final class StandaloneApkBuilder {
    static final String TEMPLATE_ASSET = "standalone-template.apk";
    static final String TEMPLATE_PACKAGE = "io.github.exaltds.standalone.template";
    static final String TEMPLATE_SAVES_AUTH = "io.github.exaltds.standalone.template.saves";
    static final String TEMPLATE_LABEL = "__3COMP_GAME_LABEL__";
    static final String TEMPLATE_VERSION_NAME = "1.0.0";

    private static final String INSTALL_RESULT = "io.github.exaltds.STANDALONE_INSTALL_RESULT";
    private static final String VERSION_PREFS = "standalone_apk_versions";
    private static final long SPACE_HEADROOM = 256L << 20;

    /** Runtime native libraries copied from 3comp's own APK (omits clang/llvm/cia3ds/ffmpeg). */
    static final Set<String> RUNTIME_LIBS = new HashSet<>(Arrays.asList(
            "lib/arm64-v8a/libzakuro_android.so",
            "lib/arm64-v8a/libadrenotools.so",
            "lib/arm64-v8a/libhook_impl.so",
            "lib/arm64-v8a/libmain_hook.so",
            "lib/arm64-v8a/libfile_redirect_hook.so",
            "lib/arm64-v8a/libgsl_alloc_hook.so",
            "lib/arm64-v8a/liblsfg_bridge.so"
    ));

    private static final Set<String> RUNTIME_LICENSES = new HashSet<>(Arrays.asList(
            "assets/licenses/ADRENOTOOLS.txt",
            "assets/licenses/LINKERNSBYPASS.txt",
            "assets/licenses/LSFG.txt",
            "assets/licenses/POCKET-NATIVE.txt",
            "assets/licenses/ZAKURO.txt",
            "assets/licenses/RUST-CRATES.txt",
            "assets/licenses/ORAS-MODS-NOTICE.txt",
            "assets/licenses/GPL-3.0.txt",
            "assets/licenses/EXALT-MODS.txt",
            "assets/licenses/CAL-SANS-UI.txt"
    ));

    static final class Result {
        final String gameId;
        final String packageName;
        final String gameName;
        final int versionCode;
        final File apkFile;

        Result(String gameId, String packageName, String gameName, int versionCode, File apkFile) {
            this.gameId = gameId;
            this.packageName = packageName;
            this.gameName = gameName;
            this.versionCode = versionCode;
            this.apkFile = apkFile;
        }
    }

    /** Inputs for the core host-testable APK assembler. */
    static final class Spec {
        String packageName;
        String appLabel;
        int versionCode;
        String versionName;
        byte[] templateApkBytes;
        File hostApkFile;
        File titleSoFile;
        File romFile;
        File updateFile;
        File dlcFile;
        File iconBinFile;
        File bannerBinFile;
        File layersDir;
        List<Exalt.Layer> layers;
        File texturesDir;
        byte[] foregroundPng;
        byte[] backgroundPng;
        byte[] legacyIconPng;
        byte[] manifestJson;
        File keystoreFile;
        File outputApk;
    }

    private StandaloneApkBuilder() { }

    /** Directory holding recently generated standalone APKs awaiting install or export. */
    static File outputDir(Context c) {
        return new File(c.getCacheDir(), "standalone-apks");
    }

    /** Returns the cached built APK for {@code id} if one already exists on disk, else null. */
    static File existingApk(Context c, String id) {
        if (id == null) return null;
        File f = new File(outputDir(c), StandaloneApp.packageName(id) + ".apk");
        return f.isFile() && f.length() > 0 ? f : null;
    }

    /** Builds and signs a standalone APK for the already-set-up game {@code id}. Blocking (worker thread). */
    static Result build(Context c, String id, ExaltSetup.Ui ui) throws Exception {
        if (ui.cancelled()) throw new IOException("Stopped.");
        File version = GameImport.active(c, id);
        File rom = new File(version, "game/game.3ds");
        File titleSo = new File(version, "code/title.so");
        if (!rom.isFile()) throw new IOException("The game's ROM file is missing. Set the game up again.");
        if (!titleSo.isFile()) throw new IOException("The game's compiled code (title.so) is missing. Set the game up again.");

        File dlc = new File(version, "dlc/dlc.cia");
        if (!dlc.isFile()) dlc = null;
        File update = ExaltSetup.installedUpdate(c, id);

        EmblemGames.Entry entry = EmblemGames.entry(id);
        String gameName = EmblemGames.shownName(c, id);
        if (gameName == null || gameName.trim().isEmpty()) gameName = entry != null ? entry.name : id;
        String packageName = StandaloneApp.packageName(id);
        int versionCode = nextVersionCode(c, packageName);
        String versionName = appVersionName(c);

        // Estimate required free space before writing gigabytes.
        File outDir = outputDir(c);
        GameImport.mkdir(outDir);
        File finalApk = new File(outDir, packageName + ".apk");
        if (finalApk.isFile()) finalApk.delete();

        long estimated = rom.length() + titleSo.length() + (dlc != null ? dlc.length() : 0)
                + (update != null ? update.length() : 0) + (32L << 20);
        if (estimated > AlignedApkWriter.MAX_ZIP32) {
            throw new IOException(String.format(Locale.ROOT,
                    "This game bundle is %.2f GB, which exceeds Android's 4 GB APK limit.", estimated / 1e9));
        }
        long free = new StatFs(outDir.getAbsolutePath()).getAvailableBytes();
        if (free < estimated + SPACE_HEADROOM) {
            throw new IOException(String.format(Locale.ROOT,
                    "Building the standalone APK needs about %.1f GB free; this device has %.1f GB.",
                    (estimated + SPACE_HEADROOM) / 1e9, free / 1e9));
        }

        ui.say("Preparing launcher icon…");
        if (!CartArt.extracted(c, id)) CartArt.extract(c, id);
        Bitmap gameIcon = CartArt.icon(c, id);
        StandaloneIcon.Rendered icons;
        try {
            icons = StandaloneIcon.render(gameIcon, gameName);
        } finally {
            if (gameIcon != null) gameIcon.recycle();
        }

        byte[] templateBytes;
        try (InputStream in = c.getAssets().open(TEMPLATE_ASSET)) {
            templateBytes = Streams.readAll(in);
        } catch (IOException e) {
            throw new IOException("Standalone APK template (" + TEMPLATE_ASSET + ") is missing from this build of 3comp.", e);
        }

        File artFolder = CartArt.folder(c, id);
        File iconBin = new File(artFolder, "icon.bin");
        File bannerBin = new File(artFolder, "banner.bin");
        List<Exalt.Layer> layers = Exalt.list(c, id);
        boolean hasMods = hasActiveModFiles(Exalt.layers(c, id), layers);
        File texturesDir = new File(GameImport.modsDir(version, id), "textures");
        boolean hasTextures = hasUserTextures(texturesDir);
        Exalt.Layer nagaLayer = Exalt.naga(c, id);
        boolean nagaOn = nagaLayer != null && nagaLayer.on;

        JSONObject manifest = new JSONObject();
        manifest.put("id", id);
        manifest.put("programId", GameKey.programId(id));
        String product = Exalt.productCode(c, id);
        manifest.put("productCode", product != null ? product : "");
        manifest.put("name", gameName);
        manifest.put("hasUpdate", update != null);
        manifest.put("hasDlc", dlc != null);
        manifest.put("naga", nagaOn);
        manifest.put("hasMods", hasMods);
        manifest.put("hasTextures", hasTextures);
        manifest.put("builderVersion", versionName);

        File tmpApk = new File(outDir, packageName + ".apk.part");
        if (tmpApk.isFile()) tmpApk.delete();

        Spec spec = new Spec();
        spec.packageName = packageName;
        spec.appLabel = gameName;
        spec.versionCode = versionCode;
        spec.versionName = versionName;
        spec.templateApkBytes = templateBytes;
        spec.hostApkFile = new File(c.getApplicationInfo().sourceDir);
        spec.titleSoFile = titleSo;
        spec.romFile = rom;
        spec.updateFile = update;
        spec.dlcFile = dlc;
        spec.iconBinFile = iconBin.isFile() ? iconBin : null;
        spec.bannerBinFile = bannerBin.isFile() ? bannerBin : null;
        spec.layersDir = Exalt.layers(c, id);
        spec.layers = layers;
        spec.texturesDir = hasTextures ? texturesDir : null;
        spec.foregroundPng = icons.foregroundPng;
        spec.backgroundPng = icons.backgroundPng;
        spec.legacyIconPng = icons.legacyPng;
        spec.manifestJson = manifest.toString(2).getBytes(StandardCharsets.UTF_8);
        spec.keystoreFile = new File(c.getFilesDir(), "signing/standalone.p12");
        spec.outputApk = tmpApk;

        try {
            assemble(spec, ui);
            if (ui.cancelled()) throw new IOException("Stopped.");
            if (finalApk.isFile()) finalApk.delete();
            if (!tmpApk.renameTo(finalApk))
                throw new IOException("Could not finalize standalone APK " + finalApk.getName());
            recordVersionCode(c, packageName, versionCode);
            return new Result(id, packageName, gameName, versionCode, finalApk);
        } catch (Exception e) {
            tmpApk.delete();
            throw e;
        }
    }

    /**
     * Core APK assembly and APK Signature Scheme v2 signing pipeline. Purely file-based so host-side
     * tests can invoke it directly and verify the resulting APK with {@code apksigner}, {@code zipalign},
     * and {@code aapt}.
     */
    static void assemble(Spec spec, ExaltSetup.Ui ui) throws Exception {
        if (ui != null) ui.say("Patching standalone manifest and resources…");
        Map<String, String> manifestReplacements = new HashMap<>();
        manifestReplacements.put(TEMPLATE_PACKAGE, spec.packageName);
        manifestReplacements.put(TEMPLATE_SAVES_AUTH, spec.packageName + ".saves");
        manifestReplacements.put(TEMPLATE_LABEL, spec.appLabel);
        if (spec.versionName != null && !spec.versionName.isEmpty()) {
            manifestReplacements.put(TEMPLATE_VERSION_NAME, spec.versionName);
        }

        byte[] manifestXml = null;
        byte[] resourcesArsc = null;
        byte[] adaptiveIconXml = null;
        try (ZipInputStream zin = new ZipInputStream(new java.io.ByteArrayInputStream(spec.templateApkBytes))) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                String name = e.getName();
                if ("AndroidManifest.xml".equals(name)) {
                    manifestXml = ApkBinaryPatcher.patchManifest(Streams.readAll(zin), manifestReplacements, spec.versionCode);
                } else if ("resources.arsc".equals(name)) {
                    resourcesArsc = ApkBinaryPatcher.patchResourcesArsc(Streams.readAll(zin), spec.packageName);
                } else if ("res/mipmap-anydpi-v26/ic_launcher.xml".equals(name)) {
                    adaptiveIconXml = Streams.readAll(zin);
                }
            }
        }
        if (manifestXml == null || resourcesArsc == null || adaptiveIconXml == null) {
            throw new IOException("Standalone APK template is incomplete.");
        }

        try (AlignedApkWriter apk = new AlignedApkWriter(spec.outputApk)) {
            // 1. Manifest, resources, and custom launcher icons.
            apk.addDeflated("AndroidManifest.xml", manifestXml);
            apk.addStored("resources.arsc", resourcesArsc, AlignedApkWriter.ALIGN_4);
            apk.addDeflated("res/mipmap-anydpi-v26/ic_launcher.xml", adaptiveIconXml);
            apk.addDeflated("res/drawable-xxxhdpi-v4/ic_launcher_foreground.png", spec.foregroundPng);
            apk.addDeflated("res/drawable-xxxhdpi-v4/ic_launcher_background.png", spec.backgroundPng);
            apk.addDeflated("res/mipmap-xxxhdpi-v4/ic_launcher.png", spec.legacyIconPng);

            // 2. Runtime DEX, native runtime libraries, fonts, cheats, and licenses from 3comp's own APK.
            if (ui != null) ui.say("Bundling runtime engine…");
            if (spec.hostApkFile != null && spec.hostApkFile.isFile()) {
                try (ZipFile host = new ZipFile(spec.hostApkFile)) {
                    Enumeration<? extends ZipEntry> entries = host.entries();
                    while (entries.hasMoreElements()) {
                        if (ui != null && ui.cancelled()) throw new IOException("Stopped.");
                        ZipEntry e = entries.nextElement();
                        if (e.isDirectory()) continue;
                        String name = e.getName();
                        if (name.matches("classes\\d*\\.dex")) {
                            try (InputStream in = host.getInputStream(e)) {
                                apk.addStoredStream(name, in, e.getSize(), AlignedApkWriter.ALIGN_4, null);
                            }
                        } else if (RUNTIME_LIBS.contains(name)) {
                            try (InputStream in = host.getInputStream(e)) {
                                apk.addStoredStream(name, in, e.getSize(), AlignedApkWriter.ALIGN_PAGE_16K, null);
                            }
                        } else if (name.startsWith("assets/fonts/")
                                || "assets/cheats/3ds.json".equals(name)
                                || RUNTIME_LICENSES.contains(name)) {
                            try (InputStream in = host.getInputStream(e)) {
                                apk.addDeflatedStream(name, in);
                            }
                        }
                    }
                }
            }

            // 3. Recompiled game code (lib/arm64-v8a/libtitle.so, 16 KiB-aligned for Android 15+ and extractNativeLibs).
            if (ui != null) ui.say("Packaging compiled game code…");
            apk.addStoredFile("lib/arm64-v8a/" + StandaloneApp.TITLE_LIB_NAME, spec.titleSoFile,
                    AlignedApkWriter.ALIGN_PAGE_16K, null);

            // 4. Standalone manifest and optional sidebar art.
            apk.addStored("assets/" + StandaloneApp.MANIFEST_ASSET, spec.manifestJson, AlignedApkWriter.ALIGN_4);
            if (spec.iconBinFile != null && spec.iconBinFile.isFile()) {
                apk.addDeflatedFile("assets/" + StandaloneApp.ICON_ASSET, spec.iconBinFile);
            }
            if (spec.bannerBinFile != null && spec.bannerBinFile.isFile()) {
                apk.addDeflatedFile("assets/" + StandaloneApp.BANNER_ASSET, spec.bannerBinFile);
            }

            // 5. Uncompressed 16 KiB-aligned ROM (and optional update/DLC) for zero-copy mmap at runtime.
            apk.addStoredFile("assets/" + StandaloneApp.GAME_ASSET, spec.romFile, AlignedApkWriter.ALIGN_PAGE_16K,
                    (written, total) -> {
                        if (ui != null) {
                            int pct = total > 0 ? (int) (written * 100 / total) : 0;
                            ui.say(String.format(Locale.ROOT, "Packaging game into APK… %d%%", pct),
                                    total > 0 ? (double) written / total : BuildProgress.UNKNOWN);
                            return ui.cancelled();
                        }
                        return false;
                    });
            if (spec.updateFile != null && spec.updateFile.isFile()) {
                apk.addStoredFile("assets/" + StandaloneApp.UPDATE_ASSET, spec.updateFile, AlignedApkWriter.ALIGN_PAGE_16K,
                        (written, total) -> {
                            if (ui != null) {
                                int pct = total > 0 ? (int) (written * 100 / total) : 0;
                                ui.say(String.format(Locale.ROOT, "Packaging game update… %d%%", pct),
                                        total > 0 ? (double) written / total : BuildProgress.UNKNOWN);
                                return ui.cancelled();
                            }
                            return false;
                        });
            }
            if (spec.dlcFile != null && spec.dlcFile.isFile()) {
                apk.addStoredFile("assets/" + StandaloneApp.DLC_ASSET, spec.dlcFile, AlignedApkWriter.ALIGN_PAGE_16K,
                        (written, total) -> {
                            if (ui != null) {
                                int pct = total > 0 ? (int) (written * 100 / total) : 0;
                                ui.say(String.format(Locale.ROOT, "Packaging DLC… %d%%", pct),
                                        total > 0 ? (double) written / total : BuildProgress.UNKNOWN);
                                return ui.cancelled();
                            }
                            return false;
                        });
            }

            // 6. Optional active mod layers and HD textures (compressed).
            if (spec.layersDir != null && spec.layers != null) {
                for (Exalt.Layer layer : spec.layers) {
                    if (!layer.on) continue;
                    File layerDir = new File(spec.layersDir, layer.name);
                    for (String sub : new String[]{"romfs", "romfs_ext", "textures"}) {
                        File tree = new File(layerDir, sub);
                        if (tree.isDirectory()) {
                            if (ui != null) ui.say("Packaging mod " + layer.name + "…");
                            addDirectoryDeflated(apk, tree, "assets/" + StandaloneApp.MODS_ASSET + "/" + layer.name + "/" + sub, ui);
                        }
                    }
                }
            }
            if (spec.texturesDir != null && spec.texturesDir.isDirectory()) {
                if (ui != null) ui.say("Packaging HD textures…");
                addTexturesDeflated(apk, spec.texturesDir, "assets/" + StandaloneApp.TEXTURES_ASSET, ui);
            }

            apk.finish();
        }

        // 7. Sign the aligned APK in place using APK Signature Scheme v2.
        if (ui != null) ui.say("Signing standalone APK…", 0);
        ApkSignerV2.SigningKey key = ApkSignerV2.loadOrCreateKey(spec.keystoreFile);
        ApkSignerV2.signInPlace(spec.outputApk, key, (hashed, total) -> {
            if (ui != null) {
                int pct = total > 0 ? (int) (hashed * 100 / total) : 0;
                ui.say(String.format(Locale.ROOT, "Signing standalone APK… %d%%", pct),
                        total > 0 ? (double) hashed / total : BuildProgress.UNKNOWN);
                return ui.cancelled();
            }
            return false;
        });
    }

    private static void addDirectoryDeflated(AlignedApkWriter apk, File dir, String prefix, ExaltSetup.Ui ui) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
        for (File child : children) {
            if (ui != null && ui.cancelled()) throw new IOException("Stopped.");
            String childPath = prefix + "/" + child.getName();
            if (child.isDirectory()) addDirectoryDeflated(apk, child, childPath, ui);
            else if (child.isFile()) apk.addDeflatedFile(childPath, child);
        }
    }

    private static void addTexturesDeflated(AlignedApkWriter apk, File dir, String prefix, ExaltSetup.Ui ui) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
        for (File child : children) {
            if (ui != null && ui.cancelled()) throw new IOException("Stopped.");
            // Skip .exalt-layers (those come from the mod layers themselves).
            if (Exalt.LAYER_TEXTURES.equals(child.getName())) continue;
            String childPath = prefix + "/" + child.getName();
            if (child.isDirectory()) addTexturesDeflated(apk, child, childPath, ui);
            else if (child.isFile()) apk.addDeflatedFile(childPath, child);
        }
    }

    private static boolean hasActiveModFiles(File layersDir, List<Exalt.Layer> layers) {
        if (layersDir == null || layers == null) return false;
        for (Exalt.Layer layer : layers) {
            if (!layer.on) continue;
            File dir = new File(layersDir, layer.name);
            for (String sub : new String[]{"romfs", "romfs_ext", "textures"}) {
                if (new File(dir, sub).isDirectory()) return true;
            }
        }
        return false;
    }

    private static boolean hasUserTextures(File texturesDir) {
        if (texturesDir == null || !texturesDir.isDirectory()) return false;
        File[] children = texturesDir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (!Exalt.LAYER_TEXTURES.equals(child.getName())) return true;
        }
        return false;
    }

    /** Picks a versionCode strictly greater than both any installed copy and our last recorded build. */
    private static int nextVersionCode(Context c, String packageName) {
        SharedPreferences prefs = c.getSharedPreferences(VERSION_PREFS, Context.MODE_PRIVATE);
        int last = prefs.getInt(packageName, 0);
        int installed = 0;
        try {
            PackageInfo info = c.getPackageManager().getPackageInfo(packageName, 0);
            installed = (int) Math.min(Integer.MAX_VALUE - 1, info.getLongVersionCode());
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return Math.max(1, Math.max(last, installed) + 1);
    }

    private static void recordVersionCode(Context c, String packageName, int versionCode) {
        c.getSharedPreferences(VERSION_PREFS, Context.MODE_PRIVATE)
                .edit().putInt(packageName, versionCode).apply();
    }

    private static String appVersionName(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v != null && !v.trim().isEmpty() ? v.trim() : "1.0.0";
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    /** True if the standalone APK for {@code packageName} is currently installed on this device. */
    static boolean isInstalled(Context c, String packageName) {
        try {
            c.getPackageManager().getPackageInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Launches an already-installed standalone game APK; returns false if not installed. */
    static boolean launchInstalled(Context c, String packageName) {
        Intent launch = c.getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(launch);
        return true;
    }

    /** Copies the signed standalone APK to a user-chosen Storage Access Framework URI. */
    static void exportToUri(Context c, File apk, Uri destination, ExaltSetup.Ui ui) throws IOException {
        long total = apk.length(), copied = 0, lastReport = 0;
        try (InputStream in = new FileInputStream(apk);
             OutputStream out = c.getContentResolver().openOutputStream(destination, "w")) {
            if (out == null) throw new IOException("Cannot write to the selected file.");
            byte[] buf = new byte[1 << 20];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                copied += n;
                if (ui != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastReport >= 200 || copied == total) {
                        lastReport = now;
                        int pct = total > 0 ? (int) (copied * 100 / total) : 0;
                        ui.say(String.format(Locale.ROOT, "Exporting APK… %d%%", pct),
                                total > 0 ? (double) copied / total : BuildProgress.UNKNOWN);
                    }
                }
            }
            out.flush();
        }
    }

    /**
     * Hands a standalone signed APK to Android's {@link PackageInstaller}. {@code done} is called
     * with {@code null} on success, or an error description on failure/cancellation. Blocking while
     * streaming the APK into the install session.
     */
    static void install(Context c, File apk, String targetPackageName, java.util.function.Consumer<String> done) throws IOException {
        if (!apk.isFile()) throw new IOException("The standalone APK file was not found.");
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(targetPackageName);
        params.setSize(apk.length());
        int sessionId = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(sessionId)) {
            try (OutputStream out = session.openWrite("base.apk", 0, apk.length());
                 InputStream in = new FileInputStream(apk)) {
                byte[] buffer = new byte[1 << 20];
                for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
                session.fsync(out);
            }
            Context app = c.getApplicationContext();
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent result) {
                    int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        @SuppressWarnings("deprecation")
                        Intent confirm = result.getParcelableExtra(Intent.EXTRA_INTENT);
                        if (confirm == null) {
                            finish("The system installer did not provide a confirmation prompt.");
                        } else {
                            try {
                                ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                            } catch (RuntimeException e) {
                                finish("Could not open the install prompt: " + e.getMessage());
                            }
                        }
                        return;
                    }
                    if (status == PackageInstaller.STATUS_SUCCESS) {
                        finish(null);
                    } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                        finish("Installation cancelled.");
                    } else {
                        String msg = result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                        finish(msg == null || msg.isEmpty() ? "Installation failed (status " + status + ")." : msg);
                    }
                }

                private void finish(String error) {
                    try { app.unregisterReceiver(this); } catch (IllegalArgumentException ignored) { }
                    done.accept(error);
                }
            };
            String action = INSTALL_RESULT + "." + UUID.randomUUID();
            app.registerReceiver(receiver, new IntentFilter(action), 4 /* Context.RECEIVER_NOT_EXPORTED */);
            try {
                PendingIntent pending = PendingIntent.getBroadcast(
                        app, sessionId, new Intent(action).setPackage(app.getPackageName()),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                session.commit(pending.getIntentSender());
            } catch (RuntimeException e) {
                try { app.unregisterReceiver(receiver); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            try { installer.abandonSession(sessionId); } catch (RuntimeException cleanup) { e.addSuppressed(cleanup); }
            Log.e(StandaloneApp.TAG, "Standalone APK install failed", e);
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
        }
    }
}
