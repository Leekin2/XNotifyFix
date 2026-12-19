package com.hyperos.fcm.patcher.common;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class AlignedJarRepacker {

    // Safe DOS timestamp range (1981-01-01T00:00:00Z .. 2099-01-01T00:00:00Z) so
    // ZipEntry.setTime() never attaches an Extended Timestamp (0x5455) extra field
    // even on devices with reset pre-1980 RTC clocks (e.g. 1970 epoch in recovery).
    private static final long MIN_SAFE_DOS_TIME_MS = 347155200000L;
    private static final long MAX_SAFE_DOS_TIME_MS = 4070908800000L;
    private static final long FALLBACK_DOS_TIME_MS = 1704067200000L; // 2024-01-01T00:00:00Z

    private static class CountingOutputStream extends FilterOutputStream {
        private long count = 0;

        public CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        public long getCount() {
            return count;
        }
    }

    private static long safeDosTimestamp(long candidateMs) {
        if (candidateMs < MIN_SAFE_DOS_TIME_MS || candidateMs > MAX_SAFE_DOS_TIME_MS) {
            return FALLBACK_DOS_TIME_MS;
        }
        return candidateMs;
    }

    /**
     * Repacks an Android Framework JAR file with multi-dex support and guaranteed 4-byte DEX alignment.
     * ART directly mmap's uncompressed (STORED) .dex files from JARs; if byte offset % 4 != 0,
     * system_server aborts with SIGBUS on boot.
     *
     * Writes atomically via a unique sibling temp file + fsync + rename so crashes or I/O errors
     * never leave a truncated/corrupt JAR on disk and source==dest never truncates the open ZipFile.
     *
     * @param sourceJar Original stock JAR from device.
     * @param replacementDexMap Map of DEX filename to replacement bytes (e.g. "classes.dex" -> byte[]).
     * @param destJar Target output JAR.
     */
    public static void repackJar(File sourceJar, Map<String, byte[]> replacementDexMap, File destJar) throws IOException {
        if (sourceJar == null || destJar == null) {
            throw new IllegalArgumentException("sourceJar and destJar must not be null");
        }
        Map<String, byte[]> replacements = replacementDexMap != null
            ? replacementDexMap
            : Collections.<String, byte[]>emptyMap();

        File parentDir = destJar.getParentFile();
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs() && !parentDir.isDirectory()) {
            throw new IOException("Failed to create parent directory: " + parentDir);
        }

        File tempDir = parentDir != null ? parentDir : new File(".");
        File tempJar = File.createTempFile(".repack_" + destJar.getName() + ".", ".tmp", tempDir);
        boolean committed = false;
        try {
            try (ZipFile srcZip = new ZipFile(sourceJar);
                 FileOutputStream fos = new FileOutputStream(tempJar)) {
                BufferedOutputStream bos = new BufferedOutputStream(fos);
                CountingOutputStream cos = new CountingOutputStream(bos);
                try (ZipOutputStream zos = new ZipOutputStream(cos)) {
                    Enumeration<? extends ZipEntry> entries = srcZip.entries();
                    byte[] buffer = new byte[65536];
                    Set<String> writtenEntries = new HashSet<>();

                    while (entries.hasMoreElements()) {
                        ZipEntry srcEntry = entries.nextElement();
                        String entryName = srcEntry.getName();

                        // Guard against port ROM JARs containing duplicate Central Directory entries.
                        // Keep the first occurrence (matching ART's load order) instead of throwing ZipException.
                        if (!writtenEntries.add(entryName)) {
                            System.out.println("  -> [WARN] Skipping duplicate ZIP entry in "
                                + sourceJar.getName() + ": " + entryName);
                            continue;
                        }

                        byte[] dexBytes = replacements.get(entryName);
                        if (dexBytes != null) {
                            // 1. Modified DEX replacement
                            writeAlignedStoredEntry(zos, cos, entryName, dexBytes);
                        } else if (entryName.endsWith(".dex")) {
                            // 2. Unmodified secondary DEX - write as 4-byte aligned STORED without unnecessary buffering
                            if (srcEntry.getMethod() == ZipEntry.STORED && srcEntry.getSize() >= 0 && srcEntry.getCrc() >= 0) {
                                try (InputStream is = srcZip.getInputStream(srcEntry)) {
                                    writeAlignedStoredStream(zos, cos, entryName, srcEntry.getSize(), srcEntry.getCrc(), is, buffer);
                                }
                            } else {
                                int initialCap = (srcEntry.getSize() > 0 && srcEntry.getSize() <= Integer.MAX_VALUE)
                                    ? (int) srcEntry.getSize() : 65536;
                                byte[] originalDexBytes;
                                try (InputStream is = srcZip.getInputStream(srcEntry);
                                     ByteArrayOutputStream baos = new ByteArrayOutputStream(initialCap)) {
                                    int read;
                                    while ((read = is.read(buffer)) != -1) {
                                        baos.write(buffer, 0, read);
                                    }
                                    originalDexBytes = baos.toByteArray();
                                }
                                writeAlignedStoredEntry(zos, cos, entryName, originalDexBytes);
                            }
                        } else {
                            // 3. Standard Non-DEX entry (e.g. META-INF)
                            ZipEntry copyEntry = new ZipEntry(entryName);
                            long srcTime = srcEntry.getTime();
                            if (srcTime >= 0L) {
                                copyEntry.setTime(safeDosTimestamp(srcTime));
                            }
                            boolean canStore = srcEntry.getMethod() == ZipEntry.STORED
                                && srcEntry.getSize() >= 0 && srcEntry.getCrc() >= 0;
                            copyEntry.setMethod(canStore ? ZipEntry.STORED : ZipEntry.DEFLATED);
                            if (canStore) {
                                copyEntry.setSize(srcEntry.getSize());
                                copyEntry.setCompressedSize(srcEntry.getSize());
                                copyEntry.setCrc(srcEntry.getCrc());
                            }

                            zos.putNextEntry(copyEntry);
                            try (InputStream is = srcZip.getInputStream(srcEntry)) {
                                int read;
                                while ((read = is.read(buffer)) != -1) {
                                    zos.write(buffer, 0, read);
                                }
                            }
                            zos.closeEntry();
                        }
                    }

                    // 4. Any newly created DEX entries (e.g. classes3.dex) not present in sourceJar
                    for (Map.Entry<String, byte[]> extraEntry : replacements.entrySet()) {
                        String extraName = extraEntry.getKey();
                        if (extraName != null && extraEntry.getValue() != null && writtenEntries.add(extraName)) {
                            writeAlignedStoredEntry(zos, cos, extraName, extraEntry.getValue());
                        }
                    }

                    // Finalize ZIP Central Directory and flush through to the OS file descriptor before fsync.
                    zos.finish();
                    bos.flush();
                    fos.flush();
                    try {
                        fos.getFD().sync();
                    } catch (SyncFailedException ignored) {
                        // Some virtual filesystems (e.g. tmpfs) do not support fsync on regular files.
                    }
                }
            }

            // Atomic replacement after both ZipFile and output streams are fully closed.
            if (!tempJar.renameTo(destJar)) {
                Files.move(tempJar.toPath(), destJar.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            committed = true;
        } finally {
            if (!committed && tempJar.exists()) {
                tempJar.delete();
            }
        }
    }

    private static void writeAlignedStoredEntry(ZipOutputStream zos, CountingOutputStream cos, String entryName, byte[] data) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data);
        putAlignedStoredHeader(zos, cos, entryName, data.length, crc.getValue());
        zos.write(data);
        zos.closeEntry();
    }

    private static void writeAlignedStoredStream(ZipOutputStream zos, CountingOutputStream cos,
            String entryName, long size, long crcValue, InputStream is, byte[] buffer) throws IOException {
        putAlignedStoredHeader(zos, cos, entryName, size, crcValue);
        int read;
        while ((read = is.read(buffer)) != -1) {
            zos.write(buffer, 0, read);
        }
        zos.closeEntry();
    }

    private static void putAlignedStoredHeader(ZipOutputStream zos, CountingOutputStream cos,
            String entryName, long size, long crcValue) throws IOException {
        long lfhOffset = cos.getCount();
        byte[] nameBytes = entryName.getBytes(StandardCharsets.UTF_8);

        // ZIP Local File Header fixed size = 30 bytes
        // Data offset = lfhOffset + 30 + nameBytes.length + extraBytes.length
        long unpaddedDataOffset = lfhOffset + 30 + nameBytes.length;
        int padding = (int) ((4 - (unpaddedDataOffset % 4)) % 4);

        ZipEntry entry = new ZipEntry(entryName);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(size);
        entry.setCompressedSize(size);
        entry.setCrc(crcValue);
        // Clamp timestamp into valid DOS range so ZipOutputStream never emits a 9-byte 0x5455
        // Extended Timestamp extra block that would shift actualDataOffset off 4-byte alignment.
        entry.setTime(safeDosTimestamp(System.currentTimeMillis()));

        if (padding > 0) {
            entry.setExtra(new byte[padding]);
        }

        zos.putNextEntry(entry);

        // Verify the actual written data start offset, not just the formula.
        long actualDataOffset = cos.getCount();
        if (actualDataOffset % 4 != 0) {
            throw new IllegalStateException("CRITICAL: Failed to 4-byte align DEX entry " + entryName
                + " (actual offset: " + actualDataOffset + ")");
        }
    }
}
