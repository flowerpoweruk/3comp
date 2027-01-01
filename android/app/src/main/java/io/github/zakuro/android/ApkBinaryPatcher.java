package io.github.zakuro.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Patches an aapt2-compiled standalone template's binary {@code AndroidManifest.xml} (AXML) and
 * {@code resources.arsc} on-device without requiring {@code aapt2}:
 * <ul>
 *   <li>replaces placeholder strings in the AXML string pool (package name, SavesProvider authority,
 *       app label, versionName) while keeping every string index and XML element intact;
 *   <li>updates the {@code android:versionCode} integer attribute in-place;
 *   <li>rewrites the fixed-size UTF-16LE package name in {@code resources.arsc}'s package chunk.
 * </ul>
 */
final class ApkBinaryPatcher {
    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_TABLE_TYPE = 0x0002;
    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;
    private static final int RES_TABLE_PACKAGE_TYPE = 0x0200;

    private static final int SORTED_FLAG = 1;
    private static final int UTF8_FLAG = 1 << 8;
    private static final int ATTR_VERSION_CODE = 0x0101021b;
    private static final int TYPE_INT_DEC = 0x10;

    private ApkBinaryPatcher() { }

    /**
     * Returns a patched copy of compiled binary {@code AndroidManifest.xml}.
     * {@code replacements} maps exact existing string values to their new values; {@code versionCode}
     * (when positive) updates {@code android:versionCode} in place.
     */
    static byte[] patchManifest(byte[] axml, Map<String, String> replacements, int versionCode) throws IOException {
        if (axml.length < 8) throw new IOException("Truncated binary AndroidManifest.xml");
        ByteBuffer in = ByteBuffer.wrap(axml).order(ByteOrder.LITTLE_ENDIAN);
        int rootType = in.getShort(0) & 0xFFFF;
        int rootHeader = in.getShort(2) & 0xFFFF;
        int rootSize = in.getInt(4);
        if (rootType != RES_XML_TYPE || rootHeader < 8 || rootSize > axml.length)
            throw new IOException("Invalid binary AndroidManifest.xml header");

        int poolOffset = rootHeader;
        if (poolOffset + 28 > rootSize) throw new IOException("Missing AXML string pool");
        int poolType = in.getShort(poolOffset) & 0xFFFF;
        int poolHeader = in.getShort(poolOffset + 2) & 0xFFFF;
        int poolSize = in.getInt(poolOffset + 4);
        if (poolType != RES_STRING_POOL_TYPE || poolHeader < 28 || poolOffset + poolSize > rootSize)
            throw new IOException("Invalid AXML string pool chunk");

        int stringCount = in.getInt(poolOffset + 8);
        int styleCount = in.getInt(poolOffset + 12);
        int flags = in.getInt(poolOffset + 16);
        int stringsStart = in.getInt(poolOffset + 20);
        int stylesStart = in.getInt(poolOffset + 24);
        boolean utf8 = (flags & UTF8_FLAG) != 0;

        String[] strings = new String[stringCount];
        int offsetsBase = poolOffset + poolHeader;
        int dataBase = poolOffset + stringsStart;
        for (int i = 0; i < stringCount; i++) {
            int off = in.getInt(offsetsBase + i * 4);
            strings[i] = utf8 ? readUtf8(axml, dataBase + off) : readUtf16(axml, dataBase + off);
            String replacement = replacements.get(strings[i]);
            if (replacement != null) strings[i] = replacement;
        }

        byte[] newPool = rebuildStringPool(strings, flags, utf8, axml, poolOffset, poolHeader, poolSize, styleCount, stylesStart);
        int tailOffset = poolOffset + poolSize;
        int tailLength = rootSize - tailOffset;
        int newRootSize = rootHeader + newPool.length + tailLength;

        byte[] out = new byte[newRootSize];
        System.arraycopy(axml, 0, out, 0, rootHeader);
        System.arraycopy(newPool, 0, out, rootHeader, newPool.length);
        System.arraycopy(axml, tailOffset, out, rootHeader + newPool.length, tailLength);

        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(4, newRootSize);
        if (versionCode > 0) patchVersionCode(buf, rootHeader + newPool.length, newRootSize, versionCode);
        return out;
    }

