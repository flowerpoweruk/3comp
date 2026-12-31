package io.github.zakuro.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.IOException;
import java.io.InputStream;

/**
 * One of Azahar's compressed dumps (.zcci, .zcia, .zcxi; crates/zakuro-fs/src/z3ds.rs) read as the plain file it
 * holds, so setup's copy of a picked file is the plain dump everything after it reads. A file is told by how it starts,
 * not by its name.
 */
final class CompressedDump extends InputStream {
    static { System.loadLibrary("zakuro_android"); }

    private static native long nativeOpen(int fd) throws IOException;
    private static native long nativeSize(long dump);
    private static native int nativeRead(long dump, byte[] into, int offset, int length) throws IOException;
    private static native void nativeClose(long dump);

    /** The native reader, 0 once closed. */
    private long dump;

    private CompressedDump(long dump) { this.dump = dump; }

    /** uri's file when it is a compressed dump, else null (also when the provider gives no file to look into). */
    static CompressedDump open(Context c, Uri uri) throws IOException {
        ParcelFileDescriptor file = c.getContentResolver().openFileDescriptor(uri, "r");
        if (file == null) return null;
        if (file.getStatSize() < 0) { file.close(); return null; }
        long dump = nativeOpen(file.detachFd());
        return dump == 0 ? null : new CompressedDump(dump);
    }

    /**
     * What uri's file takes once written out: a compressed dump's plain size, else size. A file that can't be opened
     * counts as size too: reading it says why.
     */
    static long plainSize(Context c, Uri uri, long size) {
        try (CompressedDump dump = open(c, uri)) {
            return dump == null ? size : dump.size();
        } catch (IOException | SecurityException e) {
            android.util.Log.w("EmblemDS", "The size of " + uri, e);
            return size;
        }
    }

    /** The size of the plain dump. */
    long size() { return nativeSize(handle()); }

    private long handle() {
        if (dump == 0) throw new IllegalStateException("The compressed file is closed");
        return dump;
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) == 1 ? one[0] & 255 : -1;
    }

    @Override public int read(byte[] into, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || length > into.length - offset) throw new IndexOutOfBoundsException();
        return nativeRead(handle(), into, offset, length);
    }

    @Override public void close() {
        if (dump != 0) nativeClose(dump);
        dump = 0;
    }
}
