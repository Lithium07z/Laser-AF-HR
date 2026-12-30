package kr.kjh.lafhr;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

/** Local save, verified upload and retry. test_android_components.py starts the loopback receivers. */
public final class TransferTest {
    private interface Transfer {
        void run() throws IOException;
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static void rejects(Transfer transfer, String message) {
        try {
            transfer.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError(message);
    }

    private static byte[] recording(int value) {
        String row = String.join(",", Collections.nCopies(19, Integer.toString(value)));
        return ("{\"meta\":{\"scenario\":\"REC_30s\"},\"lafRows\":[[" + row + "]]}").getBytes(StandardCharsets.UTF_8);
    }

    /** Arguments are the receiver, a receiver with a false acknowledgement, a redirect, a closed port and a folder. */
    public static void main(String[] args) throws Exception {
        File dir = new File(args[4]);
        byte[] first = recording(1), second = recording(2);
        String stem = "lafhr_v4_20261229_000000_REC_30s";
        File a = CaptureTransfer.save(dir, stem, first), b = CaptureTransfer.save(dir, stem, second);
        check(a.getName().equals(stem + ".json") && b.getName().equals(stem + "_1.json"), "same second");
        rejects(() -> CaptureTransfer.save(null, stem, first), "no storage");
        rejects(() -> CaptureTransfer.save(new File(dir, "missing"), stem, first), "missing folder");

        String name = CaptureTransfer.upload(args[0], first, 1);
        check(!CaptureTransfer.upload(args[0], second, 1).equals(name), "two recordings");
        check(CaptureTransfer.upload(args[0], Files.readAllBytes(a.toPath()), 1).equals(name), "retry keeps the name");
        rejects(() -> CaptureTransfer.upload(args[0], first, 2), "wrong row count");
        rejects(() -> CaptureTransfer.upload(args[0], "{".getBytes(StandardCharsets.UTF_8), 0), "HTTP 400");
        rejects(() -> CaptureTransfer.upload(args[1], first, 1), "wrong hash");
        rejects(() -> CaptureTransfer.upload(args[2], first, 1), "redirect");
        rejects(() -> CaptureTransfer.upload(args[3], first, 1), "receiver stopped");

        check(Arrays.equals(first, Files.readAllBytes(a.toPath()))
                && Arrays.equals(second, Files.readAllBytes(b.toPath())), "local copies after failed uploads");
        check(dir.list().length == 2, "no temporary files");
        System.out.println("TransferTest passed");
    }
}