    private static byte[] rebuildStringPool(
            String[] strings, int flags, boolean utf8, byte[] src,
            int poolOffset, int poolHeader, int poolSize, int styleCount, int stylesStart) throws IOException {
        int stringCount = strings.length;
        int[] newOffsets = new int[stringCount];
        ByteArrayOutputStream stringData = new ByteArrayOutputStream();
        for (int i = 0; i < stringCount; i++) {
            newOffsets[i] = stringData.size();
            if (utf8) writeUtf8(stringData, strings[i]);
            else writeUtf16(stringData, strings[i]);
        }
        while ((stringData.size() & 3) != 0) stringData.write(0);

        byte[] styleBytes = new byte[0];
        if (styleCount > 0 && stylesStart > 0) {
            int styleLen = poolSize - stylesStart;
            if (styleLen < 0 || poolOffset + stylesStart + styleLen > src.length)
                throw new IOException("Invalid AXML style data");
            styleBytes = new byte[styleLen];
            System.arraycopy(src, poolOffset + stylesStart, styleBytes, 0, styleLen);
        }

        int newStringsStart = poolHeader + (stringCount + styleCount) * 4;
        int newStylesStart = styleCount > 0 ? newStringsStart + stringData.size() : 0;
        int totalSize = newStringsStart + stringData.size() + styleBytes.length;
        int paddedSize = (totalSize + 3) & ~3;

        byte[] pool = new byte[paddedSize];
        ByteBuffer b = ByteBuffer.wrap(pool).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(0, (short) RES_STRING_POOL_TYPE);
        b.putShort(2, (short) poolHeader);
        b.putInt(4, paddedSize);
        b.putInt(8, stringCount);
        b.putInt(12, styleCount);
        // Clear SORTED_FLAG because replacement strings may change lexical order.
        b.putInt(16, flags & ~SORTED_FLAG);
        b.putInt(20, newStringsStart);
        b.putInt(24, newStylesStart);
        // Preserve any extra header bytes beyond the standard 28-byte header if present.
        if (poolHeader > 28) System.arraycopy(src, poolOffset + 28, pool, 28, poolHeader - 28);
        for (int i = 0; i < stringCount; i++) b.putInt(poolHeader + i * 4, newOffsets[i]);
        if (styleCount > 0) {
            System.arraycopy(src, poolOffset + poolHeader + stringCount * 4, pool, poolHeader + stringCount * 4, styleCount * 4);
        }
        byte[] encoded = stringData.toByteArray();
        System.arraycopy(encoded, 0, pool, newStringsStart, encoded.length);
        if (styleBytes.length > 0) System.arraycopy(styleBytes, 0, pool, newStylesStart, styleBytes.length);
        return pool;
    }

    private static void patchVersionCode(ByteBuffer buf, int start, int limit, int versionCode) {
        int versionCodeIdx = -1;
        int pos = start;
        while (pos + 8 <= limit) {
            int type = buf.getShort(pos) & 0xFFFF;
            int headerSize = buf.getShort(pos + 2) & 0xFFFF;
            int size = buf.getInt(pos + 4);
            if (size < 8 || pos + size > limit) break;
            if (type == RES_XML_RESOURCE_MAP_TYPE) {
                int count = (size - headerSize) / 4;
                for (int i = 0; i < count; i++) {
                    if (buf.getInt(pos + headerSize + i * 4) == ATTR_VERSION_CODE) {
                        versionCodeIdx = i;
                        break;
                    }
                }
            } else if (type == RES_XML_START_ELEMENT_TYPE && versionCodeIdx >= 0 && headerSize + 20 <= size) {
                int attrStart = buf.getShort(pos + headerSize + 8) & 0xFFFF;
                int attrSize = buf.getShort(pos + headerSize + 10) & 0xFFFF;
                int attrCount = buf.getShort(pos + headerSize + 12) & 0xFFFF;
                int base = pos + headerSize + attrStart;
                for (int i = 0; i < attrCount; i++) {
                    int attrPos = base + i * attrSize;
                    if (attrPos + 20 > pos + size) break;
                    int nameIdx = buf.getInt(attrPos + 4);
                    int dataType = buf.get(attrPos + 15) & 0xFF;
                    if (nameIdx == versionCodeIdx && dataType == TYPE_INT_DEC) {
                        buf.putInt(attrPos + 16, versionCode);
                        return;
                    }
                }
            }
            pos += size;
        }
    }

