package io.github.zakuro.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Pure-Java APK Signature Scheme v2 signer and persistent PKCS#12 signing-key manager, with zero
 * third-party dependencies.
 *
 * <p>Signs an aligned APK <em>in place</em>: Section 1 (ZIP entries, up to several gigabytes of 3DS
 * game data) is hashed in 1 MiB chunks without copying it, and the 4096-byte-aligned APK Signing
 * Block plus Central Directory and updated EOCD are written starting at the original Central
 * Directory offset.
 */
final class ApkSignerV2 {
    private static final String KEY_ALIAS = "3comp-standalone";
    private static final char[] KEY_PASSWORD = "3comp-standalone-keystore".toCharArray();

    /** APK Signature Scheme v2 Block ID and signature/digest algorithm (RSASSA-PKCS1-v1_5 + SHA-256). */
    private static final int APK_SIG_SCHEME_V2_BLOCK_ID = 0x7109871a;
    private static final int VERITY_PADDING_BLOCK_ID = 0x42726577;
    private static final int SIG_ALG_RSA_PKCS1_V1_5_SHA256 = 0x0103;
    private static final byte[] APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);
    private static final int CHUNK_SIZE = 1024 * 1024;
    private static final int SIG_EOCD = 0x06054b50;

    interface SignProgress {
        /** Called while hashing APK chunks; return true to cancel. */
        boolean update(long hashed, long total);
    }

    static final class SigningKey {
        final PrivateKey privateKey;
        final X509Certificate certificate;

        SigningKey(PrivateKey privateKey, X509Certificate certificate) {
            this.privateKey = privateKey;
            this.certificate = certificate;
        }
    }

    private ApkSignerV2() { }

    /**
     * Loads the device's persistent standalone-APK signing key from {@code keystoreFile}, creating
     * and saving a fresh RSA-2048 key and 25-year self-signed X.509v3 certificate on first use.
     * Reusing one key per device allows rebuilt standalone game APKs to update in place while
     * preserving the player's saves.
     */
    static SigningKey loadOrCreateKey(File keystoreFile) throws IOException, GeneralSecurityException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        if (keystoreFile.isFile()) {
            try (FileInputStream in = new FileInputStream(keystoreFile)) {
                ks.load(in, KEY_PASSWORD);
            }
            PrivateKey key = (PrivateKey) ks.getKey(KEY_ALIAS, KEY_PASSWORD);
            X509Certificate cert = (X509Certificate) ks.getCertificate(KEY_ALIAS);
            if (key != null && cert != null) return new SigningKey(key, cert);
        }

        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        KeyPair pair = gen.generateKeyPair();
        X509Certificate cert = generateSelfSignedCert(pair);

        ks.load(null, KEY_PASSWORD);
        ks.setKeyEntry(KEY_ALIAS, pair.getPrivate(), KEY_PASSWORD, new Certificate[]{cert});
        File parent = keystoreFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("Cannot create signing keystore directory " + parent);
        File tmp = new File(keystoreFile.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            ks.store(out, KEY_PASSWORD);
            out.getFD().sync();
        }
        if (!tmp.renameTo(keystoreFile)) {
            tmp.delete();
            throw new IOException("Cannot save standalone signing keystore");
        }
        return new SigningKey(pair.getPrivate(), cert);
    }

    /** Signs {@code apkFile} in place using APK Signature Scheme v2. */
    static void signInPlace(File apkFile, SigningKey key, SignProgress progress) throws IOException, GeneralSecurityException {
        try (RandomAccessFile f = new RandomAccessFile(apkFile, "rw")) {
            long fileLen = f.length();
            if (fileLen < 22) throw new IOException("APK too small to contain EOCD");

            // Locate ZIP End of Central Directory (supports optional comment up to 64 KiB).
            int searchLen = (int) Math.min(fileLen, 65535 + 22);
            byte[] tail = new byte[searchLen];
            f.seek(fileLen - searchLen);
            f.readFully(tail);
            int eocdRel = findEocd(tail);
            if (eocdRel < 0) throw new IOException("APK has no ZIP End of Central Directory");

            long eocdOffset = fileLen - searchLen + eocdRel;
            byte[] eocd = new byte[(int) (fileLen - eocdOffset)];
            System.arraycopy(tail, eocdRel, eocd, 0, eocd.length);
            ByteBuffer eocdBuf = ByteBuffer.wrap(eocd).order(ByteOrder.LITTLE_ENDIAN);
            long cdSize = eocdBuf.getInt(12) & 0xFFFFFFFFL;
            long cdOffset = eocdBuf.getInt(16) & 0xFFFFFFFFL;
            if (cdOffset + cdSize != eocdOffset)
                throw new IOException("APK Central Directory is not immediately before EOCD");

            byte[] cd = new byte[(int) cdSize];
            f.seek(cdOffset);
            f.readFully(cd);

            // Compute APK Signature Scheme v2 chunked SHA-256 content digest over Sections 1, 3, and 4.
            // Per spec, Section 4's cdOffset field holds Section 1's end (original cdOffset).
            byte[] contentDigest = computeContentDigest(f, cdOffset, cd, eocd, progress);

            // Build signedData, sign it, and wrap in the APK Signing Block.
            byte[] certDer = key.certificate.getEncoded();
            byte[] pubKeyDer = key.certificate.getPublicKey().getEncoded();
            byte[] v2BlockValue = buildV2Block(contentDigest, certDer, pubKeyDer, key.privateKey);
            byte[] signingBlock = buildApkSigningBlock(cdOffset, v2BlockValue);

            long newCdOffset = cdOffset + signingBlock.length;
            if (newCdOffset + cd.length + eocd.length > AlignedApkWriter.MAX_ZIP32)
                throw new IOException("Signed APK exceeds Android's 4 GB ZIP limit");

            // Update EOCD cdOffset to point past the inserted APK Signing Block.
            eocdBuf.putInt(16, (int) newCdOffset);

            // Write [APK Signing Block][Central Directory][Updated EOCD] in place at cdOffset.
            f.seek(cdOffset);
            f.write(signingBlock);
            f.write(cd);
            f.write(eocd);
            f.setLength(newCdOffset + cd.length + eocd.length);
            f.getFD().sync();
        }
    }

    private static int findEocd(byte[] buf) {
        for (int i = buf.length - 22; i >= 0; i--) {
            if (buf[i] == 0x50 && buf[i + 1] == 0x4b && buf[i + 2] == 0x05 && buf[i + 3] == 0x06) {
                int commentLen = (buf[i + 20] & 0xFF) | ((buf[i + 21] & 0xFF) << 8);
                if (i + 22 + commentLen == buf.length) return i;
            }
        }
        return -1;
    }

    private static byte[] computeContentDigest(RandomAccessFile f, long section1Len, byte[] cd, byte[] eocd, SignProgress progress)
            throws IOException, GeneralSecurityException {
        long chunks1 = (section1Len + CHUNK_SIZE - 1) / CHUNK_SIZE;
        long chunks3 = (cd.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
        long chunks4 = (eocd.length + CHUNK_SIZE - 1) / CHUNK_SIZE;
        long totalChunks = chunks1 + chunks3 + chunks4;
        if (totalChunks > Integer.MAX_VALUE) throw new IOException("APK has too many digest chunks");

        MessageDigest top = MessageDigest.getInstance("SHA-256");
        byte[] topHeader = new byte[5];
        topHeader[0] = 0x5a;
        putIntLE(topHeader, 1, (int) totalChunks);
        top.update(topHeader);

        MessageDigest chunkDigest = MessageDigest.getInstance("SHA-256");
        byte[] chunkHeader = new byte[5];
        chunkHeader[0] = (byte) 0xa5;
        byte[] ioBuf = new byte[1 << 16];

        // Section 1: file[0 .. section1Len)
        f.seek(0);
        long remaining = section1Len;
        long hashed = 0;
        long total = section1Len + cd.length + eocd.length;
        long lastReport = 0;
        while (remaining > 0) {
            int chunkLen = (int) Math.min(CHUNK_SIZE, remaining);
            putIntLE(chunkHeader, 1, chunkLen);
            chunkDigest.reset();
            chunkDigest.update(chunkHeader);
            int left = chunkLen;
            while (left > 0) {
                int n = f.read(ioBuf, 0, Math.min(ioBuf.length, left));
                if (n <= 0) throw new IOException("Unexpected EOF while signing APK");
                chunkDigest.update(ioBuf, 0, n);
                left -= n;
                hashed += n;
            }
            top.update(chunkDigest.digest());
            remaining -= chunkLen;
            if (progress != null) {
                long now = System.currentTimeMillis();
                if (now - lastReport >= 200 || remaining == 0) {
                    lastReport = now;
                    if (progress.update(hashed, total)) throw new IOException("Stopped.");
                }
            }
        }

        // Section 3 (Central Directory) and Section 4 (EOCD)
        hashArrayChunks(top, chunkDigest, chunkHeader, cd);
        hashArrayChunks(top, chunkDigest, chunkHeader, eocd);
        return top.digest();
    }

    private static void hashArrayChunks(MessageDigest top, MessageDigest chunkDigest, byte[] chunkHeader, byte[] data) {
        int pos = 0;
        while (pos < data.length) {
            int chunkLen = Math.min(CHUNK_SIZE, data.length - pos);
            putIntLE(chunkHeader, 1, chunkLen);
            chunkDigest.reset();
            chunkDigest.update(chunkHeader);
            chunkDigest.update(data, pos, chunkLen);
            top.update(chunkDigest.digest());
            pos += chunkLen;
        }
    }

    private static byte[] buildV2Block(byte[] digest, byte[] certDer, byte[] pubKeyDer, PrivateKey privateKey)
            throws GeneralSecurityException, IOException {
        // digests = [ (uint32 algId, length-prefixed digest) ]
        byte[] digestEntry = concat(intLE(SIG_ALG_RSA_PKCS1_V1_5_SHA256), lenPrefixed(digest));
        byte[] digests = lenPrefixed(digestEntry);
        byte[] certs = lenPrefixed(certDer);
        byte[] attrs = new byte[0];

        byte[] signedData = concat(lenPrefixed(digests), lenPrefixed(certs), lenPrefixed(attrs));

        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(privateKey);
        sig.update(signedData);
        byte[] sigBytes = sig.sign();

        byte[] sigEntry = concat(intLE(SIG_ALG_RSA_PKCS1_V1_5_SHA256), lenPrefixed(sigBytes));
        byte[] signatures = lenPrefixed(sigEntry);
        byte[] signer = concat(lenPrefixed(signedData), lenPrefixed(signatures), lenPrefixed(pubKeyDer));
        return lenPrefixed(lenPrefixed(signer));
    }

    /**
     * Wraps the v2 block in an APK Signing Block, adding a Verity padding ID-value pair so the
     * Central Directory stays aligned to 4096 bytes (matching {@code apksigner}).
     */
    private static byte[] buildApkSigningBlock(long cdOffset, byte[] v2Value) throws IOException {
        // Pair: uint64(4 + value.length) + uint32(id) + value
        int v2PairSize = 8 + 4 + v2Value.length;
        // Outer framing: uint64(sizeOfBlock) + pairs + uint64(sizeOfBlock) + 16-byte magic
        int baseBlockTotal = 8 + v2PairSize + 8 + 16;
        // Align (cdOffset + totalBlockSize) to a 4096-byte multiple if possible.
        int rem = (int) ((cdOffset + baseBlockTotal) % 4096);
        int padBytes = rem == 0 ? 0 : 4096 - rem;
        // A Verity padding pair itself has 12 bytes of overhead (uint64 len + uint32 id).
        int verityValueLen = -1;
        if (padBytes > 0) {
            if (padBytes < 12) padBytes += 4096;
            verityValueLen = padBytes - 12;
        }

        int totalSize = baseBlockTotal + (verityValueLen >= 0 ? 12 + verityValueLen : 0);
        long sizeOfBlock = totalSize - 8L;

        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(sizeOfBlock);
        buf.putLong(4L + v2Value.length);
        buf.putInt(APK_SIG_SCHEME_V2_BLOCK_ID);
        buf.put(v2Value);
        if (verityValueLen >= 0) {
            buf.putLong(4L + verityValueLen);
            buf.putInt(VERITY_PADDING_BLOCK_ID);
            buf.position(buf.position() + verityValueLen); // zero-filled
        }
        buf.putLong(sizeOfBlock);
        buf.put(APK_SIG_BLOCK_MAGIC);
        return buf.array();
    }

    private static byte[] intLE(int v) {
        return new byte[]{(byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24)};
    }

    private static void putIntLE(byte[] out, int off, int v) {
        out[off] = (byte) v;
        out[off + 1] = (byte) (v >>> 8);
        out[off + 2] = (byte) (v >>> 16);
        out[off + 3] = (byte) (v >>> 24);
    }

    private static byte[] lenPrefixed(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4 + data.length);
        out.write(intLE(data.length));
        out.write(data);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) throws IOException {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(total);
        for (byte[] p : parts) out.write(p);
        return out.toByteArray();
    }

    // ---- Minimal ASN.1 DER X.509v3 self-signed certificate builder (SHA256withRSA) ----

    /** OIDs: sha256WithRSAEncryption (1.2.840.113549.1.1.11) and commonName (2.5.4.3). */
    private static final byte[] OID_SHA256_WITH_RSA = {
        0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B
    };
    private static final byte[] OID_CN = {0x06, 0x03, 0x55, 0x04, 0x03};
    private static final byte[] DER_NULL = {0x05, 0x00};

    static X509Certificate generateSelfSignedCert(KeyPair pair) throws GeneralSecurityException, IOException {
        PublicKey pub = pair.getPublic();
        long now = System.currentTimeMillis();
        Date notBefore = new Date(now - 24L * 3600L * 1000L);
        Date notAfter = new Date(now + 25L * 365L * 24L * 3600L * 1000L);

        byte[] version = derTag(0xA0, derInteger(BigInteger.valueOf(2))); // v3
        byte[] serial = derInteger(new BigInteger(63, new SecureRandom()).abs().add(BigInteger.ONE));
        byte[] sigAlg = derSequence(OID_SHA256_WITH_RSA, DER_NULL);
        byte[] name = derName("3comp Standalone APK");
        byte[] validity = derSequence(derTime(notBefore), derTime(notAfter));
        byte[] spki = pub.getEncoded(); // Already a complete DER SubjectPublicKeyInfo SEQUENCE.

        byte[] tbs = derSequence(version, serial, sigAlg, name, validity, name, spki);
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(pair.getPrivate());
        sig.update(tbs);
        byte[] sigValue = derBitString(sig.sign());
        byte[] certDer = derSequence(tbs, sigAlg, sigValue);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certDer));
    }

    private static byte[] derName(String cn) throws IOException {
        byte[] utf8 = derTag(0x0C, cn.getBytes(StandardCharsets.UTF_8));
        byte[] atv = derSequence(OID_CN, utf8);
        byte[] rdn = derTag(0x31, atv);
        return derSequence(rdn);
    }

    private static byte[] derTime(Date date) throws IOException {
        // GeneralizedTime (YYYYMMDDHHMMSSZ) for dates >= 2050, UTCTime (YYMMDDHHMMSSZ) before 2050 per RFC 5280.
        SimpleDateFormat yearFmt = new SimpleDateFormat("yyyy", Locale.ROOT);
        yearFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        int year = Integer.parseInt(yearFmt.format(date));
        SimpleDateFormat fmt = new SimpleDateFormat(year >= 2050 ? "yyyyMMddHHmmss'Z'" : "yyMMddHHmmss'Z'", Locale.ROOT);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return derTag(year >= 2050 ? 0x18 : 0x17, fmt.format(date).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derInteger(BigInteger value) throws IOException {
        return derTag(0x02, value.toByteArray());
    }

    private static byte[] derBitString(byte[] bytes) throws IOException {
        byte[] content = new byte[1 + bytes.length];
        content[0] = 0; // 0 unused bits
        System.arraycopy(bytes, 0, content, 1, bytes.length);
        return derTag(0x03, content);
    }

    private static byte[] derSequence(byte[]... items) throws IOException {
        return derTag(0x30, concat(items));
    }

    private static byte[] derTag(int tag, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
        out.write(tag);
        int len = content.length;
        if (len < 0x80) {
            out.write(len);
        } else if (len <= 0xFF) {
            out.write(0x81);
            out.write(len);
        } else if (len <= 0xFFFF) {
            out.write(0x82);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xFF);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        }
        out.write(content);
        return out.toByteArray();
    }
}
