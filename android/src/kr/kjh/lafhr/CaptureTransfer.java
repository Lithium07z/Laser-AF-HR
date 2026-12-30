package kr.kjh.lafhr;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.UUID;

/** The retry path uploads exactly the saved bytes. Never follow a receiver redirect. */
final class CaptureTransfer {
    private CaptureTransfer() {}

    static File save(File dir, String stem, byte[] body) throws IOException {
        if (dir == null) throw new IOException("Storage unavailable");
        Path folder = dir.toPath();
        // createTempFile forces mode 0600. Default permissions match earlier recordings for adb pull.
        Path tmp = folder.resolve(".recording-" + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, body, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            for (int i = 0; ; i++) {
                Path dest = folder.resolve(stem + (i == 0 ? "" : "_" + i) + ".json");
                try {
                    return Files.move(tmp, dest).toFile();
                } catch (java.nio.file.FileAlreadyExistsException occupied) {
                    // An earlier recording may share the same second.
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static String upload(String address, byte[] body, int rows) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(false);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
            int status = c.getResponseCode();
            if (status != 200) throw new IOException("HTTP " + status);
            String name = c.getHeaderField("X-Lafhr-Filename");
            String hash = c.getHeaderField("X-Lafhr-SHA256");
            if (name == null || name.isEmpty() || !Integer.toString(rows).equals(c.getHeaderField("X-Lafhr-Rows"))
                    || !digest(body).equalsIgnoreCase(hash)) {
                throw new IOException("HTTP 200 / unverified acknowledgement");
            }
            return name;
        } finally {
            c.disconnect();
        }
    }

    private static String digest(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder();
            for (byte b : hash) result.append(String.format(Locale.ROOT, "%02x", b & 255));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