    /**
     * Returns a patched copy of {@code resources.arsc} with its package chunk's name replaced by
     * {@code newPackageName}. The package name lives in a fixed 256-byte UTF-16LE slot, so no
     * offsets inside the resource table shift.
     */
    static byte[] patchResourcesArsc(byte[] arsc, String newPackageName) throws IOException {
        if (arsc.length < 12) throw new IOException("Truncated resources.arsc");
        if (newPackageName == null || newPackageName.isEmpty() || newPackageName.length() > 127)
            throw new IOException("Invalid package name for resources.arsc: " + newPackageName);
        byte[] out = arsc.clone();
        ByteBuffer buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        int type = buf.getShort(0) & 0xFFFF;
        int headerSize = buf.getShort(2) & 0xFFFF;
        int totalSize = buf.getInt(4);
        if (type != RES_TABLE_TYPE || headerSize < 12 || totalSize > out.length)
            throw new IOException("Invalid resources.arsc header");

        int pos = headerSize;
        boolean patched = false;
        while (pos + 8 <= totalSize) {
            int chunkType = buf.getShort(pos) & 0xFFFF;
            int chunkHeader = buf.getShort(pos + 2) & 0xFFFF;
            int chunkSize = buf.getInt(pos + 4);
            if (chunkSize < 8 || pos + chunkSize > totalSize) break;
            if (chunkType == RES_TABLE_PACKAGE_TYPE) {
                if (chunkHeader < 12 + 256 || pos + 12 + 256 > totalSize)
                    throw new IOException("Truncated resources.arsc package chunk");
                int nameOffset = pos + 12;
                for (int i = 0; i < 256; i++) out[nameOffset + i] = 0;
                byte[] utf16 = newPackageName.getBytes(StandardCharsets.UTF_16LE);
                System.arraycopy(utf16, 0, out, nameOffset, utf16.length);
                patched = true;
                break;
            }
            pos += chunkSize;
        }
        if (!patched) throw new IOException("No package chunk found in resources.arsc");
        return out;
    }

    private static String readUtf8(byte[] data, int pos) throws IOException {
        if (pos >= data.length) throw new IOException("AXML UTF-8 string out of bounds");
        // Skip UTF-16 character length (1 or 2 bytes)
        int u16 = data[pos++] & 0xFF;
        if ((u16 & 0x80) != 0) pos++;
        // Read UTF-8 byte length (1 or 2 bytes)
        if (pos >= data.length) throw new IOException("AXML UTF-8 length out of bounds");
        int len = data[pos++] & 0xFF;
        if ((len & 0x80) != 0) {
            if (pos >= data.length) throw new IOException("AXML UTF-8 length out of bounds");
            len = ((len & 0x7F) << 8) | (data[pos++] & 0xFF);
        }
        if (pos + len > data.length) throw new IOException("AXML UTF-8 bytes out of bounds");
        return new String(data, pos, len, StandardCharsets.UTF_8);
    }

    private static void writeUtf8(ByteArrayOutputStream out, String s) throws IOException {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        writeUtf8Len(out, s.length());
        writeUtf8Len(out, bytes.length);
        out.write(bytes);
        out.write(0);
    }

    private static void writeUtf8Len(ByteArrayOutputStream out, int len) throws IOException {
        if (len > 0x7FFF) throw new IOException("AXML UTF-8 string too long: " + len);
        if (len >= 0x80) {
            out.write(0x80 | ((len >> 8) & 0x7F));
            out.write(len & 0xFF);
        } else {
            out.write(len);
        }
    }

    private static String readUtf16(byte[] data, int pos) throws IOException {
        if (pos + 2 > data.length) throw new IOException("AXML UTF-16 string out of bounds");
        int len = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
        pos += 2;
        if ((len & 0x8000) != 0) {
            if (pos + 2 > data.length) throw new IOException("AXML UTF-16 length out of bounds");
            int low = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
            len = ((len & 0x7FFF) << 16) | low;
            pos += 2;
        }
        int byteLen = len * 2;
        if (pos + byteLen > data.length) throw new IOException("AXML UTF-16 bytes out of bounds");
        return new String(data, pos, byteLen, StandardCharsets.UTF_16LE);
    }

    private static void writeUtf16(ByteArrayOutputStream out, String s) {
        int len = s.length();
        if (len >= 0x8000) {
            int high = 0x8000 | ((len >> 16) & 0x7FFF);
            int low = len & 0xFFFF;
            out.write(high & 0xFF);
            out.write((high >> 8) & 0xFF);
            out.write(low & 0xFF);
            out.write((low >> 8) & 0xFF);
        } else {
            out.write(len & 0xFF);
            out.write((len >> 8) & 0xFF);
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_16LE);
        out.write(bytes, 0, bytes.length);
        out.write(0);
        out.write(0);
    }
}
