package io.github.zakuro.android;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Streaming, zipalign-compliant ZIP32 writer for building Android APKs up to 4 GiB directly on
 * disk without buffering large entries in memory:
 * <ul>
 *   <li>aligns uncompressed {@code STORED} entries to any power-of-two boundary (4 bytes for
 *       {@code resources.arsc}/{@code classes.dex}, 16 KiB for {@code lib/arm64-v8a/*.so} and
 *       memory-mapped ROM/CIA assets so both Android 15+ 16 KB pages and {@code zipalign -c -P 16 4}
 *       pass);
 *   <li>uses {@code long} unsigned 32-bit offsets/sizes so 2–4 GiB 3DS ROM APKs never overflow
 *       signed 32-bit integers;
 *   <li>computes CRC-32 during a single streaming write pass and back-patches the Local File Header
 *       in place, avoiding a second read pass over gigabyte ROM files.
 * </ul>
 */
final class AlignedApkWriter implements Closeable {
    static final long MAX_ZIP32 = 0xFFFFFF00L;
    static final int ALIGN_4 = 4;
    static final int ALIGN_PAGE_16K = 16384;

    private static final int METHOD_STORED = 0;
    private static final int METHOD_DEFLATED = 8;
    private static final int SIG_LFH = 0x04034b50;
    private static final int SIG_CDH = 0x02014b50;
    private static final int SIG_EOCD = 0x06054b50;
    /** Fixed DOS timestamp (1980-01-01 00:00:00) for deterministic APKs, matching aapt2. */
    private static final int DOS_TIME = 0;
    private static final int DOS_DATE = 0x0021;

    interface CopyProgress {
        /** Called periodically with bytes written so far for the current entry; return true to cancel. */
        boolean update(long written, long total);
    }

    private static final class Entry {
        final byte[] name;
        final int method;
        final long crc;
        final long compressedSize;
        final long uncompressedSize;
        final long localHeaderOffset;

        Entry(byte[] name, int method, long crc, long compressedSize, long uncompressedSize, long localHeaderOffset) {
            this.name = name;
            this.method = method;
            this.crc = crc;
            this.compressedSize = compressedSize;
            this.uncompressedSize = uncompressedSize;
            this.localHeaderOffset = localHeaderOffset;
        }
    }

    private final RandomAccessFile out;
    private final List<Entry> entries = new ArrayList<>();
    private final byte[] ioBuffer = new byte[1 << 20]; // 1 MiB streaming buffer
    private long position;
    private boolean finished;

    AlignedApkWriter(File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("Cannot create output directory " + parent);
        this.out = new RandomAccessFile(target, "rw");
        this.out.setLength(0);
    }

    /** Adds an in-memory uncompressed entry aligned to {@code align} bytes (1, 4, or 16384). */
    void addStored(String path, byte[] data, int align) throws IOException {
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(data);
        long lfhOffset = position;
        byte[] extra = alignmentExtra(lfhOffset, name.length, align);
        checkLimit(lfhOffset + 30L + name.length + extra.length + data.length);
        writeLfh(name, METHOD_STORED, crc.getValue(), data.length, data.length, extra);
        out.write(data);
        position += data.length;
        entries.add(new Entry(name, METHOD_STORED, crc.getValue(), data.length, data.length, lfhOffset));
    }

    /** Adds an in-memory deflated entry. */
    void addDeflated(String path, byte[] data) throws IOException {
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(data);
        byte[] compressed = deflate(data);
        long lfhOffset = position;
        checkLimit(lfhOffset + 30L + name.length + compressed.length);
        writeLfh(name, METHOD_DEFLATED, crc.getValue(), compressed.length, data.length, new byte[0]);
        out.write(compressed);
        position += compressed.length;
        entries.add(new Entry(name, METHOD_DEFLATED, crc.getValue(), compressed.length, data.length, lfhOffset));
    }

    /** Streams a file from disk into the APK as an uncompressed aligned entry (single read pass). */
    void addStoredFile(String path, File file, int align, CopyProgress progress) throws IOException {
        long length = file.length();
        try (InputStream in = new FileInputStream(file)) {
            addStoredStream(path, in, length, align, progress);
        }
    }

    /** Streams an exact-length InputStream into the APK as an uncompressed aligned entry. */
    void addStoredStream(String path, InputStream in, long length, int align, CopyProgress progress) throws IOException {
        if (length < 0) throw new IOException("Unknown stream length for " + path);
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        long lfhOffset = position;
        byte[] extra = alignmentExtra(lfhOffset, name.length, align);
        checkLimit(lfhOffset + 30L + name.length + extra.length + length);
        writeLfh(name, METHOD_STORED, 0L, length, length, extra);

        CRC32 crc = new CRC32();
        long written = 0;
        long lastReport = 0;
        for (int n; (n = in.read(ioBuffer)) > 0; ) {
            out.write(ioBuffer, 0, n);
            crc.update(ioBuffer, 0, n);
            written += n;
            if (progress != null) {
                long now = System.currentTimeMillis();
                if (now - lastReport >= 200 || written == length) {
                    lastReport = now;
                    if (progress.update(written, length)) throw new IOException("Stopped.");
                }
            }
        }
        if (written != length)
            throw new IOException("Short read while packaging " + path + ": expected " + length + ", got " + written);
        position += written;

        // Back-patch CRC-32 into the Local File Header (offset +14).
        out.seek(lfhOffset + 14);
        writeIntLE(out, (int) crc.getValue());
        out.seek(position);

        entries.add(new Entry(name, METHOD_STORED, crc.getValue(), length, length, lfhOffset));
    }

    /** Streams a file from disk into the APK as a deflated entry (for mods, textures, text assets). */
    void addDeflatedFile(String path, File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            addDeflatedStream(path, in);
        }
    }

    /** Streams an InputStream into the APK as a deflated entry, computing CRC and sizes on the fly. */
    void addDeflatedStream(String path, InputStream in) throws IOException {
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        long lfhOffset = position;
        checkLimit(lfhOffset + 30L + name.length);
        writeLfh(name, METHOD_DEFLATED, 0L, 0L, 0L, new byte[0]);
        long dataStart = position;

        CRC32 crc = new CRC32();
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        byte[] outBuf = new byte[65536];
        long uncompressed = 0;
        long compressed = 0;
        try {
            for (int n; (n = in.read(ioBuffer)) > 0; ) {
                crc.update(ioBuffer, 0, n);
                uncompressed += n;
                deflater.setInput(ioBuffer, 0, n);
                while (!deflater.needsInput()) {
                    int produced = deflater.deflate(outBuf);
                    if (produced > 0) {
                        out.write(outBuf, 0, produced);
                        compressed += produced;
                    }
                }
            }
            deflater.finish();
            while (!deflater.finished()) {
                int produced = deflater.deflate(outBuf);
                if (produced > 0) {
                    out.write(outBuf, 0, produced);
                    compressed += produced;
                }
            }
        } finally {
            deflater.end();
        }
        position = dataStart + compressed;
        checkLimit(position);

        // Back-patch CRC-32, compressed size, and uncompressed size in LFH (+14..+26).
        ByteBuffer patch = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        patch.putInt((int) crc.getValue());
        patch.putInt((int) compressed);
        patch.putInt((int) uncompressed);
        out.seek(lfhOffset + 14);
        out.write(patch.array());
        out.seek(position);

        entries.add(new Entry(name, METHOD_DEFLATED, crc.getValue(), compressed, uncompressed, lfhOffset));
    }

    /** Writes the Central Directory and EOCD and flushes the archive. */
    void finish() throws IOException {
        if (finished) return;
        finished = true;
        long cdOffset = position;
        if (entries.size() > 0xFFFF) throw new IOException("Too many APK entries: " + entries.size());

        ByteArrayOutputStream cd = new ByteArrayOutputStream(entries.size() * 96);
        ByteBuffer hdr = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
        for (Entry e : entries) {
            hdr.clear();
            hdr.putInt(SIG_CDH);
            hdr.putShort((short) 20); // version made by
            hdr.putShort((short) 20); // version needed
            hdr.putShort((short) (1 << 11)); // UTF-8 filename flag
            hdr.putShort((short) e.method);
            hdr.putShort((short) DOS_TIME);
            hdr.putShort((short) DOS_DATE);
            hdr.putInt((int) e.crc);
            hdr.putInt((int) e.compressedSize);
            hdr.putInt((int) e.uncompressedSize);
            hdr.putShort((short) e.name.length);
            hdr.putShort((short) 0); // extra length
            hdr.putShort((short) 0); // comment length
            hdr.putShort((short) 0); // disk start
            hdr.putShort((short) 0); // internal attrs
            hdr.putInt(0);           // external attrs
            hdr.putInt((int) e.localHeaderOffset);
            cd.write(hdr.array());
            cd.write(e.name);
        }
        byte[] cdBytes = cd.toByteArray();
        checkLimit(cdOffset + cdBytes.length + 22L);
        out.write(cdBytes);
        position += cdBytes.length;

        ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        eocd.putInt(SIG_EOCD);
        eocd.putShort((short) 0);
        eocd.putShort((short) 0);
        eocd.putShort((short) entries.size());
        eocd.putShort((short) entries.size());
        eocd.putInt(cdBytes.length);
        eocd.putInt((int) cdOffset);
        eocd.putShort((short) 0);
        out.write(eocd.array());
        position += 22;
        out.getFD().sync();
    }

    @Override
    public void close() throws IOException {
        try {
            if (!finished) finish();
        } finally {
            out.close();
        }
    }

    private void writeLfh(byte[] name, int method, long crc, long compSize, long uncompSize, byte[] extra) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(SIG_LFH);
        hdr.putShort((short) 20);
        hdr.putShort((short) (1 << 11)); // UTF-8 filename flag
        hdr.putShort((short) method);
        hdr.putShort((short) DOS_TIME);
        hdr.putShort((short) DOS_DATE);
        hdr.putInt((int) crc);
        hdr.putInt((int) compSize);
        hdr.putInt((int) uncompSize);
        hdr.putShort((short) name.length);
        hdr.putShort((short) extra.length);
        out.write(hdr.array());
        out.write(name);
        if (extra.length > 0) out.write(extra);
        position += 30L + name.length + extra.length;
    }

    private static byte[] alignmentExtra(long lfhOffset, int nameLen, int align) {
        if (align <= 1) return new byte[0];
        long dataStart = lfhOffset + 30L + nameLen;
        int rem = (int) (dataStart % align);
        int pad = rem == 0 ? 0 : align - rem;
        return new byte[pad];
    }

    private static byte[] deflate(byte[] data) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, data.length / 2));
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(baos, deflater)) {
            dos.write(data);
        } finally {
            deflater.end();
        }
        return baos.toByteArray();
    }

    private static void writeIntLE(RandomAccessFile f, int v) throws IOException {
        f.write(v & 0xFF);
        f.write((v >>> 8) & 0xFF);
        f.write((v >>> 16) & 0xFF);
        f.write((v >>> 24) & 0xFF);
    }

    private static void checkLimit(long projected) throws IOException {
        if (projected > MAX_ZIP32) {
            throw new IOException("The standalone APK would exceed Android's 4 GB ZIP limit ("
                    + String.format(java.util.Locale.ROOT, "%.2f", projected / 1e9) + " GB).");
        }
    }
}
