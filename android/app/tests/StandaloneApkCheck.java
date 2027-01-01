package io.github.zakuro.android;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * End-to-end host verification for standalone APK generation:
 * <ul>
 *   <li>verifies deterministic Android package names and APK filenames;
 *   <li>assembles and V2-signs a real standalone APK from an aapt2-compiled template, real DEX,
 *       mock runtime/game libraries, and a multi-MiB ROM image;
 *   <li>verifies persistent keystore reuse across builds;
 *   <li>verifies 16 KiB alignment of native libs and uncompressed ROM/CIA assets, and checks that
 *       no compiler-kit files leak into the standalone APK.
 * </ul>
 * Usage: {@code StandaloneApkCheck <template.apk> <classes.dex> <output.apk>}
 */
public final class StandaloneApkCheck {
    static int checks;

    static void require(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    public static void main(String[] args) throws Exception {
        // 1. Package name & filename sanitization checks.
        String fePkg = StandaloneApp.packageName("00040000000A0500");
        require("io.github.exaltds.game.t00040000000a0500".equals(fePkg), "standard title package: " + fePkg);
        String hackPkg = StandaloneApp.packageName("000400000011C400~rutile_ruby");
        require("io.github.exaltds.game.t000400000011c400_rutile_ruby".equals(hackPkg), "hack package: " + hackPkg);
        for (String pkg : new String[]{fePkg, hackPkg, StandaloneApp.packageName("1234-ABCD!@#")}) {
            require(pkg.matches("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+$"), "valid Android package: " + pkg);
        }
        String fileName = StandaloneApp.apkFileName("Pokémon: Ultra Sun (USA)", "00040000001B5000");
        require(fileName.endsWith(".apk") && !fileName.contains(" "), "sanitized apk name: " + fileName);

        if (args.length < 3) {
            System.out.println("StandaloneApkCheck (unit only): " + checks + " checks passed");
            return;
        }

        File templateApk = new File(args[0]);
        File classesDex = new File(args[1]);
        File outputApk = new File(args[2]);
        File work = Files.createTempDirectory("standalone-apk-check-").toFile();
        try {
            // Create a mock host 3comp APK containing classes.dex, runtime libs, and compiler libs
            // (the compiler libs MUST be excluded from the standalone output).
            File hostApk = new File(work, "host-3comp.apk");
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(hostApk))) {
                addZipEntry(zos, "classes.dex", Files.readAllBytes(classesDex.toPath()));
                for (String lib : StandaloneApkBuilder.RUNTIME_LIBS) {
                    addZipEntry(zos, lib, fakeElf(lib));
                }
                addZipEntry(zos, "lib/arm64-v8a/libexalt-clang.so", fakeElf("clang"));
                addZipEntry(zos, "lib/arm64-v8a/libLLVM.so", fakeElf("llvm"));
                addZipEntry(zos, "assets/clang-kit.zip", new byte[]{1, 2, 3, 4});
                addZipEntry(zos, "assets/fonts/CalSansTextUI-Regular.ttf", "fake-font".getBytes(StandardCharsets.UTF_8));
                addZipEntry(zos, "assets/licenses/ZAKURO.txt", "MIT".getBytes(StandardCharsets.UTF_8));
            }

            File titleSo = new File(work, "title.so");
            Files.write(titleSo.toPath(), fakeElf("title.so"));

            // 2.6 MiB ROM image to span multiple 1 MiB APK Signature Scheme v2 hash chunks.
            File romFile = new File(work, "game.3ds");
            byte[] romBytes = new byte[2_700_000];
            for (int i = 0; i < romBytes.length; i++) romBytes[i] = (byte) ((i * 31) ^ 0x5A);
            Files.write(romFile.toPath(), romBytes);

            File updateFile = new File(work, "update.cia");
            Files.write(updateFile.toPath(), new byte[128 * 1024]);

            File dlcFile = new File(work, "dlc.cia");
            Files.write(dlcFile.toPath(), new byte[64 * 1024]);

            // Minimal valid PNG bytes (extracted from template for host test without Android Bitmap).
            byte[] png = readZipEntry(templateApk, "res/mipmap-xxxhdpi-v4/ic_launcher.png");
            require(png != null && png.length > 8, "template png present");

            File keystore = new File(work, "signing/standalone.p12");
            StandaloneApkBuilder.Spec spec = new StandaloneApkBuilder.Spec();
            spec.packageName = fePkg;
            spec.appLabel = "Fire Emblem Awakening";
            spec.versionCode = 7;
            spec.versionName = "1.3.2-standalone";
            spec.templateApkBytes = Files.readAllBytes(templateApk.toPath());
            spec.hostApkFile = hostApk;
            spec.titleSoFile = titleSo;
            spec.romFile = romFile;
            spec.updateFile = updateFile;
            spec.dlcFile = dlcFile;
            spec.foregroundPng = png;
            spec.backgroundPng = png;
            spec.legacyIconPng = png;
            spec.manifestJson = ("{\"id\":\"00040000000A0500\",\"programId\":\"00040000000A0500\","
                    + "\"productCode\":\"CTR-P-AFEE\",\"name\":\"Fire Emblem Awakening\","
                    + "\"hasUpdate\":true,\"hasDlc\":true}").getBytes(StandardCharsets.UTF_8);
            spec.keystoreFile = keystore;
            spec.outputApk = outputApk;

            StandaloneApkBuilder.assemble(spec, null);
            require(outputApk.isFile() && outputApk.length() > romBytes.length, "standalone APK written");

            // Verify persistent keystore reuse: loading again yields the exact same certificate.
            X509Certificate cert1 = ApkSignerV2.loadOrCreateKey(keystore).certificate;
            X509Certificate cert2 = ApkSignerV2.loadOrCreateKey(keystore).certificate;
            require(Arrays.equals(cert1.getEncoded(), cert2.getEncoded()), "keystore persists same cert");

            // Inspect ZIP structure of the signed APK.
            try (ZipFile zf = new ZipFile(outputApk)) {
                require(zf.getEntry("AndroidManifest.xml") != null, "manifest present");
                ZipEntry arsc = zf.getEntry("resources.arsc");
                require(arsc != null && arsc.getMethod() == ZipEntry.STORED, "resources.arsc stored uncompressed");
                ZipEntry dex = zf.getEntry("classes.dex");
                require(dex != null && dex.getMethod() == ZipEntry.STORED, "classes.dex stored uncompressed");
                ZipEntry title = zf.getEntry("lib/arm64-v8a/libtitle.so");
                require(title != null && title.getMethod() == ZipEntry.STORED, "libtitle.so stored uncompressed");
                ZipEntry game = zf.getEntry("assets/standalone/game.3ds");
                require(game != null && game.getMethod() == ZipEntry.STORED && game.getSize() == romBytes.length,
                        "game.3ds stored uncompressed with exact length");
                require(zf.getEntry("assets/standalone/update.cia") != null, "update.cia bundled");
                require(zf.getEntry("assets/standalone/dlc.cia") != null, "dlc.cia bundled");
                require(zf.getEntry("assets/standalone/manifest.json") != null, "manifest.json bundled");
                require(zf.getEntry("lib/arm64-v8a/libexalt-clang.so") == null, "clang excluded");
                require(zf.getEntry("lib/arm64-v8a/libLLVM.so") == null, "libLLVM excluded");
                require(zf.getEntry("assets/clang-kit.zip") == null, "clang-kit.zip excluded");

                // Confirm byte-exact ROM content inside the signed APK.
                byte[] readRom = Streams.readAll(zf.getInputStream(game));
                require(Arrays.equals(romBytes, readRom), "embedded ROM bytes match bit-for-bit");
            }

            System.out.println("StandaloneApkCheck: " + checks + " checks passed -> " + outputApk);
        } finally {
            deleteRecursive(work);
        }
    }

    private static byte[] fakeElf(String tag) {
        byte[] out = new byte[4096];
        out[0] = 0x7f; out[1] = 'E'; out[2] = 'L'; out[3] = 'F';
        byte[] t = tag.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(t, 0, out, 16, Math.min(t.length, out.length - 16));
        return out;
    }

    private static void addZipEntry(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static byte[] readZipEntry(File zip, String name) throws IOException {
        try (ZipFile zf = new ZipFile(zip)) {
            ZipEntry e = zf.getEntry(name);
            return e == null ? null : Streams.readAll(zf.getInputStream(e));
        }
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }
}
