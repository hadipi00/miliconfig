package ir.miliconfig.selftest;

import ir.miliconfig.app.Checksums;

import java.io.File;
import java.nio.file.Files;

/**
 * JVM self-test: Checksums.sha256Hex — known NIST vector "abc" plus a file path.
 */
public class ChecksumSelfTest {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        check("sha256(abc) bytes",
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                Checksums.sha256Hex("abc".getBytes("UTF-8")));

        check("sha256(empty) bytes",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                Checksums.sha256Hex(new byte[0]));

        // file path variant (streamed)
        File f = Files.createTempFile("mili-checksum", ".bin").toFile();
        try {
            Files.write(f.toPath(), "abc".getBytes("UTF-8"));
            check("sha256(abc) file",
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    Checksums.sha256Hex(f));
        } finally {
            f.delete();
        }

        if (failures > 0) {
            System.out.println("ChecksumSelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("ChecksumSelfTest: all assertions passed");
    }

    private static void check(String name, String expected, String actual) {
        if (expected.equals(actual)) {
            System.out.println("  ok  " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name + ":\n    expected " + expected
                    + "\n    got      " + actual);
        }
    }
}
