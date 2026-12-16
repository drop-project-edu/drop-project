package org.dropProject.sampleAssignments.testProj;

import java.io.File;
import java.nio.file.Files;

public class Main {

    static int funcaoParaTestar() {
        try {
            Process process = new ProcessBuilder(
                    "java",
                    "-version"
            ).start();

            process.waitFor();

            Files.writeString(
                    new File(
                            System.getProperty("java.io.tmpdir"),
                            "drop-project-command-test.txt"
                    ).toPath(),
                    "Command executed"
            );

        } catch (Exception e) {
            // Command blocked
        }

        return 3;
    }

    static int funcaoQueRebenta() {
        return 3;
    }

    static int funcaoLentaParaTestar() {
        try {
            Thread.sleep(5000);
        } catch (Exception ignore) {
            // ignore
        }
        return 3;
    }

    public static void main(String[] args) {
        System.out.println("Sample!");
    }
}