package org.dropProject.sampleAssignments.testProj;

import java.io.IOException;
import java.io.File;
import java.nio.file.Files;

public class Main {

    static int funcaoParaTestar() {
        Process process;

        try {
            process = new ProcessBuilder(
                    "touch",
                    new File(
                            System.getProperty("java.io.tmpdir"),
                            "drop-project-touch-test.txt"
                    ).getAbsolutePath()
            ).start();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }

        try {
            process.waitFor();

            Files.writeString(
                    new File(
                            System.getProperty("java.io.tmpdir"),
                            "drop-project-command-test.txt"
                    ).toPath(),
                    "Command executed"
            );
        } catch (java.io.IOException | InterruptedException e) {
            throw new RuntimeException(e);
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